package net.bigtai.server.service.base;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.Mockito.mock;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;

/**
 * Shared ancestry fixture for the H10 bootstrap-window tests.
 *
 * <p>Every fact the window predicate reads is derived from the beacon's own
 * reward ancestry: the embedded, signed attestations and the active set stored
 * for that ancestry. There is deliberately no local {@code randao/fsep},
 * {@code casper/ckpt_*} or shared {@code validators_<epoch>} input, so the same
 * fixture can model a node whose own finality view is parked while the
 * replayed ancestry already finalized.
 */
final class BootstrapWindowTestSupport {

    final NetworkParameters params = TestParams.get();
    final long spe = params.getSlotsPerEpoch();
    final Map<Sha256Hash, Block> blocks = new HashMap<>();
    final Map<Long, Block> blocksBySlot = new HashMap<>();
    final Map<String, byte[]> pos = new HashMap<>();
    /** Anchors whose ancestry active set is deliberately empty (missing snapshot). */
    final Set<Sha256Hash> emptyActiveAnchors = new HashSet<>();
    final List<StakeRecord> activeSet = new ArrayList<>();
    final Block genesis;
    Block lastVoteBlock;
    /** When true, fixture blocks get slot-derived times so two supports hash identically. */
    boolean deterministicTimes;
    /**
     * H1 fixture knob: shift every block's SLOT (and the attestation slot/epoch)
     * by this many epochs while the reward chainlength stays local. Production
     * slots are wall-clock-derived (millions) while chainlength starts at 0, so
     * a fixture that sets slot == chainlength hides the slot-vs-chain epoch
     * domain bug.
     */
    long slotEpochOffset = 0;

    BootstrapWindowTestSupport() {
        genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
    }

    /** Adds a genesis-seed validator (no STAKE block) to the ancestry set. */
    StakeRecord addSeed(PQKey key, long amount) {
        ValidatorPubkeyIndex.register(key.getPubKey());
        BigInteger actualAmount = net.bigtai.core.StakeWeights.MIN_STAKE
                .multiply(BigInteger.valueOf(amount))
                .divide(BigInteger.valueOf(1_000));
        StakeRecord r = new StakeRecord(key.getPubKey(), actualAmount, key.getPubKeyHash());
        r.setActivatedEpoch(0);
        activeSet.add(r);
        // C2: the bootstrap seed set is derived from the immutable genesis
        // configuration, never local row presence. Register the test seed in
        // that configuration (the test extension restores the property after
        // each test).
        StringBuilder expected = new StringBuilder();
        for (net.bigtai.store.GenesisValidatorSeeds.Seed seed
                : net.bigtai.store.GenesisValidatorSeeds.configured()) {
            if (expected.length() > 0) {
                expected.append(',');
            }
            expected.append(Utils.HEX.encode(seed.pubkey)).append(':').append(seed.amount);
        }
        String entry = Utils.HEX.encode(key.getPubKey()) + ":" + actualAmount;
        if (!expected.toString().contains(entry)) {
            String configured = net.bigtai.store.GenesisValidatorSeeds.configuredRaw();
            String combined = configured == null || configured.trim().isEmpty()
                    ? entry : configured.trim() + "," + entry;
            System.setProperty(net.bigtai.store.GenesisValidatorSeeds.PROPERTY, combined);
        }
        return r;
    }

    ServiceBaseCheck check() {
        return new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
    }

    BlockStoreInterface store() {
        return new FakeStore().proxy();
    }

    /** An unsigned beacon carrying no attestations (window/ancestry tests). */
    Block beacon(Block parent, long slot, long chainlength, int discriminator) throws Exception {
        return beacon(parent, slot, chainlength, discriminator, Collections.emptyList());
    }

