package net.bigtai.server.service;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.store.BlockStoreInterface;

/**
 * Shared fixture for the value-real inactivity leak (H3, 2026-12-01).
 *
 * <p>Models the store surfaces the leak touches — stake rows, the bond SET,
 * {@code outputs} (UTXO rows) and {@code pos_state} — with the same semantics
 * as the PostgreSQL store: a bond row is only returned for a CONFIRMED block,
 * an output is identified by {@code (block, tx, index)}, and a "burn" is a
 * spent output whose spender is {@link Sha256Hash#ZERO_HASH} (C1).
 */
final class LeakBondFixture implements InvocationHandler {

    static final long FINALIZED_EPOCH = 4;
    static final long LEAK_EPOCH = 11;

    final NetworkParameters params;
    final long slots;
    final Map<String, StakeRecord> deposits = new LinkedHashMap<>();
    final List<StakeBond> bonds = new ArrayList<>();
    /** (block, tx, index) -> UTXO row. */
    final Map<String, UTXO> outputs = new LinkedHashMap<>();
    final Map<String, byte[]> pos = new HashMap<>();
    final Map<Sha256Hash, Block> blocks = new HashMap<>();
    final Set<Sha256Hash> pruned = new HashSet<>();
    final Map<Long, Block> blocksByEpoch = new HashMap<>();
    final Map<Sha256Hash, BlockEvaluation> evaluations = new HashMap<>();
    final Map<Long, Sha256Hash> rewardConfirmedAtHeight = new HashMap<>();
    final Map<Sha256Hash, Long> rewardChainlength = new HashMap<>();
    Block genesis;
    Block boundary;

    /** Fail the next mint (a crash between the burn and the replacement output). */
    boolean failNextMint;
    /** Fail after the replacement bond row is deleted (a crash mid-revert). */
    boolean failAfterBondDelete;
    int mintAttempts;

    LeakBondFixture() {
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
    }

    // ---- chain -----------------------------------------------------------

    /**
     * genesis &lt;- b1 &lt;- ... &lt;- b11 &lt;- boundary(12 × slots).
     *
     * <p>Votes for epochs 1..4 establish finality at epoch 4 and then stall, so
     * epoch 11 is past the leak threshold. Strict finality needs more than 2/3
     * of the active stake, so the caller must pass voters covering that share. When
     * {@code onlineValidator} is given it also attests epoch 11, so it is the
     * one participant the leak must leave alone.
     */
    void buildChain(PQKey onlineValidator, List<PQKey> finalityVoters) throws Exception {
        buildChain(onlineValidator, finalityVoters, false);
    }

    /**
     * H1 regression: the "online" validator casts its boundary vote for an
     * ADJACENT target epoch (not {@link #LEAK_EPOCH}). The old leak union
     * counted that adjacent vote as proof of being online for LEAK_EPOCH.
     */
    void buildChainWithOnlineVoteTarget(PQKey onlineValidator, List<PQKey> finalityVoters,
            long onlineVoteTargetEpoch) throws Exception {
        buildChain(onlineValidator, finalityVoters, false, onlineVoteTargetEpoch);
    }

    /** {@code bogusOnlineTarget} puts the online vote at a non-canonical checkpoint. */
    void buildChain(PQKey onlineValidator, List<PQKey> finalityVoters, boolean bogusOnlineTarget)
            throws Exception {
        buildChain(onlineValidator, finalityVoters, bogusOnlineTarget, LEAK_EPOCH);
    }

    private void buildChain(PQKey onlineValidator, List<PQKey> finalityVoters, boolean bogusOnlineTarget,
            long onlineVoteTargetEpoch) throws Exception {
        List<OnlineVote> onlineVotes = new ArrayList<>();
        if (onlineValidator != null) {
            onlineVotes.add(new OnlineVote(onlineValidator, onlineVoteTargetEpoch, false));
        }
        buildChain(finalityVoters, onlineVotes, null, bogusOnlineTarget);
    }

