package net.bigtai.server.service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.server.service.base.ReferenceVerdicts;

/**
 * Immutable branch-position facts written when a beacon is confirmed.
 *
 * <p>Everything a branch-derived lifecycle reader needs (the beacon's reward
 * position and reward parent, the blocks it referenced, its verified embedded
 * votes, and the one lifecycle event per accepted STAKE/EXIT/SLASHING block)
 * lives in the branch fact itself. A pruned node can therefore replay the same
 * branch without loading old confirmed block bytes.
 */
public final class BranchFacts {

    public static final String SERVICE = "brfact";
    private static final String KEY_PREFIX = "b_";

    private BranchFacts() {
    }

    /** One terminal lifecycle event produced by a confirmed block on a branch position. */
    public record LifecycleFact(long position, Sha256Hash blockHash, char kind, byte[] pubkey,
            BigInteger amount, byte[] withdrawalCredentials, Sha256Hash txHash,
            long activation, long evaluationEpoch, Sha256Hash confirmingBeacon,
            long bondOutputIndex, boolean applied) {
        LifecycleFact withApplied(boolean applied) {
            return new LifecycleFact(position, blockHash, kind, pubkey, amount,
                    withdrawalCredentials, txHash, activation, evaluationEpoch,
                    confirmingBeacon, bondOutputIndex, applied);
        }

        StakeRecord stakeRecord() {
            if (kind != 'S' || pubkey == null) {
                return null;
            }
            StakeRecord r = new StakeRecord(pubkey, amount == null ? BigInteger.ZERO : amount,
                    withdrawalCredentials);
            r.setBlockHash(blockHash);
            r.setTxHash(txHash);
            r.setActivatedEpoch(activation);
            return r;
        }
    }

    public record BeaconFact(Sha256Hash hash, long chainlength, boolean epochStart, Sha256Hash prevReward,
            List<Sha256Hash> references, List<AttestationData> embeddedVotes,
            List<LifecycleFact> events, boolean confirmed) {
    }

    /** Per-block lifecycle fields, persisted when the block is admitted to the store. */
    record ActionFact(char kind, byte[] pubkey, BigInteger amount, byte[] withdrawalCredentials,
            Sha256Hash txHash, long activation, long evaluationEpoch, long bondOutputIndex,
            byte[] randaoCommitment) {
        LifecycleFact lifecycle(long position, Sha256Hash blockHash, Sha256Hash confirmingBeacon) {
            return new LifecycleFact(position, blockHash, kind, pubkey, amount,
                    withdrawalCredentials, txHash, activation, evaluationEpoch,
                    confirmingBeacon, bondOutputIndex, true);
        }
    }

    /** One issuance identity carried by a TOKEN_CREATION block on a branch. */
    public record TokenIssuanceFact(Sha256Hash blockHash, String tokenId, long tokenIndex,
            boolean domain, String tokenName, String domainPred) {
    }

    private static final String EXIT_NONCE_PREFIX = "xn_";
    private static final String EXIT_NONCE_INDEX_PREFIX = "xi_";
    private static final String TOKEN_FACT_PREFIX = "ti_";
    private static final String TOKEN_INDEX_PREFIX = "tx_";

    private static String exitNonceKey(Sha256Hash block) {
        return EXIT_NONCE_PREFIX + Utils.HEX.encode(block.getBytes());
    }

    private static String tokenFactKey(Sha256Hash block) {
        return TOKEN_FACT_PREFIX + Utils.HEX.encode(block.getBytes());
    }

    private static String tokenIdentity(String tokenId, long tokenIndex, boolean domain,
            String tokenName, String domainPred) {
        StringBuilder sb = new StringBuilder();
        sb.append(domain ? "D" : "T").append('|');
        sb.append(java.util.Base64.getEncoder().encodeToString(
                (domain || tokenId == null ? "" : tokenId).getBytes(StandardCharsets.UTF_8))).append('|');
        sb.append(tokenIndex).append('|');
        sb.append(java.util.Base64.getEncoder().encodeToString(
                (tokenName == null ? "" : tokenName).getBytes(StandardCharsets.UTF_8))).append('|');
        sb.append(java.util.Base64.getEncoder().encodeToString(
                (domainPred == null ? "" : domainPred).getBytes(StandardCharsets.UTF_8)));
        return sb.toString();
    }

    private static String tokenIndexPrefix(String identity) {
        return TOKEN_INDEX_PREFIX + Sha256Hash.of(identity.getBytes(StandardCharsets.UTF_8)) + "_";
    }

