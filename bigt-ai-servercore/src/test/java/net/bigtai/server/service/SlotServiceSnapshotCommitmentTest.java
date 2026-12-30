package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;

/** R12 proposal-side snapshot commitment wiring tests. */
class SlotServiceSnapshotCommitmentTest {

    private static final long SLOTS = 8L;

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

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

    private static SnapshotSelector.Selection selection(byte[] hash) {
        return new SnapshotSelector.Selection(hash, 2 * SLOTS, SLOTS, 1L);
    }

    private static SlotService service(NetworkParameters params,
            SnapshotCommitmentService commitmentService) throws Exception {
        SlotService service = new SlotService();
        set(service, "networkParameters", params);
        service.setSnapshotCommitmentService(commitmentService);
        return service;
    }

    @Test
    void configuredBoundaryProposalEmitsExpectedCommitmentAndCodecCarriesIt() throws Exception {
        byte[] expected = fill(9);
        SnapshotCommitmentService commitments = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> expected,
                (store, params, bh, cl, slot, parent) -> selection(fill(8)));
        NetworkParameters params = configuredParams();
        SlotService service = service(params, commitments);
        SlotData sd = new SlotData(SLOTS, 1L, 0L, Sha256Hash.wrap(fill(4)));

        assertTrue(service.setSnapshotCommitmentForProposal(sd, SLOTS, 2 * SLOTS,
                Sha256Hash.of(fill(5)), mock(BlockStoreInterface.class)));
        assertEquals(Sha256Hash.wrap(expected), sd.getSnapshotCommitment());

        // The commitment enters the beacon commitment through copy + codec.
        assertEquals(Sha256Hash.wrap(expected),
                sd.copyWithoutProposerSignature().getSnapshotCommitment());
        Transaction tx = SlotDataCodec.toTransaction(params, sd);
        SlotData decoded = SlotDataCodec.decode(tx);
        assertEquals(Sha256Hash.wrap(expected), decoded.getSnapshotCommitment());
    }

    @Test
    void unconfiguredChainRemainsZeroEvenWithoutState() throws Exception {
        SnapshotCommitmentService commitments = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    throw new AssertionError("provider must not run on an unconfigured chain");
                },
                (store, params, bh, cl, slot, parent) -> {
                    throw new AssertionError("selector must not run on an unconfigured chain");
                });
        SlotService service = service(unconfiguredParams(), commitments);
        SlotData sd = new SlotData(SLOTS, 1L, 0L, Sha256Hash.wrap(fill(4)));

        assertTrue(service.setSnapshotCommitmentForProposal(sd, SLOTS, 2 * SLOTS,
                Sha256Hash.of(fill(5)), mock(BlockStoreInterface.class)));
        assertEquals(Sha256Hash.ZERO_HASH, sd.getSnapshotCommitment());
    }

    @Test
    void configuredNonBoundaryAndPreFirstFinalityStayZero() throws Exception {
        SnapshotCommitmentService nonBoundary = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    throw new AssertionError("provider must not run for a non-boundary beacon");
                },
                SnapshotCommitmentService.defaultSelector((store, params, tip, cl, maxEpoch) -> {
                    throw new AssertionError("ancestry must not be read for a non-boundary beacon");
                }));
        SlotService service = service(configuredParams(), nonBoundary);
        SlotData sd = new SlotData(SLOTS + 1, 1L, 0L, Sha256Hash.wrap(fill(4)));
        assertTrue(service.setSnapshotCommitmentForProposal(sd, SLOTS + 1, 2 * SLOTS,
                Sha256Hash.of(fill(5)), mock(BlockStoreInterface.class)));
        assertEquals(Sha256Hash.ZERO_HASH, sd.getSnapshotCommitment());

        SnapshotCommitmentService preFinality = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    throw new AssertionError("provider must not run before first finality");
                },
                (store, params, bh, cl, slot, parent) -> null);
        SlotService preService = service(configuredParams(), preFinality);
        SlotData sd2 = new SlotData(SLOTS, 1L, 0L, Sha256Hash.wrap(fill(4)));
        assertTrue(preService.setSnapshotCommitmentForProposal(sd2, SLOTS, 2 * SLOTS,
                Sha256Hash.of(fill(5)), mock(BlockStoreInterface.class)));
        assertEquals(Sha256Hash.ZERO_HASH, sd2.getSnapshotCommitment());
    }

    @Test
    void explicitProductionDeferSkipsProposalInsteadOfWritingZeroOrWrongValue() throws Exception {
        SnapshotCommitmentService deferred = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    throw new TransientCheckException("snapshot state unavailable");
                },
                (store, params, bh, cl, slot, parent) -> selection(fill(8)));
        SlotService service = service(configuredParams(), deferred);
        SlotData sd = new SlotData(SLOTS, 1L, 0L, Sha256Hash.wrap(fill(4)));

        assertFalse(service.setSnapshotCommitmentForProposal(sd, SLOTS, 2 * SLOTS,
                Sha256Hash.of(fill(5)), mock(BlockStoreInterface.class)),
                "defer must signal the caller to skip the epoch-start proposal");
        assertEquals(Sha256Hash.ZERO_HASH, sd.getSnapshotCommitment());
    }
}
