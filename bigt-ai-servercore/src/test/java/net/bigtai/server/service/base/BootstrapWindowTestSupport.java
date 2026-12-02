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
    final Map<String, byte[]> pos = new HashMap<>();
    /** Anchors whose ancestry active set is deliberately empty (missing snapshot). */
    final Set<Sha256Hash> emptyActiveAnchors = new HashSet<>();
    final List<StakeRecord> activeSet = new ArrayList<>();
    final Block genesis;
    Block lastVoteBlock;

    BootstrapWindowTestSupport() {
        genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
    }

    /** Adds a genesis-seed validator (no STAKE block) to the ancestry set. */
    StakeRecord addSeed(PQKey key, long amount) {
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord r = new StakeRecord(key.getPubKey(), BigInteger.valueOf(amount), key.getPubKeyHash());
        r.setActivatedEpoch(0);
        activeSet.add(r);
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
        AttestationSigner.sign(a, validator, params);
        return a;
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
                case "getPosStateByServicePrefix":
                    return new HashMap<String, byte[]>();
                case "getRewardConfirmed":
                    return false;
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