    /**
     * Admit-time EXIT nonce fact. A signed EXIT request is unique on its
     * branch; the fact lets a pruned node reject a same-nonce replay without
     * loading the old EXIT body.
     */
    public static void recordExitNonceFact(Block block, BlockStoreInterface store) {
        if (block == null || block.getHash() == null || store == null
                || block.getBlockType() != BlockType.BLOCKTYPE_EXIT
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return;
        }
        long nonce;
        String pubHex = null;
        try {
            Transaction tx = block.getTransactions().get(0);
            if (!StakeService.EXIT_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = net.bigtai.utils.Json.jsonmapper()
                    .readValue(tx.getData(), Map.class);
            if (data == null || data.get("nonce") == null) {
                return;
            }
            nonce = Long.parseLong(data.get("nonce").toString());
            Object pub = data.get("pubkey");
            if (pub != null) {
                pubHex = pub.toString();
            }
        } catch (Exception malformed) {
            // Malformed payloads are rejected by validation; fixtures may not
            // carry a nonce at all.
            return;
        }
        try {
            byte[] rawNonce = Long.toString(nonce).getBytes(StandardCharsets.UTF_8);
            store.savePosState(SERVICE, exitNonceKey(block.getHash()), rawNonce);
            if (pubHex != null) {
                String prefix = EXIT_NONCE_INDEX_PREFIX + pubHex + ":" + nonce + ":";
                store.savePosState(SERVICE, prefix + Utils.HEX.encode(block.getHash().getBytes()),
                        block.getHash().getBytes());
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F-2: this index is consensus-critical (replay rejection must be a
            // function of the branch). A write failure must surface as retryable
            // state, never a silently stored block with a permanently missing
            // nonce fact.
            throw new TransientCheckException(
                    "EXIT nonce fact could not be recorded for " + block.getHash(), e);
        }
    }

    /** The recorded EXIT nonce for a block, or null when absent/legacy. */
    public static Long readExitNonceFact(Sha256Hash blockHash, BlockStoreInterface store) {
        if (blockHash == null || store == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(SERVICE, exitNonceKey(blockHash));
            if (raw == null) {
                return null;
            }
            return Long.parseLong(new String(raw, StandardCharsets.UTF_8).trim());
        } catch (UnsupportedOperationException ignore) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException("exit nonce fact is not readable for " + blockHash, e);
        }
    }

    /** Confirmed-candidate EXIT blocks indexed for one (pubkey, nonce), or null when unsupported. */
    public static java.util.List<Sha256Hash> exitNonceCandidates(String pubkeyHex, long nonce,
            BlockStoreInterface store) {
        if (pubkeyHex == null || store == null) {
            return null;
        }
        String prefix = EXIT_NONCE_INDEX_PREFIX + pubkeyHex + ":" + nonce + ":";
        try {
            java.util.Set<String> keys = store.getPosStateKeysByServicePrefix(SERVICE, prefix);
            if (keys == null) {
                return java.util.List.of();
            }
            java.util.List<Sha256Hash> out = new java.util.ArrayList<>();
            for (String key : keys) {
                if (key != null && key.length() > prefix.length()) {
                    try {
                        out.add(Sha256Hash.wrap(key.substring(prefix.length())));
                    } catch (Exception ignore) {
                        // skip malformed index key
                    }
                }
            }
            return out;
        } catch (UnsupportedOperationException ignore) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "exit nonce index is not readable for " + pubkeyHex, e);
        }
    }

    private static final String TOKEN_FACT_FORMAT = "F2|";