    /** Boundary-vote instruction for the multi-validator leak regressions. */
    static final class OnlineVote {
        final PQKey key;
        final long targetEpoch;
        final boolean equivocate;
        final Long sourceEpochOverride;
        final Sha256Hash sourceCheckpointOverride;

        OnlineVote(PQKey key, long targetEpoch, boolean equivocate) {
            this(key, targetEpoch, equivocate, null, null);
        }

        OnlineVote(PQKey key, long targetEpoch, boolean equivocate,
                Long sourceEpochOverride, Sha256Hash sourceCheckpointOverride) {
            this.key = key;
            this.targetEpoch = targetEpoch;
            this.equivocate = equivocate;
            this.sourceEpochOverride = sourceEpochOverride;
            this.sourceCheckpointOverride = sourceCheckpointOverride;
        }

        static OnlineVote target(PQKey key, long targetEpoch) {
            return new OnlineVote(key, targetEpoch, false);
        }

        static OnlineVote equivocating(PQKey key, long targetEpoch) {
            return new OnlineVote(key, targetEpoch, true);
        }

        /** Vote for the right target epoch but an UNJUSTIFIED source checkpoint. */
        static OnlineVote unjustifiedSource(PQKey key, long targetEpoch, long sourceEpoch,
                Sha256Hash sourceCheckpoint) {
            return new OnlineVote(key, targetEpoch, false, sourceEpoch, sourceCheckpoint);
        }
    }

    /**
     * Full-chain leak fixture with per-validator boundary behaviour:
     * {@code onlineVotes} may target the leak epoch, an adjacent epoch, or
     * equivocate; {@code everyEpochVoter}, when non-null, votes for every
     * target epoch 1..LEAK_EPOCH.
     */
    void buildChain(List<PQKey> finalityVoters, List<OnlineVote> onlineVotes, PQKey everyEpochVoter)
            throws Exception {
        buildChain(finalityVoters, onlineVotes, everyEpochVoter, false);
    }

    private void buildChain(List<PQKey> finalityVoters, List<OnlineVote> onlineVotes,
            PQKey everyEpochVoter, boolean bogusOnlineTarget) throws Exception {
        Block prev = UtilGeneseBlock.createGenesis(params);
        genesis = prev;
        put(prev);
        // A vote must be embedded within the attestation inclusion window of
        // its target. Carry epoch e's votes in the NEXT beacon (e+1), never in
        // one boundary block many epochs later.
        List<AttestationData> pendingVotes = new ArrayList<>();
        for (long e = 1; e <= LEAK_EPOCH; e++) {
            Block b = beacon(prev, e * slots, pendingVotes);
            put(b);
            blocksByEpoch.put(e, b);
            prev = b;
            pendingVotes = new ArrayList<>();
            if (e <= FINALIZED_EPOCH) {
                for (PQKey voter : finalityVoters) {
                    pendingVotes.add(vote(voter, e, blockAt(e), blockAt(e - 1)));
                }
            }
            if (everyEpochVoter != null && e > FINALIZED_EPOCH && e < LEAK_EPOCH) {
                pendingVotes.add(vote(everyEpochVoter, e, blockAt(e), blockAt(e - 1)));
            }
        }
        List<AttestationData> boundaryVotes = new ArrayList<>();
        if (everyEpochVoter != null) {
            boundaryVotes.add(canonicalOnlineVote(everyEpochVoter, LEAK_EPOCH, bogusOnlineTarget));
        }
        if (onlineVotes != null) {
            for (OnlineVote spec : onlineVotes) {
                AttestationData onlineVote = canonicalOnlineVote(spec.key, spec.targetEpoch,
                        bogusOnlineTarget, spec.sourceEpochOverride, spec.sourceCheckpointOverride);
                boundaryVotes.add(onlineVote);
                if (spec.equivocate) {
                    AttestationData conflicting = canonicalOnlineVote(spec.key, spec.targetEpoch, false);
                    conflicting.setTargetCheckpoint(Sha256Hash.of(("equivocation-" + spec.targetEpoch
                            + "-" + Utils.HEX.encode(spec.key.getPubKey()))
                            .getBytes(StandardCharsets.UTF_8)));
                    conflicting.setSignature(spec.key.sign(conflicting.signingHash(params)).serialize());
                    boundaryVotes.add(conflicting);
                }
            }
        }
        Block b = beacon(prev, (LEAK_EPOCH + 1) * slots, boundaryVotes);
        put(b);
        boundary = b;
        pos.put("casper/ckpt_0", (genesis.getHash().toString() + ",true,true")
                .getBytes(StandardCharsets.UTF_8));
        pos.put("casper/ckpt_" + FINALIZED_EPOCH,
                (blockAt(FINALIZED_EPOCH).getHash().toString() + ",true,true")
                        .getBytes(StandardCharsets.UTF_8));
    }

