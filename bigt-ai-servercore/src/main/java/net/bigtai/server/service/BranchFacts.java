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

    static final String SERVICE = "brfact";
    private static final String KEY_PREFIX = "b_";

    private BranchFacts() {
    }

    /** One terminal lifecycle event produced by a confirmed block on a branch position. */
    record LifecycleFact(long position, Sha256Hash blockHash, char kind, byte[] pubkey,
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

    record BeaconFact(Sha256Hash hash, long chainlength, boolean epochStart, Sha256Hash prevReward,
            List<Sha256Hash> references, List<AttestationData> embeddedVotes,
            List<LifecycleFact> events, boolean confirmed) {
    }

    /** Per-block lifecycle fields, persisted when the block is admitted to the store. */
    record ActionFact(char kind, byte[] pubkey, BigInteger amount, byte[] withdrawalCredentials,
            Sha256Hash txHash, long activation, long evaluationEpoch, long bondOutputIndex) {
        LifecycleFact lifecycle(long position, Sha256Hash blockHash, Sha256Hash confirmingBeacon) {
            return new LifecycleFact(position, blockHash, kind, pubkey, amount,
                    withdrawalCredentials, txHash, activation, evaluationEpoch,
                    confirmingBeacon, bondOutputIndex, true);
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
        if (type != BlockType.BLOCKTYPE_STAKE && type != BlockType.BLOCKTYPE_EXIT
                && type != BlockType.BLOCKTYPE_SLASHING) {
            return;
        }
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
            String text = fact.kind() + "|" + (fact.pubkey() == null ? "-" : Utils.HEX.encode(fact.pubkey()))
                    + "|" + (fact.amount() == null ? "0" : fact.amount().toString())
                    + "|" + (fact.withdrawalCredentials() == null ? "-"
                            : Utils.HEX.encode(fact.withdrawalCredentials()))
                    + "|" + (fact.txHash() == null ? "-" : fact.txHash())
                    + "|" + activation + "|" + fact.evaluationEpoch() + "|"
                    + fact.bondOutputIndex();
            store.savePosState(SERVICE, actionKey(block.getHash()),
                    text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignore) {
            // Store fixtures / partially initialised test stores may not have
            // pos_state yet; the fold still has the body fallback.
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
                    Long.parseLong(p[5]), Long.parseLong(p[6]), Long.parseLong(p[7]));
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

    static BeaconFact read(Sha256Hash beacon, BlockStoreInterface store) {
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