    private static String tokenFactText(String tokenId, long tokenIndex, boolean domain,
            String tokenName, String domainPred) {
        return TOKEN_FACT_FORMAT
                + Base64.getEncoder().encodeToString(
                        (tokenId == null ? "" : tokenId).getBytes(StandardCharsets.UTF_8)) + "|"
                + tokenIndex + "|" + (domain ? "1" : "0") + "|"
                + Base64.getEncoder().encodeToString(
                        (tokenName == null ? "" : tokenName).getBytes(StandardCharsets.UTF_8)) + "|"
                + Base64.getEncoder().encodeToString(
                        (domainPred == null ? "" : domainPred).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Admit-time token issuance fact plus reverse indexes by issuance identity.
     * A domain token carries BOTH a domain identity ({@code (name, domainPred,
     * index)}) and its token identity ({@code (tokenid, index)}); indexing only
     * the domain identity let a fold-only node accept a second domain token
     * reusing {@code (tokenid, index)} under a different domain predecessor.
     */
    public static void recordTokenIssuanceFact(Block block, BlockStoreInterface store) {
        if (block == null || block.getHash() == null || store == null
                || block.getBlockType() != BlockType.BLOCKTYPE_TOKEN_CREATION
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return;
        }
        String tokenId;
        long tokenIndex;
        boolean domain;
        String name;
        String domainPred;
        try {
            Transaction tx = block.getTransactions().get(0);
            if (tx == null || tx.getData() == null) {
                return;
            }
            net.bigtai.core.TokenInfo info = new net.bigtai.core.TokenInfo().parse(tx.getData());
            net.bigtai.core.Token token = info == null ? null : info.getToken();
            if (token == null || token.getTokenid() == null) {
                return;
            }
            domain = token.isTokenDomainname();
            tokenId = token.getTokenid();
            tokenIndex = token.getTokenindex();
            name = domain ? token.getTokenname() : null;
            domainPred = domain ? token.getDomainNameBlockHash() : null;
        } catch (Exception malformed) {
            // Malformed issuances are rejected by validation.
            return;
        }
        try {
            String blockHashHex = Utils.HEX.encode(block.getHash().getBytes());
            store.savePosState(SERVICE, tokenFactKey(block.getHash()),
                    tokenFactText(tokenId, tokenIndex, domain, name,
                            domainPred).getBytes(StandardCharsets.UTF_8));
            String tokenIndexIdentity = tokenIdentity(tokenId, tokenIndex, false, null, null);
            store.savePosState(SERVICE, tokenIndexPrefix(tokenIndexIdentity) + blockHashHex,
                    block.getHash().getBytes());
            if (domain) {
                String domainIndexIdentity = tokenIdentity(null, tokenIndex, true,
                        name, domainPred);
                store.savePosState(SERVICE, tokenIndexPrefix(domainIndexIdentity) + blockHashHex,
                        block.getHash().getBytes());
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F-3: the issuance fact and reverse identities are consensus-
            // critical. Surface a write failure as retryable state instead of
            // admitting a block whose issuance replay evidence is missing.
            throw new TransientCheckException(
                    "token issuance fact could not be recorded for " + block.getHash(), e);
        }
    }

    /** Read a block's recorded token issuance fact, or null. */
    public static TokenIssuanceFact readTokenIssuanceFact(Sha256Hash blockHash, BlockStoreInterface store) {
        if (blockHash == null || store == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(SERVICE, tokenFactKey(blockHash));
            if (raw == null) {
                return null;
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            if (text.startsWith(TOKEN_FACT_FORMAT)) {
                String[] p = text.split("\\|", -1);
                if (p.length < 6) {
                    return null;
                }
                String tokenId = new String(java.util.Base64.getDecoder().decode(p[1]),
                        StandardCharsets.UTF_8);
                long index = Long.parseLong(p[2]);
                boolean domain = "1".equals(p[3]);
                String name = new String(java.util.Base64.getDecoder().decode(p[4]),
                        StandardCharsets.UTF_8);
                String pred = new String(java.util.Base64.getDecoder().decode(p[5]),
                        StandardCharsets.UTF_8);
                return new TokenIssuanceFact(blockHash, tokenId.isEmpty() ? null : tokenId,
                        index, domain, domain ? name : null, domain ? pred : null);
            }
            String[] p = text.split("\\|", -1);
            if (p.length < 5 || p[0].isEmpty()) {
                return null;
            }
            boolean domain = "D".equals(p[0]);
            String tokenId = new String(java.util.Base64.getDecoder().decode(p[1]),
                    StandardCharsets.UTF_8);
            long index = Long.parseLong(p[2]);
            String name = new String(java.util.Base64.getDecoder().decode(p[3]),
                    StandardCharsets.UTF_8);
            String pred = new String(java.util.Base64.getDecoder().decode(p[4]),
                    StandardCharsets.UTF_8);
            return new TokenIssuanceFact(blockHash, tokenId, index, domain,
                    domain ? name : null, domain ? pred : null);
        } catch (UnsupportedOperationException ignore) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "token issuance fact is not readable for " + blockHash, e);
        }
    }

    /** Candidate issuer block hashes indexed for one issuance identity, or null when unsupported. */
    public static java.util.List<Sha256Hash> tokenIssuanceCandidates(String tokenId, long tokenIndex,
            boolean domain, String tokenName, String domainPred, BlockStoreInterface store) {
        if (store == null) {
            return null;
        }
        String prefix = tokenIndexPrefix(tokenIdentity(tokenId, tokenIndex, domain, tokenName,
                domainPred));
        try {
            java.util.Map<String, byte[]> rows = store.getPosStateByServicePrefix(SERVICE, prefix);
            if (rows == null) {
                return java.util.List.of();
            }
            java.util.List<Sha256Hash> out = new java.util.ArrayList<>();
            for (String key : rows.keySet()) {
                if (key != null && key.length() > prefix.length()) {
                    try {
                        out.add(Sha256Hash.wrap(key.substring(prefix.length())));
                    } catch (Exception ignore) {
                        // skip malformed index key
                    }
                }
            }
            return out;
        } catch (UnsupportedOperationException ignore) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "token issuance index is not readable for " + tokenId, e);
        }
    }

