package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * N4 (2026-11-30 review): an EMPTY election snapshot must not send the verifier
 * to its own live view at its own confirmed tip. The fallback set is derived
 * from the beacon's parent chain position, so two nodes at different tips pick
 * the same validator for the same beacon.
 */
class ElectionAnchorChainEpochTest {

    private NetworkParameters params;
    private long spe;
    private ServiceBaseCheck check;

    @BeforeEach
    void setUp() {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    void nodesAtDifferentTipsChooseTheSameFallbackValidatorForTheSameBeacon() throws Exception {

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = beacon(genesis, 3 * spe, 3 * spe, 11);
        Block child = beacon(parent, 5 * spe, 5 * spe, 12);

        FakeStore nodeA = new FakeStore(params, 100L * spe, parent);
        FakeStore nodeB = new FakeStore(params, 1L * spe, parent);

        Method validatorsForEpoch = ServiceBaseCheck.class.getDeclaredMethod(
                "validatorsForEpoch", long.class, long.class, Block.class, BlockStoreInterface.class);
        validatorsForEpoch.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<StakeRecord> a = (List<StakeRecord>) validatorsForEpoch.invoke(
                check, 3L, 5 * spe, child, nodeA.proxy());
        @SuppressWarnings("unchecked")
        List<StakeRecord> b = (List<StakeRecord>) validatorsForEpoch.invoke(
                check, 3L, 5 * spe, child, nodeB.proxy());

        assertEquals(1, a.size());
        assertEquals(1, b.size());
        assertEquals("03", Utils.HEX.encode(a.get(0).getPubkey()),
                "the fallback set must be queried at the parent chain epoch");
        assertEquals(Utils.HEX.encode(a.get(0).getPubkey()), Utils.HEX.encode(b.get(0).getPubkey()),
                "the higher tip must not decide the empty-snapshot fallback");
    }

    /**
     * N4 (2026-11-30 review, item 2): the empty-set/genesis authentication must
     * not fall back to each node's own live deposit table. Two nodes hold
     * DIFFERENT local `getActiveStakeDeposits` rows (one contains the signer,
     * one does not) but the same ancestry set. The beacon must verify on both —
     * the earlier implementation returned true on one and false on the other.
     */
    @Test
    void emptySetBootstrapAuthenticatesFromAncestryNotTheLocalDepositTable() throws Exception {

        PQKey signer = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(signer.getPubKey());
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = beacon(genesis, 3 * spe, 3 * spe, 31);
        Block child = signedBeacon(parent, 5 * spe, 5 * spe, 32, signer);

        // Node A's local table holds an UNRELATED key; node B's holds the signer.
        PQKey unrelated = PQKey.createNew();
        FakeStore nodeA = new FakeStore(params, 100L * spe, parent, unrelated.getPubKey(),
                signer.getPubKey());
        FakeStore nodeB = new FakeStore(params, 1L * spe, parent, signer.getPubKey(),
                signer.getPubKey());

        assertTrue(check.verifyProposerSignature(child, nodeA.proxy()),
                "the beacon's ancestry authenticates its signer even when the local set does not");
        assertTrue(check.verifyProposerSignature(child, nodeB.proxy()));
    }

    private Block signedBeacon(Block parent, long slot, long chainlength, int discriminator, PQKey signer)
            throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, discriminator, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        signSlotData(b, sd, signer);
        return b;
    }

    /** C-9: sign the SlotData tx in {@code b} over the whole-beacon commitment. */
    private void signSlotData(Block b, SlotData sd, PQKey signer) throws Exception {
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

    private Block beacon(Block parent, long slot, long chainlength, int discriminator) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, discriminator, parent.getHash());
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final long tipChainlength;
        final long parentChainlength;
        final byte[] localPubkey;
        final byte[] ancestryPubkey;

        FakeStore(NetworkParameters params, long tipChainlength, Block parent) {
            this(params, tipChainlength, parent, null, null);
        }

        FakeStore(NetworkParameters params, long tipChainlength, Block parent, byte[] localPubkey,
                byte[] ancestryPubkey) {
            this.tipChainlength = tipChainlength;
            this.parentChainlength = chainlength(parent);
            this.localPubkey = localPubkey;
            this.ancestryPubkey = ancestryPubkey;
            blocks.put(parent.getHash(), parent);
            // Positively empty rows: the snapshot exists but is empty, which is
            // the N4 bootstrap case (not a missing row that can be re-derived).
            pos.put("posvalidators/validators_3", new byte[0]);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getActiveStakeDeposits": {
                    if (localPubkey != null) {
                        List<StakeRecord> active = new ArrayList<>();
                        active.add(new StakeRecord(localPubkey, BigInteger.TEN, null));
                        return active;
                    }
                    long epoch = (Long) arguments[0];
                    byte[] pub = new byte[] { epoch == parentChainlength / TestParams.get().getSlotsPerEpoch()
                            ? (byte) 3 : (byte) (tipChainlength > 10 * TestParams.get().getSlotsPerEpoch() ? 10 : 11) };
                    List<StakeRecord> active = new ArrayList<>();
                    active.add(new StakeRecord(pub, BigInteger.TEN, null));
                    return active;
                }
                case "getActiveStakeDepositsOnAncestry": {
                    List<StakeRecord> active = new ArrayList<>();
                    byte[] pub = ancestryPubkey;
                    if (pub == null) {
                        long epoch = (Long) arguments[0];
                        pub = new byte[] { epoch == parentChainlength / TestParams.get().getSlotsPerEpoch()
                                ? (byte) 3
                                : (byte) (tipChainlength > 10 * TestParams.get().getSlotsPerEpoch() ? 10 : 11) };
                    }
                    active.add(new StakeRecord(pub, BigInteger.TEN, null));
                    return active;
                }
                case "getPosState":
                    String key = arguments[0] + "/" + arguments[1];
                    if (key.startsWith("posvalidators/")) {
                        return new byte[0];
                    }
                    return pos.get(key);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "get": {
                    Block b = blocks.get(arguments[0]);
                    if (b != null) {
                        return b;
                    }
                    // Every real store holds genesis; the walk must be able to
                    // reach it, or the ever-finalized scan reports "incomplete"
                    // and (correctly) closes the bootstrap window.
                    Block g = net.bigtai.core.UtilGeneseBlock.createGenesis(TestParams.get());
                    return g.getHash().equals(arguments[0]) ? g : null;
                }
                case "getRewardChainLength":
                    return parentChainlength;
                case "getMaxConfirmedReward":
                    TXReward tip = mock(TXReward.class);
                    org.mockito.Mockito.when(tip.getChainLength()).thenReturn(tipChainlength);
                    return tip;
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }

        private static long chainlength(Block block) {
            try {
                return new RewardInfo().parseChecked(block.getTransactions().get(0).getData()).getChainlength();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }
}