    private AttestationData canonicalOnlineVote(PQKey key, long targetEpoch, boolean bogusOnlineTarget) {
        return canonicalOnlineVote(key, targetEpoch, bogusOnlineTarget, null, null);
    }

    private AttestationData canonicalOnlineVote(PQKey key, long targetEpoch, boolean bogusOnlineTarget,
            Long sourceEpochOverride, Sha256Hash sourceCheckpointOverride) {
        long sourceEpoch = sourceEpochOverride != null ? sourceEpochOverride : FINALIZED_EPOCH;
        Block sourceBlock = sourceCheckpointOverride != null ? null : blockAt(sourceEpoch);
        AttestationData onlineVote = vote(key, targetEpoch,
                blockAt(targetEpoch), sourceBlock != null ? sourceBlock : blockAt(FINALIZED_EPOCH));
        // 2026-12-22 item 7: an online vote must carry a canonical and
        // JUSTIFIED source. The fixture finalizes epochs 1..4, so the
        // boundary vote sources the last finalized checkpoint unless the test
        // deliberately overrides it.
        onlineVote.setSourceEpoch(sourceEpoch);
        onlineVote.setSourceCheckpoint(sourceCheckpointOverride != null
                ? sourceCheckpointOverride : blockAt(sourceEpoch).getHash());
        if (bogusOnlineTarget) {
            onlineVote.setTargetCheckpoint(Sha256Hash.of("not-the-boundary".getBytes()));
        }
        onlineVote.setSignature(key.sign(onlineVote.signingHash(params)).serialize());
        return onlineVote;
    }

    Block blockAt(long epoch) {
        return epoch == 0 ? genesis : blocksByEpoch.get(epoch);
    }

    /** Persist branch facts for every beacon, as the confirmation path does. */
    void recordFacts() {
        for (long e = 1; e <= LEAK_EPOCH; e++) {
            Block b = blocksByEpoch.get(e);
            if (b != null) {
                BranchFacts.record(b, List.of(), proxy());
            }
        }
        if (boundary != null) {
            BranchFacts.record(boundary, List.of(), proxy());
        }
    }

    /** Simulate physical pruning of a confirmed beacon body. */
    void prune(Block block) {
        blocks.remove(block.getHash());
        pruned.add(block.getHash());
    }