    static String key(Sha256Hash beacon) {
        return KEY_PREFIX + Utils.HEX.encode(beacon.getBytes());
    }

    private static String actionKey(Sha256Hash block) {
        return "a_" + Utils.HEX.encode(block.getBytes());
    }

    /** Persist the block-local lifecycle fields at admission (before any pruning). */
    public static void recordActionFact(Block block, BlockStoreInterface store, NetworkParameters params) {
        if (block == null || block.getHash() == null || store == null) {
            return;
        }
        BlockType type = block.getBlockType();
        if (type == BlockType.BLOCKTYPE_TOKEN_CREATION) {
            recordTokenIssuanceFact(block, store);
            return;
        }
        if (type != BlockType.BLOCKTYPE_STAKE && type != BlockType.BLOCKTYPE_EXIT
                && type != BlockType.BLOCKTYPE_SLASHING) {
            return;
        }
        if (type == BlockType.BLOCKTYPE_EXIT) {
            recordExitNonceFact(block, store);
        }
        String text;
        try {
            NetworkParameters p = params != null ? params : store.getParams();
            LifecycleFact fact = lifecycleFact(block, block, 0L, store, p,
                    p != null ? p.getSlotsPerEpoch() : 0L);
            if (fact == null) {
                return;
            }
            long activation = fact.activation();
            if (fact.kind() == 'S' && activation < 0 && p != null) {
                StakeRecord base = StakeService.stakeRecordFromBlock(block, store, p);
                if (base != null) {
                    activation = base.getActivatedEpoch();
                }
            }
            byte[] commitment = fact.kind() == 'S'
                    ? StakeService.randaoCommitmentFromStakeBlock(block) : null;
            text = fact.kind() + "|" + (fact.pubkey() == null ? "-" : Utils.HEX.encode(fact.pubkey()))
                    + "|" + (fact.amount() == null ? "0" : fact.amount().toString())
                    + "|" + (fact.withdrawalCredentials() == null ? "-"
                            : Utils.HEX.encode(fact.withdrawalCredentials()))
                    + "|" + (fact.txHash() == null ? "-" : fact.txHash())
                    + "|" + activation + "|" + fact.evaluationEpoch() + "|"
                    + fact.bondOutputIndex() + "|"
                    + (commitment == null ? "-" : Utils.HEX.encode(commitment));
        } catch (Exception ignore) {
            // Store fixtures / partially initialised test stores may not have
            // valid block payloads; the fold still has the body fallback.
            return;
        }
        try {
            store.savePosState(SERVICE, actionKey(block.getHash()),
                    text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            // F-2: a real store write failure must surface as retryable state
            // instead of admitting a block with a permanently missing fact.
            throw new TransientCheckException(
                    "action fact could not be recorded for " + block.getHash(), e);
        }
    }

    static ActionFact readAction(Sha256Hash blockHash, BlockStoreInterface store) {
        if (blockHash == null || store == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(SERVICE, actionKey(blockHash));
            if (raw == null) {
                return null;
            }
            String[] p = new String(raw, StandardCharsets.UTF_8).split("\\|", -1);
            if (p.length < 8 || p[0].isEmpty()) {
                return null;
            }
            return new ActionFact(p[0].charAt(0),
                    "-".equals(p[1]) ? null : Utils.HEX.decode(p[1]),
                    new BigInteger(p[2]),
                    "-".equals(p[3]) ? null : Utils.HEX.decode(p[3]),
                    "-".equals(p[4]) ? null : Sha256Hash.wrap(p[4]),
                    Long.parseLong(p[5]), Long.parseLong(p[6]), Long.parseLong(p[7]),
                    p.length > 8 && !"-".equals(p[8]) ? Utils.HEX.decode(p[8]) : null);
        } catch (UnsupportedOperationException ignore) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException("action fact is not readable for " + blockHash, e);
        }
    }