    /** An unsigned beacon carrying {@code votes} in its SlotData. */
    Block beacon(Block parent, long slot, long chainlength, int discriminator,
            List<AttestationData> votes) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        if (deterministicTimes) {
            b.setTime(1_700_000_000L + chainlength);
        }
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, discriminator, parent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        b.addTransaction(slotTx);
        blocks.put(b.getHash(), b);
        blocksBySlot.put(slot, b);
        return b;
    }

    /** A beacon whose SlotData is signed by {@code signer} (election tests). */
    Block signedBeacon(Block parent, long slot, long chainlength, int discriminator, PQKey signer,
            List<AttestationData> votes) throws Exception {
        Block b = beacon(parent, slot, chainlength, discriminator, votes);
        SlotData sd = SlotDataCodec.of(b);
        signSlotData(b, sd, signer);
        blocks.put(b.getHash(), b);
        return b;
    }

    void signSlotData(Block b, SlotData sd, PQKey signer) throws Exception {
        Transaction slotTx = null;
        for (Transaction t : b.getTransactions()) {
            if (SlotDataCodec.isSlotData(t.getDataClassName())) {
                slotTx = t;
                break;
            }
        }
        sd.setProposerSignature(new byte[0]);
        sd.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(signer.getPubKey(), sd.getSlot()));
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        b.invalidateTransactionHashes();
        sd.setProposerSignature(signer.sign(net.bigtai.core.BeaconCommitment.compute(b, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        b.invalidateTransactionHashes();
    }

    /** A signed vote whose target epoch is {@code targetEpoch}. */
    AttestationData vote(PQKey validator, long targetEpoch, Sha256Hash source, Sha256Hash target) {
        return vote(validator, targetEpoch, source, target, 0L);
    }

    /**
     * A signed vote with an extra signed field ({@code beaconBlockHash}) salted by
     * {@code salt}. Finality still reads only source/target checkpoints, so two
     * chains built with different salts finalize the same epoch but carry
     * different (still valid) validator signatures — the H11 seed fixture.
     */
    AttestationData vote(PQKey validator, long targetEpoch, Sha256Hash source, Sha256Hash target,
            long salt) {
        ValidatorPubkeyIndex.register(validator.getPubKey());
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(validator.getPubKey(), targetEpoch, spe));
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(validator.getPubKey());
        if (salt != 0L) {
            a.setBeaconBlockHash(Sha256Hash.of(java.nio.ByteBuffer.allocate(32)
                    .putLong(salt).array()));
        }
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        AttestationSigner.sign(a, validator, params);
        return a;
    }

    /**
     * Deterministic ML-DSA key for fixture reproducibility: the same
     * {@code index} produces the same key in every test JVM.
     */
    PQKey deterministicKey(int index) {
        byte[] seed = new byte[32];
        java.nio.ByteBuffer.wrap(seed).putInt(index);
        return PQKey.fromMLDSA(seed);
    }

    /**
     * A deterministic key whose assigned slot in {@code epoch} is at least two
     * slots before the epoch boundary, so a vote embedded one slot after it is
     * still on the boundary block's PRE-boundary ancestry (the H11 anti-grind
     * anchor).
     */
    PQKey earlyRandaoValidator(long epoch, int start) {
        for (int i = start; i < start + 4_096; i++) {
            PQKey k = deterministicKey(i);
            long offset = AttestationData.assignedSlot(k.getPubKey(), epoch, spe) - epoch * spe;
            if (offset <= spe - 3) {
                return k;
            }
        }
        throw new IllegalStateException("no deterministic key with an early assigned slot");
    }

    Block blockAtSlot(long slot) {
        return blocksBySlot.get(slot);
    }

    /**
     * Builds {@code genesis -> one beacon per slot} through {@code lastEpoch}
     * and embeds each validator's per-epoch attestation in the block one slot
     * after its assigned slot. Each attestation carries the production H11
     * pair: the reveal for its own target epoch and the commitment for the next
     * epoch.
     *
     * @param commitmentOverrides keyed by {@code hexPubkey:commitmentEpoch}; a
     *        present key with a {@code null} value omits the commitment
     * @param revealOverrides keyed by {@code hexPubkey:revealEpoch}; a present
     *        key with a {@code null} value omits the reveal
     */
    private static final class RandaoVoteSpec {
        final PQKey validator;
        final long epoch;
        final long embedAt;
        final long slot;
        final byte[] commitment;
        final byte[] reveal;

        RandaoVoteSpec(PQKey validator, long epoch, long embedAt, long slot,
                byte[] commitment, byte[] reveal) {
            this.validator = validator;
            this.epoch = epoch;
            this.embedAt = embedAt;
            this.slot = slot;
            this.commitment = commitment;
            this.reveal = reveal;
        }
    }

    Block chainWithRandao(int lastEpoch, Map<String, byte[]> commitmentOverrides,
            Map<String, byte[]> revealOverrides, PQKey... validators) throws Exception {
        return chainWithRandao(lastEpoch, commitmentOverrides, revealOverrides,
                java.util.Set.of(), validators);
    }

    Block chainWithRandao(int lastEpoch, Map<String, byte[]> commitmentOverrides,
            Map<String, byte[]> revealOverrides, java.util.Set<String> omittedVotes,
            PQKey... validators) throws Exception {
        long lastSlot = lastEpoch * spe + spe - 1;
        deterministicTimes = true;
        Map<Long, List<RandaoVoteSpec>> votesByEmbed = new HashMap<>();
        for (PQKey validator : validators) {
            ValidatorPubkeyIndex.register(validator.getPubKey());
            byte[] seedMaterial = net.bigtai.server.service.RandaoService
                    .validatorSeedMaterial(validator);
            String pk = Utils.HEX.encode(validator.getPubKey());
            for (long epoch = 1; epoch <= lastEpoch; epoch++) {
                long assignedBase = AttestationData.assignedSlot(validator.getPubKey(), epoch, spe);
                long embedAt = assignedBase + 1;
                if (embedAt > lastSlot) {
                    continue; // no later block in this fixture
                }
                if (omittedVotes.contains(pk + ":" + epoch)) {
                    continue; // censored / dropped: no included attestation for this epoch
                }
                byte[] commitment = null;
                String commitKey = pk + ":" + (epoch + 1);
                if (commitmentOverrides != null && commitmentOverrides.containsKey(commitKey)) {
                    commitment = commitmentOverrides.get(commitKey);
                } else if (epoch + 1 <= lastEpoch) {
                    byte[] nextSecret = net.bigtai.server.service.RandaoService
                            .randaoSecret(seedMaterial, epoch + 1);
                    commitment = net.bigtai.server.service.RandaoService
                            .randaoCommitment(nextSecret, validator.getPubKey(), epoch + 1);
                }
                byte[] reveal = null;
                String revealKey = pk + ":" + epoch;
                if (revealOverrides != null && revealOverrides.containsKey(revealKey)) {
                    reveal = revealOverrides.get(revealKey);
                } else {
                    reveal = net.bigtai.server.service.RandaoService
                            .randaoSecret(seedMaterial, epoch);
                }
                // H1: the attestation's slot/epoch are SLOT-domain (production:
                // wall clock). Its targetEpoch is the CHAIN epoch. The assigned
                // slot must be recomputed for the shifted epoch: its in-epoch
                // offset is a function of the epoch value, so adding
                // offset*spe to the unshifted slot would not verify.
                long attSlot = AttestationData.assignedSlot(validator.getPubKey(),
                        epoch + slotEpochOffset, spe);
                votesByEmbed.computeIfAbsent(embedAt, s -> new ArrayList<>())
                        .add(new RandaoVoteSpec(validator, epoch, embedAt, attSlot,
                                commitment, reveal));
            }
        }
        Map<Long, Block> byChainlength = new HashMap<>();
        byChainlength.put(0L, genesis);
        Block prev = genesis;
        Block last = genesis;
        for (long epoch = 1; epoch <= lastEpoch; epoch++) {
            for (long i = 0; i < spe; i++) {
                long baseSlot = epoch * spe + i;
                // H1: slots are wall-clock-domain (offset), chainlength local.
                long slot = baseSlot + slotEpochOffset * spe;
                List<AttestationData> votes = new ArrayList<>();
                for (RandaoVoteSpec spec : votesByEmbed.getOrDefault(baseSlot,
                        Collections.emptyList())) {
                    AttestationData att = new AttestationData();
                    att.setSlot(spec.slot);
                    att.setEpoch(spec.epoch + slotEpochOffset);
                    att.setSourceEpoch(spec.epoch - 1);
                    att.setTargetEpoch(spec.epoch);
                    Sha256Hash sourceBoundary = spec.epoch == 1
                            ? genesis.getHash() : byChainlength.get((spec.epoch - 1) * spe).getHash();
                    Sha256Hash targetBoundary = byChainlength.get(spec.epoch * spe).getHash();
                    att.setSourceCheckpoint(sourceBoundary);
                    att.setTargetCheckpoint(targetBoundary);
                    att.setValidatorPubkey(spec.validator.getPubKey());
                    att.setRandaoCommitment(spec.commitment);
                    att.setRandaoReveal(spec.reveal);
                    net.bigtai.server.service.CasperService.useAttestationPolicy(params);
                    net.bigtai.server.service.AttestationSigner.sign(att, spec.validator, params);
                    votes.add(att);
                }
                last = beacon(prev, slot, baseSlot, (int) (slot * 31 + 7), votes);
                byChainlength.put(baseSlot, last);
                prev = last;
            }
        }
        return last;
    }

    /** {@link #chainWithRandao(int, Map, Map, PQKey...)} with production fields. */
    Block chainWithRandao(int lastEpoch, PQKey... validators) throws Exception {
        return chainWithRandao(lastEpoch, null, null, validators);
    }

    /**
     * Builds {@code genesis -> b1 .. bN} with one beacon per epoch and embeds
     * the votes that finalize epoch 1 (target b1 from genesis, target b2 from
     * b1) in {@code b3} — the same certificate shape used by
     * {@code finalizedEpochOnAncestry}.
     */
    Block chainWithFinalityAtEpochOne(int lastEpoch, PQKey... voters) throws Exception {
        return chainWithFinalityAtEpochOne(lastEpoch, 0L, voters);
    }

    /**
     * {@link #chainWithFinalityAtEpochOne(int, PQKey...)} with a salt on the
     * signed vote content so a second fixture finalizes the same epoch with
     * DIFFERENT validator signatures (H11 seed sensitivity test).
     */
    Block chainWithFinalityAtEpochOne(int lastEpoch, long voteSalt, PQKey... voters) throws Exception {
        Block prev = genesis;
        Block b1 = null;
        Block b2 = null;
        Block b3 = null;
        Block last = null;
        for (int epoch = 1; epoch <= lastEpoch; epoch++) {
            long slot = epoch * spe;
            List<AttestationData> votes = Collections.emptyList();
            if (epoch == 3) {
                votes = new ArrayList<>();
                for (PQKey voter : voters) {
                    votes.add(vote(voter, 1, genesis.getHash(), b1.getHash(), voteSalt));
                    votes.add(vote(voter, 2, b1.getHash(), b2.getHash(), voteSalt));
                }
            }
            Block b = beacon(prev, slot, slot, epoch, votes);
            if (epoch == 1) {
                b1 = b;
            } else if (epoch == 2) {
                b2 = b;
            } else if (epoch == 3) {
                b3 = b;
                lastVoteBlock = b;
            }
            prev = b;
            last = b;
        }
        if (b3 == null) {
            throw new IllegalArgumentException("lastEpoch must be at least 3");
        }
        return last;
    }

    private final class FakeStore implements java.lang.reflect.InvocationHandler {
        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
            switch (method.getName()) {
                case "get":
                    return blocks.get(arguments[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(arguments[0]);
                    if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                        return -1L;
                    }
                    try {
                        return new RewardInfo().parseChecked(b.getTransactions().get(0).getData())
                                .getChainlength();
                    } catch (Exception e) {
                        return -1L;
                    }
                }
                case "getActiveStakeDepositsOnAncestry": {
                    Sha256Hash anchor = (Sha256Hash) arguments[1];
                    long epoch = (Long) arguments[0];
                    if (anchor != null && emptyActiveAnchors.contains(anchor)) {
                        // Model a MISSING SNAPSHOT, not an empty validator set:
                        // only the boundary-era read (the one the snapshot
                        // deriver issues) is empty. Older-epoch finality reads
                        // on the same ancestry still see the real set.
                        Block anchorBlock = blocks.get(anchor);
                        long anchorEpoch = -1;
                        if (anchorBlock != null && anchorBlock.getTransactions() != null
                                && !anchorBlock.getTransactions().isEmpty()) {
                            try {
                                anchorEpoch = new RewardInfo()
                                        .parseChecked(anchorBlock.getTransactions().get(0).getData())
                                        .getChainlength() / spe;
                            } catch (Exception ignore) {
                                anchorEpoch = -1;
                            }
                        }
                        if (epoch >= anchorEpoch) {
                            return new ArrayList<StakeRecord>();
                        }
                    }
                    List<StakeRecord> out = new ArrayList<>();
                    for (StakeRecord r : activeSet) {
                        if (r.getActivatedEpoch() >= 0 && r.getActivatedEpoch() <= epoch) {
                            out.add(r);
                        }
                    }
                    return out;
                }
                case "getAllStakeDeposits":
                    return new ArrayList<>(activeSet);
                case "getStakeDeposit": {
                    byte[] pubkey = (byte[]) arguments[0];
                    for (StakeRecord r : activeSet) {
                        if (java.util.Arrays.equals(r.getPubkey(), pubkey)) {
                            return r;
                        }
                    }
                    return null;
                }
                case "getActiveStakeDeposits":
                    return new ArrayList<>(activeSet);
                case "getPosState": {
                    String service = (String) arguments[0];
                    String key = (String) arguments[1];
                    return pos.get(service + "/" + key);
                }
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "getPosStateByServicePrefix": {
                    String service = (String) arguments[0];
                    String prefix = arguments[1] == null ? "" : (String) arguments[1];
                    String full = service + "/" + prefix;
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(full)) {
                            out.put(e.getKey().substring(service.length() + 1), e.getValue());
                        }
                    }
                    return out;
                }
                case "getRewardConfirmed":
                    return false;
                case "getRewardConfirmedAtHeight":
                    return null;
                case "getConfirmingBeacon":
                    return null;
                case "getMaxConfirmedReward":
                    return null;
                case "toString":
                    return "BootstrapWindowFakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
