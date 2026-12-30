package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.SnapshotCommitmentService;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;

/** R12 configured/unconfigured boundary snapshot commitment validation matrix. */
class BeaconSnapshotCommitmentValidationTest {

    private static final long SLOTS = 8L;

    private static byte[] fill(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i + 1);
        }
        return out;
    }

    private static NetworkParameters configuredParams() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        byte[] key = new byte[net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES];
        key[0] = 1;
        params.setModuleSetAuthorityPubkey(key);
        return params;
    }

    private static NetworkParameters unconfiguredParams() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static Block beacon(NetworkParameters params, long slot, long chainlength,
            Sha256Hash commitment) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash prev = Sha256Hash.of(fill(50));
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(reward);
        SlotData sd = new SlotData(slot, slot / SLOTS, 0L, prev);
        sd.setSnapshotCommitment(commitment);
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return block;
    }

    private static SlotData slotData(long slot, Sha256Hash commitment) {
        SlotData sd = new SlotData(slot, slot / SLOTS, 0L, Sha256Hash.of(fill(50)));
        sd.setSnapshotCommitment(commitment);
        return sd;
    }

    private static SnapshotCommitmentService serviceReturning(byte[] cp, byte[] commitment) {
        return new SnapshotCommitmentService(
                (store, params, cpHash, cl, slot, epoch, witness) -> commitment,
                (store, params, bh, cl, slot, parent) ->
                        new SnapshotSelector.Selection(cp, 2 * SLOTS, SLOTS, 1L));
    }

    @Test
    void configuredBoundaryAcceptsExpectedAndRejectsWrongZeroAndWrongCheckpoint() throws Exception {
        NetworkParameters params = configuredParams();
        byte[] expected = fill(9);
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, null);
        check.setSnapshotCommitmentService(serviceReturning(fill(8), expected));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block block = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.wrap(expected));

        assertTrue(check.verifySnapshotCommitment(block, slotData(SLOTS, Sha256Hash.wrap(expected)),
                store), "the exact expected commitment is accepted");

        Block wrong = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.wrap(fill(10)));
        assertFalse(check.verifySnapshotCommitment(wrong,
                slotData(SLOTS, Sha256Hash.wrap(fill(10))), store));

        Block zero = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.ZERO_HASH);
        assertFalse(check.verifySnapshotCommitment(zero,
                slotData(SLOTS, Sha256Hash.ZERO_HASH), store),
                "zero is invalid when the selector expects a nonzero commitment");

        // The same beacon commitment validated against a different checkpoint's
        // expected commitment is rejected (wrong checkpoint).
        ServiceBaseCheck mismatched = new ServiceBaseCheck(
                mock(ServerConfiguration.class), params, null, null);
        mismatched.setSnapshotCommitmentService(new SnapshotCommitmentService(
                (s, p, cp, cl, slot, epoch, witness) -> fill(11),
                (s, p, bh, cl, slot, parent) ->
                        new SnapshotSelector.Selection(fill(77), 2 * SLOTS, SLOTS, 1L)));
        assertFalse(mismatched.verifySnapshotCommitment(block,
                slotData(SLOTS, Sha256Hash.wrap(expected)), store),
                "a commitment for another checkpoint is rejected");
    }

    @Test
    void configuredNonBoundaryNonZeroIsInvalid() throws Exception {
        NetworkParameters params = configuredParams();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, null);
        check.setSnapshotCommitmentService(new SnapshotCommitmentService(
                (s, p, cp, cl, slot, epoch, witness) -> fill(9),
                SnapshotCommitmentService.defaultSelector((s, p, tip, cl, maxEpoch) -> {
                    throw new AssertionError("ancestry must not be read for a non-boundary beacon");
                })));
        Block block = beacon(params, SLOTS + 1, 2 * SLOTS, Sha256Hash.wrap(fill(9)));

        assertFalse(check.verifySnapshotCommitment(block,
                slotData(SLOTS + 1, Sha256Hash.wrap(fill(9))), mock(BlockStoreInterface.class)));
        assertFalse(check.verifyBeaconSlotData(block, mock(BlockStoreInterface.class)),
                "a non-epoch-start beacon with a nonzero commitment is Invalid");
    }

    @Test
    void preFirstFinalityZeroIsAcceptedAndNonZeroRejected() throws Exception {
        NetworkParameters params = configuredParams();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, null);
        check.setSnapshotCommitmentService(new SnapshotCommitmentService(
                (s, p, cp, cl, slot, epoch, witness) -> fill(9),
                (s, p, bh, cl, slot, parent) -> null));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block zero = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.ZERO_HASH);
        assertTrue(check.verifySnapshotCommitment(zero,
                slotData(SLOTS, Sha256Hash.ZERO_HASH), store));
        Block nonZero = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.wrap(fill(9)));
        assertFalse(check.verifySnapshotCommitment(nonZero,
                slotData(SLOTS, Sha256Hash.wrap(fill(9))), store));
    }

    @Test
    void unconfiguredChainKeepsPriorBehaviourAndReturnsTrueForCommitmentCheck() throws Exception {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class),
                unconfiguredParams(), null, null);
        check.setSnapshotCommitmentService(new SnapshotCommitmentService(
                (s, p, cp, cl, slot, epoch, witness) -> {
                    throw new AssertionError("provider must not run on unconfigured chains");
                },
                (s, p, bh, cl, slot, parent) -> {
                    throw new AssertionError("selector must not run on unconfigured chains");
                }));
        Block block = beacon(unconfiguredParams(), SLOTS, 2 * SLOTS, Sha256Hash.ZERO_HASH);
        assertTrue(check.verifySnapshotCommitment(block,
                slotData(SLOTS, Sha256Hash.ZERO_HASH), mock(BlockStoreInterface.class)));

        // A non-zero commitment on an unconfigured chain is Invalid on every
        // beacon, including an epoch-start boundary beacon.
        Block nonZeroBlock = beacon(unconfiguredParams(), SLOTS, 2 * SLOTS,
                Sha256Hash.wrap(fill(9)));
        assertFalse(check.verifySnapshotCommitment(nonZeroBlock,
                slotData(SLOTS, Sha256Hash.wrap(fill(9))), mock(BlockStoreInterface.class)),
                "unconfigured chain must reject a non-zero commitment");
        assertFalse(check.verifyBeaconSlotData(nonZeroBlock, mock(BlockStoreInterface.class)),
                "verifyBeaconSlotData must reject non-zero commitment without an authority");
    }

    @Test
    void deferCasesMissingSlotOrUnreadableAncestryThrowTransient() throws Exception {
        NetworkParameters params = configuredParams();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockSlot(any())).thenReturn(-1L);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);

        ServiceBaseCheck missingSlot = new ServiceBaseCheck(
                mock(ServerConfiguration.class), params, null, null);
        missingSlot.setSnapshotCommitmentService(new SnapshotCommitmentService(
                (s, p, cp, cl, slot, epoch, witness) -> fill(9),
                SnapshotCommitmentService.defaultSelector((s, p, tip, cl, maxEpoch) -> {
                    throw new AssertionError("no ancestry without a slot");
                })));
        Block block = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.ZERO_HASH);
        assertThrows(TransientCheckException.class,
                () -> missingSlot.verifySnapshotCommitment(block,
                        slotData(-1L, Sha256Hash.ZERO_HASH), store),
                "missing retained/validated slot defers");

        ServiceBaseCheck unreadable = new ServiceBaseCheck(
                mock(ServerConfiguration.class), params, null, null);
        unreadable.setSnapshotCommitmentService(new SnapshotCommitmentService(
                (s, p, cp, cl, slot, epoch, witness) -> fill(9),
                (s, p, bh, cl, slot, parent) -> {
                    throw new SnapshotSelector.DeferredSelectionException("incomplete ancestry");
                }));
        assertThrows(TransientCheckException.class,
                () -> unreadable.verifySnapshotCommitment(block,
                        slotData(SLOTS, Sha256Hash.wrap(fill(9))), store),
                "unreadable/incomplete ancestry defers");
    }

    @Test
    void fullVerifyRejectsConfiguredChainWrongCommitment() throws Exception {
        NetworkParameters params = configuredParams();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, null);
        check.setSnapshotCommitmentService(serviceReturning(fill(8), fill(9)));
        Block block = beacon(params, SLOTS, 2 * SLOTS, Sha256Hash.wrap(fill(10)));
        assertFalse(check.verifyBeaconSlotData(block, mock(BlockStoreInterface.class)),
                "verifyBeaconSlotData enforces the configured-chain commitment");
    }
}