    /**
     * Admit-time beacon fact (before confirmation). Gives a pruned/manual store
     * a body-free chain immediately; the confirmation path overwrites it with
     * the accepted reference set once the beacon's references are applied.
     */
    static void recordRawBeaconFact(Block beacon, BlockStoreInterface store, NetworkParameters params) {
        if (beacon == null || store == null || beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON
                || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                || beacon.getTransactions().get(0).getData() == null) {
            return;
        }
        try {
            byte[] existingFact = store.getPosState(SERVICE, key(beacon.getHash()));
            if (existingFact != null && new String(existingFact, StandardCharsets.UTF_8).startsWith("C|1")) {
                return; // confirmed fact is authoritative
            }
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null || ri.getChainlength() < 0) {
                return;
            }
            long slots = params != null && params.getSlotsPerEpoch() > 0 ? params.getSlotsPerEpoch() : 0L;
            boolean epochStart = slots > 0 && SlotService.isEpochStartBeacon(beacon, ri, slots);
            List<Sha256Hash> refs = new ArrayList<>();
            if (ri.getBlocks() != null) {
                for (Sha256Hash h : ri.getBlocks()) {
                    if (h != null) {
                        refs.add(h);
                    }
                }
            }
            refs.sort((a, b) -> a.toString().compareTo(b.toString()));
            StringBuilder sb = new StringBuilder();
            sb.append("R|").append(ri.getChainlength()).append('|').append(epochStart ? '1' : '0')
                    .append('|').append(ri.getPrevRewardHash() == null ? "-" : ri.getPrevRewardHash())
                    .append('\n');
            for (Sha256Hash h : refs) {
                sb.append("B|").append(h).append('\n');
            }
            for (AttestationData att : CasperService.embeddedAttestationsOf(beacon)) {
                String json = net.bigtai.utils.Json.jsonmapper().writeValueAsString(att);
                sb.append("V|").append(Base64.getEncoder().encodeToString(
                        json.getBytes(StandardCharsets.UTF_8))).append('\n');
            }
            for (Sha256Hash ref : refs) {
                ActionFact af = readAction(ref, store);
                if (af == null || af.kind() == 0 || af.pubkey() == null) {
                    continue;
                }
                LifecycleFact e = af.lifecycle(ri.getChainlength(), ref, beacon.getHash());
                boolean applied = true;
                if (e.kind() == 'L') {
                    Boolean outcome = StakeService.slashAppliedOnBranch(beacon.getHash(), ref, store);
                    if (outcome != null) {
                        applied = outcome;
                    }
                }
                e = e.withApplied(applied);
                appendEvent(sb, e);
            }
            store.savePosState(SERVICE, key(beacon.getHash()),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignore) {
            // Body fallback remains available.
        }
    }

    public static void recordRawBeaconFactPublic(Block beacon, BlockStoreInterface store, NetworkParameters params) {
        recordRawBeaconFact(beacon, store, params);
    }