    private Block beacon(Block prev, long chainlength, List<AttestationData> attestations) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setTime(1_700_000_000L + chainlength);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prev.getHash());
        ri.setBlocks(new HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (attestations != null && !attestations.isEmpty()) {
            for (AttestationData a : attestations) {
                ValidatorPubkeyIndex.register(a.getValidatorPubkey());
            }
            SlotData sd = new SlotData(chainlength, chainlength / slots, 0, prev.getHash());
            sd.setAttestations(attestations);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(attestations));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        return b;
    }

    /**
     * 2026-12-20 review item 1: honest votes carry a WALL-CLOCK slot counted
     * from the 2018 origin, not a chain-position slot. ``targetEpoch`` (the
     * chain epoch a vote is counted for) is intentionally independent of the
     * vote's own epoch. Building votes in chain-position space hid the leak
     * regression, so the fixture now mirrors the real duty service.
     */
    static final long WALL_CLOCK_EPOCH = 50_000L;

    private AttestationData vote(PQKey key, long targetEpoch, Block target, Block source) {
        AttestationData a = new AttestationData();
        a.setEpoch(WALL_CLOCK_EPOCH);
        // The vote's OWN epoch/slot are wall-clock, but the FFG source/target
        // are chain epochs; the duty links target e to source e-1 (or the
        // justified checkpoint).
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target.getHash());
        a.setSourceCheckpoint(source.getHash());
        a.setTargetCheckpoint(target.getHash());
        a.setValidatorPubkey(key.getPubKey());
        // Consensus counts only authentic votes: at the validator's assigned slot.
        a.setSlot(net.bigtai.core.AttestationData.assignedSlot(a.getValidatorPubkey(),
                WALL_CLOCK_EPOCH, params.getSlotsPerEpoch()));
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    // ---- stake -----------------------------------------------------------

    StakeRecord deposit(PQKey key, BigInteger amount) {
        StakeRecord record = new StakeRecord(key.getPubKey(), amount, null);
        record.setActivatedEpoch(0);
        deposits.put(Utils.HEX.encode(key.getPubKey()), record);
        return record;
    }

    /**
     * Adds a bonded output exactly as {@code applyStakeBlock} records it: a
     * UTXO of a CONFIRMED STAKE block plus the bond row that guards it.
     */
    StakeBond bondedOutput(byte[] pubkey, BigInteger amount) {
        Sha256Hash blockHash = Sha256Hash.of(("stake-block-" + bonds.size()).getBytes());
        Sha256Hash txHash = Sha256Hash.of(("stake-tx-" + bonds.size()).getBytes());
        Block stakeBlock = Block.createBlock(params, genesis, genesis);
        stakeBlock.setBlockType(BlockType.BLOCKTYPE_STAKE);
        blocks.put(blockHash, stakeBlock);
        BlockEvaluation evaluation = BlockEvaluation.build(blockHash, 0, 0, 0, 0, 0, true);
        evaluation.setConfirmed(true);
        evaluations.put(blockHash, evaluation);
        UTXO utxo = utxo(blockHash, txHash, 0, amount, outputScript(pubkey), address(pubkey));
        outputs.put(key(blockHash, txHash, 0), utxo);
        StakeBond bond = new StakeBond(blockHash, txHash, 0, pubkey, amount, 0);
        bonds.add(bond);
        StakeRecord record = deposits.get(Utils.HEX.encode(pubkey));
        record.setBlockHash(blockHash);
        record.setTxHash(txHash);
        return bond;
    }

    private UTXO utxo(Sha256Hash blockHash, Sha256Hash txHash, long index, BigInteger amount, byte[] script,
            String address) {
        UTXO out = new UTXO();
        out.setBlockHash(blockHash);
        out.setHash(txHash);
        out.setIndex(index);
        out.setValue(new Coin(amount, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID));
        out.setTokenid(net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID_STRING);
        out.setScript(new Script(script));
        out.setAddress(address);
        out.setCoinbase(true);
        out.setConfirmed(true);
        out.setSpent(false);
        return out;
    }

    byte[] outputScript(byte[] pubkey) {
        return ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pubkey)).getProgram();
    }

    String address(byte[] pubkey) {
        return net.bigtai.core.Address.fromHash160(params, Utils.sha256hash160(pubkey)).toBase58();
    }

    BigInteger bondTotal(byte[] pubkey) {
        BigInteger sum = BigInteger.ZERO;
        for (StakeBond bond : bonds) {
            // C2: the durable row survives a burn; only the LIVE set is value.
            if (java.util.Arrays.equals(bond.getPubkey(), pubkey) && bond.getBurnedAt() < 0) {
                sum = sum.add(bond.getAmount());
            }
        }
        return sum;
    }

    List<StakeBond> bondsOf(byte[] pubkey) {
        List<StakeBond> out = new ArrayList<>();
        for (StakeBond bond : bonds) {
            if (java.util.Arrays.equals(bond.getPubkey(), pubkey) && bond.getBurnedAt() < 0) {
                out.add(bond);
            }
        }
        return out;
    }

    List<StakeBond> bondsIncludingBurnedOf(byte[] pubkey) {
        List<StakeBond> out = new ArrayList<>();
        for (StakeBond bond : bonds) {
            if (java.util.Arrays.equals(bond.getPubkey(), pubkey)) {
                out.add(bond);
            }
        }
        return out;
    }

    BigInteger amount(byte[] pubkey) {
        StakeRecord record = deposits.get(Utils.HEX.encode(pubkey));
        return record == null ? BigInteger.ZERO : record.getAmount();
    }

    UTXO output(Sha256Hash blockHash, Sha256Hash txHash, long index) {
        return outputs.get(key(blockHash, txHash, index));
    }

    boolean isBurned(UTXO out) {
        return out != null && out.isSpent() && Sha256Hash.ZERO_HASH.equals(out.getSpenderBlockHash());
    }

    // ---- store proxy -----------------------------------------------------

    BlockStoreInterface proxy() {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
    }

    private void put(Block block) {
        blocks.put(block.getHash(), block);
        evaluations.computeIfAbsent(block.getHash(),
                h -> BlockEvaluation.build(h, 0, 0, 0, 0, 0, true));
        long cl = -1L;
        if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            cl = 0L;
        } else if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                && block.getTransactions() != null && !block.getTransactions().isEmpty()) {
            try {
                RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
                if (ri != null) {
                    cl = ri.getChainlength();
                }
            } catch (Exception ignored) {
                // non-reward fixture block
            }
        }
        if (cl >= 0) {
            rewardChainlength.put(block.getHash(), cl);
            rewardConfirmedAtHeight.put(cl, block.getHash());
        }
    }

    private static String key(Sha256Hash blockHash, Sha256Hash txHash, long index) {
        return (blockHash == null ? "-" : blockHash.toString()) + "|"
                + (txHash == null ? "-" : txHash.toString()) + "|" + index;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] arguments) {
        switch (method.getName()) {
            case "getActiveStakeDeposits":
            case "getActiveStakeDepositsOnAncestry":
                return new ArrayList<>(deposits.values());
            case "getAllStakeDeposits":
                return new ArrayList<>(deposits.values());
            case "getStakeDeposit": {
                byte[] pubkey = (byte[]) arguments[0];
                for (StakeRecord record : deposits.values()) {
                    if (java.util.Arrays.equals(record.getPubkey(), pubkey)) {
                        return record;
                    }
                }
                return null;
            }
            case "saveStakeDeposit": {
                StakeRecord record = (StakeRecord) arguments[0];
                deposits.put(Utils.HEX.encode(record.getPubkey()), record);
                return null;
            }
            case "updateStakeDepositAmount": {
                byte[] pubkey = (byte[]) arguments[0];
                StakeRecord record = deposits.get(Utils.HEX.encode(pubkey));
                if (record != null) {
                    record.setAmount(BigInteger.valueOf((Long) arguments[1]));
                    if (arguments[2] != null) {
                        record.setBlockHash((Sha256Hash) arguments[2]);
                    }
                    if (arguments[3] != null) {
                        record.setTxHash((Sha256Hash) arguments[3]);
                    }
                    if (arguments[4] != null) {
                        record.setActivatedEpoch((Long) arguments[4]);
                    }
                }
                return null;
            }
            case "deleteStakeDeposit": {
                deposits.remove(Utils.HEX.encode((byte[]) arguments[0]));
                return null;
            }
            case "getStakeBonds":
            case "getStakeBondsIncludingBurned": {
                boolean includeBurned = "getStakeBondsIncludingBurned".equals(method.getName());
                byte[] pubkey = (byte[]) arguments[0];
                List<StakeBond> out = new ArrayList<>();
                for (StakeBond bond : bonds) {
                    if (!java.util.Arrays.equals(bond.getPubkey(), pubkey)) {
                        continue;
                    }
                    if (!includeBurned && bond.getBurnedAt() >= 0) {
                        continue; // live view
                    }
                    BlockEvaluation evaluation = evaluations.get(bond.getBlockHash());
                    if (includeBurned || (evaluation != null && evaluation.isConfirmed())) {
                        out.add(bond);
                    }
                }
                return out;
            }
            case "getStakeBondBurnPosition": {
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(arguments[0]) && bond.getTxHash().equals(arguments[1])
                            && bond.getOutputIndex() == (Long) arguments[2]
                            && java.util.Objects.equals(bond.getBurnedBy(), arguments[3])) {
                        return bond.getBurnedAt();
                    }
                }
                return -1L;
            }
            case "getStakeBondBurns": {
                List<Sha256Hash> out = new ArrayList<>();
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(arguments[0]) && bond.getTxHash().equals(arguments[1])
                            && bond.getOutputIndex() == (Long) arguments[2]
                            && bond.getBurnedBy() != null) {
                        out.add(bond.getBurnedBy());
                    }
                }
                return out;
            }
            case "markStakeBondBurned": {
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(arguments[0]) && bond.getTxHash().equals(arguments[1])
                            && bond.getOutputIndex() == (Long) arguments[2]) {
                        bond.setBurnedAt((Long) arguments[3]);
                        bond.setBurnedBy(arguments.length > 4 ? (Sha256Hash) arguments[4] : null);
                    }
                }
                return null;
            }
            case "clearStakeBondBurned": {
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(arguments[0]) && bond.getTxHash().equals(arguments[1])
                            && bond.getOutputIndex() == (Long) arguments[2]) {
                        bond.setBurnedAt(-1L);
                        bond.setBurnedBy(null);
                    }
                }
                return null;
            }
            case "clearStakeBondBurnedBy": {
                // C2: only the named branch's burn is undone.
                Sha256Hash burnedBy = (Sha256Hash) arguments[3];
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(arguments[0]) && bond.getTxHash().equals(arguments[1])
                            && bond.getOutputIndex() == (Long) arguments[2]
                            && (bond.getBurnedBy() == null || bond.getBurnedBy().equals(burnedBy))) {
                        bond.setBurnedAt(-1L);
                        bond.setBurnedBy(null);
                    }
                }
                return null;
            }
            case "getStakeBondByOutput":
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(arguments[0]) && bond.getTxHash().equals(arguments[1])
                            && bond.getOutputIndex() == (Long) arguments[2]) {
                        return bond;
                    }
                }
                return null;
            case "saveStakeBond": {
                StakeBond bond = (StakeBond) arguments[0];
                for (StakeBond existing : bonds) {
                    if (existing.getBlockHash().equals(bond.getBlockHash())
                            && existing.getTxHash().equals(bond.getTxHash())
                            && existing.getOutputIndex() == bond.getOutputIndex()) {
                        return null; // ON CONFLICT DO NOTHING
                    }
                }
                bonds.add(bond);
                return null;
            }
            case "deleteStakeBond": {
                bonds.removeIf(bond -> bond.getBlockHash().equals(arguments[0])
                        && bond.getTxHash().equals(arguments[1])
                        && bond.getOutputIndex() == (Long) arguments[2]);
                if (failAfterBondDelete) {
                    failAfterBondDelete = false;
                    throw new IllegalStateException("injected post-delete revert failure");
                }
                return null;
            }
            case "deleteStakeBondsByPubkey": {
                byte[] pubkey = (byte[]) arguments[0];
                bonds.removeIf(bond -> java.util.Arrays.equals(bond.getPubkey(), pubkey));
                return null;
            }
            case "deleteStakeBondsByBlock": {
                Sha256Hash blockHash = (Sha256Hash) arguments[0];
                bonds.removeIf(bond -> bond.getBlockHash().equals(blockHash));
                return null;
            }
            case "getStakeBondsByBlock": {
                Sha256Hash blockHash = (Sha256Hash) arguments[0];
                List<StakeBond> out = new ArrayList<>();
                for (StakeBond bond : bonds) {
                    if (bond.getBlockHash().equals(blockHash)) {
                        out.add(bond);
                    }
                }
                return out;
            }
            case "getTransactionOutput":
                return outputs.get(key((Sha256Hash) arguments[0], (Sha256Hash) arguments[1],
                        (Long) arguments[2]));
            case "addUnspentTransactionOutput": {
                @SuppressWarnings("unchecked")
                List<UTXO> utxos = (List<UTXO>) arguments[0];
                mintAttempts++;
                if (failNextMint) {
                    failNextMint = false;
                    throw new IllegalStateException("injected mint failure");
                }
                for (UTXO out : utxos) {
                    outputs.putIfAbsent(key(out.getBlockHash(), out.getTxHash(), out.getIndex()), out);
                }
                return null;
            }
            case "updateTransactionOutputSpent": {
                UTXO out = outputs.get(key((Sha256Hash) arguments[0], (Sha256Hash) arguments[1],
                        (Long) arguments[2]));
                if (out != null) {
                    out.setSpent((Boolean) arguments[3]);
                    out.setSpenderBlockHash((Sha256Hash) arguments[4]);
                }
                return null;
            }
            case "getPosState":
                return pos.get(arguments[0] + "/" + arguments[1]);
            case "savePosState":
                pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                return null;
            case "deletePosState":
                pos.remove(arguments[0] + "/" + arguments[1]);
                return null;
            case "getPosStateKeysByServicePrefix": {
                String prefix = arguments[0] + "/" + arguments[1];
                java.util.Set<String> out = new java.util.HashSet<>();
                for (String stored : pos.keySet()) {
                    if (stored.startsWith(prefix)) {
                        out.add(stored.substring((arguments[0] + "/").length()));
                    }
                }
                return out;
            }
            case "getPosStateByServicePrefix": {
                String prefix = arguments[0] + "/" + arguments[1];
                Map<String, byte[]> out = new HashMap<>();
                for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        out.put(e.getKey().substring((arguments[0] + "/").length()), e.getValue());
                    }
                }
                return out;
            }
            case "getPosStateByService": {
                String prefix = arguments[0] + "/";
                Map<String, byte[]> out = new HashMap<>();
                for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        out.put(e.getKey().substring(prefix.length()), e.getValue());
                    }
                }
                return out;
            }
            case "getBlockEvaluationsByhashs":
                return evaluations.get(arguments[0]);
            case "get":
                return blocks.get(arguments[0]);
            case "isBlockPruned":
                return pruned.contains(arguments[0]);
            case "getRewardConfirmed":
                return rewardConfirmedAtHeight.containsValue(arguments[0]);
            case "getRewardConfirmedAtHeight": {
                long cl = ((Number) arguments[0]).longValue();
                Sha256Hash h = rewardConfirmedAtHeight.get(cl);
                return h == null ? null
                        : new net.bigtai.core.TXReward(h, true, false, Sha256Hash.ZERO_HASH,
                                Sha256Hash.ZERO_HASH, cl);
            }
            case "getRewardChainLength": {
                Long cl = rewardChainlength.get(arguments[0]);
                return cl == null ? -1L : cl;
            }
            case "getConfirmingBeacon":
                return null;
            case "getMaxConfirmedReward":
                return null;
            case "toString":
                return "LeakBondFixture";
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == arguments[0];
            default:
                throw new UnsupportedOperationException(method.getName());
        }
    }

    static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static CasperService casper(NetworkParameters params) throws Exception {
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);
        return casper;
    }
}