    /** Record (idempotently) the immutable branch fact for a confirming beacon. */
    static void record(Block beacon, Collection<Block> acceptedBlocks, BlockStoreInterface store) {
        if (beacon == null || store == null || beacon.getTransactions() == null
                || beacon.getTransactions().isEmpty() || beacon.getTransactions().get(0).getData() == null) {
            return;
        }
        try {
            byte[] existing = null;
            try {
                existing = store.getPosState(SERVICE, key(beacon.getHash()));
            } catch (Exception ignore) {
                // Minimal fixture stores may not have pos_state yet.
            }
            if (existing != null && new String(existing, StandardCharsets.UTF_8).startsWith("C|1")
                    && (acceptedBlocks == null || acceptedBlocks.isEmpty())) {
                // A pending-drain/empty apply call must not overwrite an
                // already confirmed branch fact with an empty reference set.
                return;
            }
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null || ri.getChainlength() < 0) {
                throw new TransientCheckException(
                        "reward header is not derivable for branch fact " + beacon.getHash());
            }
            NetworkParameters params = beacon.getParams() != null ? beacon.getParams() : store.getParams();
            long slots = params != null ? params.getSlotsPerEpoch() : 0L;
            boolean epochStart = slots > 0 && SlotService.isEpochStartBeacon(beacon, ri, slots);
            List<Block> sorted = new ArrayList<>();
            java.util.Set<Sha256Hash> acceptedHashes = new java.util.HashSet<>();
            if (acceptedBlocks != null) {
                for (Block b : acceptedBlocks) {
                    if (b != null && b.getHash() != null) {
                        sorted.add(b);
                        acceptedHashes.add(b.getHash());
                    }
                }
                sorted.sort((a, b) -> a.getHash().toString().compareTo(b.getHash().toString()));
            }
            // Only references accepted on this branch belong to the confirmed
            // branch fact. A declared-but-vetoed reference must not later read
            // as confirmed from the fact's reference list. A previously
            // accepted reference re-declared by this beacon is accepted here
            // too even though it was not newly confirmed in this batch.
            ReferenceVerdicts.BranchRecorded priorAccepted = null;
            if (acceptedBlocks != null && ri.getBlocks() != null && !ri.getBlocks().isEmpty()) {
                try {
                    priorAccepted = ReferenceVerdicts.recordedOnBranch(store, ri.getPrevRewardHash());
                } catch (Exception ignore) {
                    // Minimal fixture store without a parent summary.
                    priorAccepted = null;
                }
            }
            List<Sha256Hash> refs = new ArrayList<>();
            if (ri.getBlocks() != null) {
                for (Sha256Hash h : ri.getBlocks()) {
                    if (h == null) {
                        continue;
                    }
                    boolean accepted = acceptedBlocks == null
                            || acceptedHashes.contains(h)
                            || (priorAccepted != null && priorAccepted.isAccepted(h));
                    if (accepted) {
                        refs.add(h);
                    }
                }
            }
            refs.sort((a, b) -> a.toString().compareTo(b.toString()));

            List<AttestationData> votes = CasperService.embeddedAttestationsOf(beacon);
            List<LifecycleFact> events = new ArrayList<>();
            for (Block b : sorted) {
                LifecycleFact fact = lifecycleFact(b, beacon, ri.getChainlength(), store, params, slots);
                if (fact != null) {
                    events.add(fact);
                }
            }

            StringBuilder sb = new StringBuilder();
            sb.append("C|1\n");
            sb.append("R|").append(ri.getChainlength()).append('|').append(epochStart ? '1' : '0')
                    .append('|').append(ri.getPrevRewardHash() == null ? "-" : ri.getPrevRewardHash())
                    .append('\n');
            for (Sha256Hash h : refs) {
                sb.append("B|").append(h).append('\n');
            }
            for (AttestationData att : votes) {
                String json = net.bigtai.utils.Json.jsonmapper().writeValueAsString(att);
                sb.append("V|").append(Base64.getEncoder().encodeToString(
                        json.getBytes(StandardCharsets.UTF_8))).append('\n');
            }
            for (LifecycleFact e : events) {
                appendEvent(sb, e);
            }
            store.savePosState(SERVICE, key(beacon.getHash()),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
            // F-2/F-3 repair: the confirmation path owns the branch's confirmed
            // EXIT/TOKEN evidence. Rewrite those admission-time facts/indexes
            // for every accepted block so a transient admission write failure
            // can never leave a confirmed branch block permanently unindexed.
            for (Block b : sorted) {
                if (b.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                    recordExitNonceFact(b, store);
                } else if (b.getBlockType() == BlockType.BLOCKTYPE_TOKEN_CREATION) {
                    recordTokenIssuanceFact(b, store);
                }
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "branch fact could not be recorded for beacon " + beacon.getHash(), e);
        }
    }

    private static LifecycleFact lifecycleFact(Block block, Block beacon, long position,
            BlockStoreInterface store, NetworkParameters params, long slots) {
        try {
            ActionFact stored = block == null ? null : readAction(block.getHash(), store);
            if (stored != null && stored.kind() != 0 && stored.pubkey() != null) {
                long eval = stored.evaluationEpoch();
                boolean applied = true;
                if (stored.kind() == 'L' && beacon != null) {
                    Boolean outcome = StakeService.slashAppliedOnBranch(beacon.getHash(), block.getHash(), store);
                    if (outcome != null) {
                        applied = outcome;
                    }
                }
                return new LifecycleFact(position, block.getHash(), stored.kind(), stored.pubkey(),
                        stored.amount(), stored.withdrawalCredentials(), stored.txHash(),
                        stored.activation(), eval, beacon == null ? null : beacon.getHash(),
                        stored.bondOutputIndex(), applied);
            }
            char kind;
            byte[] pubkey = null;
            BigInteger amount = null;
            byte[] creds = null;
            Sha256Hash txHash = null;
            long activation = -1L;
            long evalEpoch = -1L;
            long bondOutputIndex = -1L;
            if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                kind = 'S';
                if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
                    return null;
                }
                Transaction tx = block.getTransactions().get(0);
                if (!StakeService.STAKE_DATA_CLASS.equals(tx.getDataClassName())
                        || tx.getData() == null) {
                    return null;
                }
                byte[][] parts = StakeService.parseStakeDepositData(tx.getData());
                if (parts.length < 2 || parts[0] == null) {
                    return null;
                }
                Coin coin = null;
                for (int i = 0; i < tx.getOutputs().size(); i++) {
                    TransactionOutput out = tx.getOutput(i);
                    if (out.getValue().isBIG()
                            && out.getValue().getValue().compareTo(StakeService.MIN_STAKE) >= 0) {
                        coin = out.getValue();
                        bondOutputIndex = i;
                        break;
                    }
                }
                if (coin == null) {
                    return null;
                }
                pubkey = parts[0];
                creds = parts[1];
                amount = coin.getValue();
                txHash = tx.getHash();
                activation = -1L;
                try {
                    StakeRecord base = StakeService.stakeRecordFromBlock(block, store, params);
                    if (base != null) {
                        activation = base.getActivatedEpoch();
                    }
                } catch (Exception ignore) {
                    long eval = safeEvaluationEpoch(block, store, slots);
                    activation = eval <= 0 ? 0L : eval + StakeService.MAX_SEED_LOOKAHEAD + 1;
                }
                evalEpoch = safeEvaluationEpoch(block, store, slots);
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                kind = 'X';
                if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
                    return null;
                }
                Transaction tx = block.getTransactions().get(0);
                if (!StakeService.EXIT_DATA_CLASS.equals(tx.getDataClassName())
                        || tx.getData() == null) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> data = net.bigtai.utils.Json.jsonmapper().readValue(tx.getData(), Map.class);
                String hex = data == null ? null : (String) data.get("pubkey");
                if (hex == null) {
                    return null;
                }
                pubkey = Utils.HEX.decode(hex);
                evalEpoch = safeEvaluationEpoch(block, store, slots);
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
                kind = 'L';
                if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
                    return null;
                }
                Transaction tx = block.getTransactions().get(0);
                if (!StakeService.SLASHING_DATA_CLASS.equals(tx.getDataClassName())
                        || tx.getData() == null) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> data = net.bigtai.utils.Json.jsonmapper().readValue(tx.getData(), Map.class);
                if (data == null || Boolean.TRUE.equals(data.get("proposal"))) {
                    return null;
                }
                AttestationData att = net.bigtai.utils.Json.jsonmapper()
                        .convertValue(data.get("attestation1"), AttestationData.class);
                pubkey = att == null ? null : att.getValidatorPubkey();
                evalEpoch = safeEvaluationEpoch(block, store, slots);
            } else {
                return null;
            }
            if (pubkey == null) {
                return null;
            }
            boolean applied = true;
            if (kind == 'L' && beacon != null && !block.getHash().equals(beacon.getHash())) {
                Boolean outcome = StakeService.slashAppliedOnBranch(beacon.getHash(), block.getHash(), store);
                if (outcome != null) {
                    applied = outcome;
                }
            }
            return new LifecycleFact(position, block.getHash(), kind, pubkey, amount, creds, txHash,
                    activation, evalEpoch, beacon.getHash(), bondOutputIndex, applied);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "lifecycle fact could not be derived for block " + block.getHash(), e);
        }
    }

    private static long safeEvaluationEpoch(Block block, BlockStoreInterface store, long slots) {
        if (slots <= 0) {
            return -1L;
        }
        try {
            return StakeService.evaluationEpoch(block, store, slots);
        } catch (Exception e) {
            return -1L;
        }
    }

    private static void appendEvent(StringBuilder sb, LifecycleFact e) {
        sb.append("E|").append(e.position()).append('|').append(e.blockHash()).append('|')
                .append(e.kind()).append('|')
                .append(e.pubkey() == null ? "-" : Utils.HEX.encode(e.pubkey())).append('|')
                .append(e.amount() == null ? "0" : e.amount().toString()).append('|')
                .append(e.withdrawalCredentials() == null ? "-"
                        : Utils.HEX.encode(e.withdrawalCredentials())).append('|')
                .append(e.txHash() == null ? "-" : e.txHash()).append('|')
                .append(e.activation()).append('|')
                .append(e.evaluationEpoch()).append('|')
                .append(e.confirmingBeacon() == null ? "-" : e.confirmingBeacon()).append('|')
                .append(e.bondOutputIndex()).append('|')
                .append(e.applied() ? "A" : "N").append('\n');
    }

    /**
     * Persist the applied/no-op outcome of a SLASHING block in the confirming
     * beacon's immutable lifecycle fact. A deterministic no-op never enters the
     * fold as an applied slash, so confirming old evidence after a re-stake
     * cannot end the later generation in the branch view.
     */
    public static void updateSlashOutcome(Sha256Hash confirmingBeacon, Sha256Hash slashingBlock,
            boolean applied, BlockStoreInterface store) {
        if (confirmingBeacon == null || slashingBlock == null || store == null) {
            return;
        }
        try {
            byte[] raw = store.getPosState(SERVICE, key(confirmingBeacon));
            if (raw == null) {
                return;
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            StringBuilder sb = new StringBuilder();
            boolean changed = false;
            for (String line : text.split("\n")) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] p = line.split("\\|", -1);
                if ("E".equals(p[0]) && p.length >= 12 && "L".equals(p[3])
                        && slashingBlock.toString().equals(p[2])) {
                    String status = applied ? "A" : "N";
                    if (p.length >= 13) {
                        if (!status.equals(p[12])) {
                            p[12] = status;
                            changed = true;
                        }
                        line = String.join("|", p);
                    } else {
                        line = line + "|" + status;
                        changed = true;
                    }
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
            if (changed) {
                sb.append('\n');
                store.savePosState(SERVICE, key(confirmingBeacon),
                        sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (UnsupportedOperationException ignore) {
            // minimal fixture store
        } catch (Exception e) {
            throw new TransientCheckException(
                    "slash outcome could not be recorded in branch fact for beacon " + confirmingBeacon, e);
        }
    }

    public static BeaconFact read(Sha256Hash beacon, BlockStoreInterface store) {
        if (beacon == null || store == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(SERVICE, key(beacon));
            if (raw == null) {
                return null;
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            long chainlength = -1L;
            boolean epochStart = false;
            boolean confirmedFact = false;
            Sha256Hash prevReward = null;
            List<Sha256Hash> refs = new ArrayList<>();
            List<AttestationData> votes = new ArrayList<>();
            List<LifecycleFact> events = new ArrayList<>();
            for (String line : text.split("\n")) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] p = line.split("\\|", -1);
                if ("C".equals(p[0]) && p.length >= 2) {
                    confirmedFact = "1".equals(p[1]);
                } else if ("R".equals(p[0]) && p.length >= 4) {
                    chainlength = Long.parseLong(p[1]);
                    epochStart = "1".equals(p[2]);
                    prevReward = "-".equals(p[3]) || p[3].isEmpty() ? null : Sha256Hash.wrap(p[3]);
                } else if ("B".equals(p[0]) && p.length >= 2 && !p[1].isEmpty()) {
                    refs.add(Sha256Hash.wrap(p[1]));
                } else if ("V".equals(p[0]) && p.length >= 2) {
                    String json = new String(Base64.getDecoder().decode(p[1]), StandardCharsets.UTF_8);
                    AttestationData att = net.bigtai.utils.Json.jsonmapper()
                            .readValue(json, AttestationData.class);
                    if (att != null) {
                        votes.add(att);
                    }
                } else if ("E".equals(p[0]) && p.length >= 12) {
                    boolean applied = p.length < 13 || !"N".equals(p[12]);
                    events.add(new LifecycleFact(Long.parseLong(p[1]), Sha256Hash.wrap(p[2]),
                            p[3].charAt(0), "-".equals(p[4]) ? null : Utils.HEX.decode(p[4]),
                            new BigInteger(p[5]),
                            "-".equals(p[6]) ? null : Utils.HEX.decode(p[6]),
                            "-".equals(p[7]) ? null : Sha256Hash.wrap(p[7]),
                            Long.parseLong(p[8]), Long.parseLong(p[9]),
                            "-".equals(p[10]) ? null : Sha256Hash.wrap(p[10]),
                            Long.parseLong(p[11]), applied));
                }
            }
            if (chainlength < 0) {
                return null;
            }
            return new BeaconFact(beacon, chainlength, epochStart, prevReward,
                    Collections.unmodifiableList(refs), Collections.unmodifiableList(votes),
                    Collections.unmodifiableList(events), confirmedFact);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("branch fact is not readable for " + beacon, e);
        }
    }
}
