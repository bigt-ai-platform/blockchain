package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * R4/R12/R13 SnapshotCommitmentService selector, retained-slot and provider
 * failure-matrix tests (configured vs unconfigured, invalid vs defer).
 */
class SnapshotCommitmentServiceTest {

    private static final long SLOTS = 8L;

    private static byte[] fill(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i + 1);
        }
        return out;
    }

    private static byte[] commitment(int seed) {
        return Sha256Hash.of(fill(seed)).getBytes();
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

    private static BlockStoreInterface emptyStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockSlot(any())).thenReturn(-1L);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        return store;
    }

    private static SnapshotSelector.Selection selection(byte[] hash, long cl, long slot,
            long epoch) {
        return new SnapshotSelector.Selection(hash, cl, slot, epoch);
    }

    @Test
    void unconfiguredChainReturnsZeroWithoutTouchingSelectorOrProvider() {
        SnapshotCommitmentService service = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    throw new AssertionError("provider must not run on an unconfigured chain");
                },
                (store, params, bh, cl, slot, parent) -> {
                    throw new AssertionError("selector must not run on an unconfigured chain");
                });
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertEquals(Sha256Hash.ZERO_HASH, service.expectedCommitmentForCandidate(store,
                unconfiguredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))));
        assertEquals(Sha256Hash.ZERO_HASH, service.expectedCommitmentForStored(store,
                unconfiguredParams(), Sha256Hash.of(fill(2)), 2 * SLOTS, SLOTS));
    }

    @Test
    void configuredBoundaryReturnsProviderCommitmentAndCachesPerCheckpoint() throws Exception {
        byte[] cpHash = fill(3);
        byte[] expected = commitment(4);
        AtomicInteger calls = new AtomicInteger();
        SnapshotCommitmentService service = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    calls.incrementAndGet();
                    assertArrayEquals(cpHash, cp.getBytes());
                    assertEquals(2 * SLOTS, cl);
                    assertEquals(SLOTS, slot);
                    assertEquals(1L, epoch);
                    return expected;
                },
                (store, params, bh, cl, slot, parent) -> selection(cpHash, 2 * SLOTS, SLOTS, 1L));
        NetworkParameters params = configuredParams();
        BlockStoreInterface store = emptyStore();

        Sha256Hash first = service.expectedCommitmentForCandidate(store, params, SLOTS,
                2 * SLOTS, Sha256Hash.of(fill(5)));
        Sha256Hash second = service.expectedCommitmentForCandidate(store, params, SLOTS,
                2 * SLOTS, Sha256Hash.of(fill(5)));
        assertEquals(Sha256Hash.wrap(expected), first);
        assertEquals(first, second);
        assertEquals(1, calls.get(), "the same checkpoint must reuse the cached commitment");
    }

    @Test
    void nonBoundaryAndPreFirstFinalityAreZero() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        SnapshotCommitmentService nonBoundary = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    providerCalls.incrementAndGet();
                    return commitment(9);
                },
                SnapshotCommitmentService.defaultSelector((store, params, tip, cl, maxEpoch) -> {
                    throw new AssertionError("ancestry must not be read for a non-boundary beacon");
                }));
        BlockStoreInterface store = emptyStore();
        assertEquals(Sha256Hash.ZERO_HASH, nonBoundary.expectedCommitmentForCandidate(store,
                configuredParams(), SLOTS + 1, 2 * SLOTS, Sha256Hash.of(fill(1))),
                "a non-epoch-start beacon carries ZERO");
        assertEquals(0, providerCalls.get());

        SnapshotCommitmentService preFinality = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> {
                    providerCalls.incrementAndGet();
                    return commitment(9);
                },
                (s, params, bh, cl, slot, parent) -> null);
        assertEquals(Sha256Hash.ZERO_HASH, preFinality.expectedCommitmentForCandidate(store,
                configuredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))),
                "before the first finalized epoch the commitment is ZERO");
        assertEquals(0, providerCalls.get());
    }

    @Test
    void candidateSelectorDefersOnMissingRetainedAndValidatedSlot() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        SnapshotCommitmentService service = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    providerCalls.incrementAndGet();
                    return commitment(1);
                },
                SnapshotCommitmentService.defaultSelector(
                        (store, params, tip, cl, maxEpoch) -> {
                            throw new AssertionError("ancestry must not be read without a slot");
                        }));
        BlockStoreInterface store = emptyStore();
        assertThrows(TransientCheckException.class,
                () -> service.expectedCommitmentForCandidate(store, configuredParams(), -1L,
                        2 * SLOTS, Sha256Hash.of(fill(2))),
                "missing retained/validated slot is a defer, never NONE");
        assertEquals(0, providerCalls.get());
    }

    @Test
    void candidateSelectorPassesStrictlyBelowExclusiveEpochIncludingExactBoundary() throws Exception {
        AtomicLong seenMaxEpoch = new AtomicLong(-1);
        SnapshotCommitmentService service = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> commitment(7),
                SnapshotCommitmentService.defaultSelector((store, params, tip, cl, maxEpoch) -> {
                    seenMaxEpoch.set(maxEpoch);
                    return new SnapshotSelector.Anchor(fill(7), 2 * SLOTS, SLOTS, 1L);
                }));
        BlockStoreInterface store = emptyStore();
        // Non-multiple chainlength 20 at epoch 2: latest provable finalized is e-1 = 1.
        Sha256Hash c = service.expectedCommitmentForCandidate(store, configuredParams(), SLOTS,
                20L, Sha256Hash.of(fill(2)));
        assertEquals(Sha256Hash.wrap(commitment(7)), c);
        assertEquals(1L, seenMaxEpoch.get());

        // Exact epoch boundary chainlength 16 uses the same strict-below rule
        // (e - 1) as the stored path, so the same beacon yields one commitment.
        seenMaxEpoch.set(-1);
        Sha256Hash exact = service.expectedCommitmentForCandidate(store, configuredParams(),
                SLOTS, 2 * SLOTS, Sha256Hash.of(fill(2)));
        assertEquals(Sha256Hash.wrap(commitment(7)), exact);
        assertEquals(1L, seenMaxEpoch.get(),
                "exact-boundary candidate must use e-1, not a special e-2 case");
    }

    @Test
    void candidateAndStoredSelectorAgreeAtAndOffEpochBoundary() throws Exception {
        for (long slots : new long[] {8L, 32L, 6L}) {
            for (long chainlength : new long[] {3L * slots, 3L * slots + 1L}) {
                TestParams params = new TestParams();
                params.setSlotsPerEpoch(slots);
                byte[] key = new byte[net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES];
                key[0] = 1;
                params.setModuleSetAuthorityPubkey(key);

                byte[] cpHash = fill(51);
                byte[] commitment = commitment(52);
                AtomicLong candidateMax = new AtomicLong(-1);
                AtomicLong storedMax = new AtomicLong(-1);
                AtomicLong candidateEpoch = new AtomicLong(-1);
                AtomicLong storedEpoch = new AtomicLong(-1);
                byte[][] candidateCp = new byte[1][];
                byte[][] storedCp = new byte[1][];

                SnapshotCommitmentService candidateService = new SnapshotCommitmentService(
                        (store, p, cp, cl, slot, epoch, witness) -> {
                            candidateCp[0] = cp.getBytes();
                            candidateEpoch.set(epoch);
                            return commitment;
                        },
                        SnapshotCommitmentService.defaultSelector(
                                (store, p, tip, cl, maxEpoch) -> {
                                    candidateMax.set(maxEpoch);
                                    return new SnapshotSelector.Anchor(cpHash, 2L * slots,
                                            slots, maxEpoch);
                                }));
                SnapshotCommitmentService storedService = new SnapshotCommitmentService(
                        (store, p, cp, cl, slot, epoch, witness) -> {
                            storedCp[0] = cp.getBytes();
                            storedEpoch.set(epoch);
                            return commitment;
                        },
                        SnapshotCommitmentService.defaultSelector(
                                (store, p, tip, cl, maxEpoch) -> {
                                    storedMax.set(maxEpoch);
                                    return new SnapshotSelector.Anchor(cpHash, 2L * slots,
                                            slots, maxEpoch);
                                }));
                BlockStoreInterface store = mock(BlockStoreInterface.class);
                when(store.getBlockSlot(any())).thenReturn(slots);
                when(store.getPosState(anyString(), anyString())).thenReturn(null);

                Sha256Hash candidate = candidateService.expectedCommitmentForCandidate(store,
                        params, slots, chainlength, Sha256Hash.of(fill(53)));
                Sha256Hash stored = storedService.expectedCommitmentForStored(store, params,
                        Sha256Hash.of(fill(53)), chainlength, slots);
                assertEquals(3L - 1L, candidateMax.get(),
                        "candidate strict-below epoch for slots=" + slots
                                + " chainlength=" + chainlength);
                assertEquals(candidateMax.get(), storedMax.get(),
                        "candidate/stored max epoch must agree for slots=" + slots
                                + " chainlength=" + chainlength);
                assertArrayEquals(candidateCp[0], storedCp[0]);
                assertEquals(candidateEpoch.get(), storedEpoch.get());
                assertEquals(Sha256Hash.wrap(commitment), candidate);
                assertEquals(candidate, stored);
            }
        }
    }

    @Test
    void snapshotSelectorSelectMatchesDefaultSelector() throws Exception {
        // Finding 7: SnapshotSelector.select's exclusive cap must select the
        // latest finalized checkpoint at epoch - 1 for exact and off-boundary
        // chainlengths, matching SnapshotCommitmentService.defaultSelector.
        for (long slots : new long[] { 8L, 32L, 6L }) {
            for (long chainlength : new long[] { 3L * slots, 3L * slots + 1L, 4L * slots - 1L }) {
                TestParams params = new TestParams();
                params.setSlotsPerEpoch(slots);
                byte[] key = new byte[net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES];
                key[0] = 1;
                params.setModuleSetAuthorityPubkey(key);
                long beaconEpoch = chainlength / slots;
                long anchorEpoch = beaconEpoch - 1L;
                long beaconSlot = beaconEpoch * slots;
                byte[] cpHash = fill(61);
                byte[] beacon = fill(62);

                SnapshotSelector.Selection viaSelector = SnapshotSelector.select(beacon, chainlength,
                        beaconSlot, slots, (bh, cl, spe, maxExclusive) ->
                                new SnapshotSelector.Anchor(cpHash, anchorEpoch * slots, slots,
                                        maxExclusive - 1L));
                assertNotNull(viaSelector,
                        "chainlength " + chainlength + " must select the epoch - 1 checkpoint");
                assertEquals(anchorEpoch, viaSelector.epoch(),
                        "slots=" + slots + " chainlength=" + chainlength);

                byte[][] defaultCheckpoint = new byte[1][];
                AtomicLong defaultEpoch = new AtomicLong(-1L);
                SnapshotCommitmentService service = new SnapshotCommitmentService(
                        (store, p, cp, cl, slot, epoch, witness) -> {
                            defaultCheckpoint[0] = cp.getBytes();
                            defaultEpoch.set(epoch);
                            return commitment(63);
                        },
                        SnapshotCommitmentService.defaultSelector(
                                (store, p, tip, cl, maxEpoch) -> new SnapshotSelector.Anchor(
                                        cpHash, anchorEpoch * slots, slots, anchorEpoch)));
                BlockStoreInterface store = mock(BlockStoreInterface.class);
                when(store.getBlockSlot(any())).thenReturn(beaconSlot);
                when(store.getPosState(anyString(), anyString())).thenReturn(null);

                assertNotNull(service.expectedCommitmentForStored(store, params,
                        Sha256Hash.wrap(beacon), chainlength, beaconSlot));
                assertArrayEquals(viaSelector.checkpointHash(), defaultCheckpoint[0],
                        "checkpoint hash parity for slots=" + slots + " chainlength=" + chainlength);
                assertEquals(viaSelector.epoch(), defaultEpoch.get(),
                        "epoch parity for slots=" + slots + " chainlength=" + chainlength);
            }
        }
    }

    @Test
    void candidateWitnessUsesParentActualChainlengthAndDefersBelowMissedBoundary()
            throws Exception {
        byte[] parent = fill(41);
        byte[] cpHash = fill(42);
        AtomicLong witnessChainlength = new AtomicLong(-1L);
        byte[][] witnessHash = new byte[1][];
        AtomicInteger providerCalls = new AtomicInteger();
        SnapshotCommitmentService service = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> {
                    providerCalls.incrementAndGet();
                    assertNotNull(witness);
                    witnessChainlength.set(witness.chainlength());
                    witnessHash[0] = witness.hash();
                    return commitment(43);
                },
                SnapshotCommitmentService.defaultSelector(
                        (store, params, tip, cl, maxEpoch) ->
                                new SnapshotSelector.Anchor(cpHash, 23L, 23L, 3L)));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockSlot(any())).thenReturn(32L);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        when(store.get(any())).thenReturn(null);
        // The candidate's reward parent sits at chainlength 33 while the
        // candidate itself declares chainlength 34.
        when(store.getRewardChainLength(Sha256Hash.wrap(parent))).thenReturn(33L);

        Sha256Hash commitment = service.expectedCommitmentForCandidate(store,
                configuredParams(), 32L, 34L, Sha256Hash.wrap(parent));
        assertEquals(Sha256Hash.wrap(commitment(43)), commitment);
        assertEquals(33L, witnessChainlength.get(),
                "the witness must carry the parent's actual chain state chainlength, not 34");
        assertArrayEquals(parent, witnessHash[0]);

        // A reward parent exactly at the missed-slot epoch boundary (24) has
        // not crossed it, so the anchor (block 23, logical epoch 3) cannot be
        // proven: the selection defers without running the provider.
        when(store.getRewardChainLength(Sha256Hash.wrap(parent))).thenReturn(24L);
        assertThrows(TransientCheckException.class,
                () -> service.expectedCommitmentForCandidate(store, configuredParams(),
                        32L, 34L, Sha256Hash.wrap(parent)));
        assertEquals(1, providerCalls.get(),
                "a deferred witness must not reach the commitment provider");
    }

    @Test
    void storedBeaconUsesRetainedSlotEvenWhenBodyIsBlanked() throws Exception {
        byte[] beaconHash = fill(11);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockSlot(Sha256Hash.wrap(beaconHash))).thenReturn(2 * SLOTS);
        when(store.get(any())).thenReturn(null); // body pruned/blanked
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        SnapshotCommitmentService service = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> commitment(12),
                SnapshotCommitmentService.defaultSelector(
                        (s, params, tip, cl, maxEpoch) ->
                                new SnapshotSelector.Anchor(fill(13), 2 * SLOTS, SLOTS, 1L)));
        Sha256Hash got = service.expectedCommitmentForStored(store, configuredParams(),
                Sha256Hash.wrap(beaconHash), 3 * SLOTS, -1L);
        assertEquals(Sha256Hash.wrap(commitment(12)), got);
        verify(store, never()).get(any());
    }

    @Test
    void retainedSlotFallsBackToVerifiedSnapfloorAndDefersOnMissingOrCorrupt() throws Exception {
        NetworkParameters params = configuredParams();
        Sha256Hash cp = Sha256Hash.wrap(fill(21));
        VerifiedFloorFixture f = VerifiedFloorFixture.local(params, cp, 5000L, 625L, 4000L)
                .seed();
        BlockStoreInterface store = f.store();
        when(store.getBlockSlot(any())).thenReturn(-1L);
        assertEquals(4000L, SnapshotCommitmentService.retainedSlotOrNull(store, cp));
        assertThrows(TransientCheckException.class,
                () -> SnapshotCommitmentService.retainedSlotOrNull(store, cp, 7L),
                "a persisted era-0 floor must not satisfy an era-7 retained-slot lookup");

        // Missing evidence for a present floor is not trusted: fail closed.
        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY);
        assertThrows(TransientCheckException.class,
                () -> SnapshotCommitmentService.retainedSlotOrNull(store, cp),
                "a floor without persisted completion evidence defers");

        f.pos.remove(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY);
        assertNull(SnapshotCommitmentService.retainedSlotOrNull(store, cp),
                "no retained blocks.slot row and no floor metadata is absent, not a slot");

        f.pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY,
                new byte[] { 1, 2, 3 });
        assertThrows(TransientCheckException.class,
                () -> SnapshotCommitmentService.retainedSlotOrNull(store, cp),
                "corrupt snapfloor metadata defers");
    }

    @Test
    void configuredEraIsThreadedIntoProviderAndIsolatesTheCache() throws Exception {
        byte[] cpHash = fill(61);
        byte[] eraOne = commitment(62);
        byte[] eraTwo = commitment(63);
        java.util.List<Long> providerEras = new java.util.ArrayList<>();
        SnapshotCommitmentService.CommitmentProvider provider =
                new SnapshotCommitmentService.CommitmentProvider() {
                    @Override
                    public byte[] snapshotCommitment(BlockStoreInterface store,
                            NetworkParameters params, Sha256Hash cp, long cl, long slot,
                            long epoch, SnapshotSelector.Witness witness) {
                        throw new AssertionError("era-0 overload must not run for era 1/2");
                    }

                    @Override
                    public byte[] snapshotCommitment(BlockStoreInterface store,
                            NetworkParameters params, Sha256Hash cp, long cl, long slot,
                            long epoch, SnapshotSelector.Witness witness, long eraId) {
                        providerEras.add(eraId);
                        return eraId == 1L ? eraOne : eraTwo;
                    }
                };
        SnapshotCommitmentService service = new SnapshotCommitmentService(provider,
                (store, params, bh, cl, slot, parent) -> selection(cpHash, 2 * SLOTS, SLOTS, 1L),
                1L);
        BlockStoreInterface store = emptyStore();

        assertEquals(Sha256Hash.wrap(eraOne), service.expectedCommitmentForCandidate(store,
                configuredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))));
        // Same checkpoint/selection, different configured era must recompute.
        service.setExpectedEraId(2L);
        assertEquals(Sha256Hash.wrap(eraTwo), service.expectedCommitmentForCandidate(store,
                configuredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))));
        assertEquals(java.util.List.of(1L, 2L), providerEras,
                "the configured era must be passed to the era-aware provider");
        // Returning to era 1 reuses its own cached entry, never era 2's value.
        service.setExpectedEraId(1L);
        assertEquals(Sha256Hash.wrap(eraOne), service.expectedCommitmentForCandidate(store,
                configuredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))));
        assertEquals(2, providerEras.size(), "era-1 cache entry must be reused");
    }

    @Test
    void providerWithoutEraSupportFailsClosedForNonDefaultEra() throws Exception {
        SnapshotCommitmentService legacy = new SnapshotCommitmentService(
                (store, params, cp, cl, slot, epoch, witness) -> commitment(64),
                (store, params, bh, cl, slot, parent) -> selection(fill(65), 2 * SLOTS, SLOTS, 1L));
        legacy.setExpectedEraId(3L);

        assertThrows(TransientCheckException.class,
                () -> legacy.expectedCommitmentForCandidate(emptyStore(), configuredParams(),
                        SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))),
                "a provider that cannot compute a non-default era must fail closed");
        assertThrows(IllegalArgumentException.class, () -> legacy.setExpectedEraId(-1L));
    }

    @Test
    void unreadableAncestryAndProviderFailureDefer() throws Exception {
        BlockStoreInterface store = emptyStore();
        SnapshotCommitmentService readonly = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> commitment(1),
                (s, params, bh, cl, slot, parent) -> {
                    throw new SnapshotSelector.DeferredSelectionException("incomplete ancestry");
                });
        assertThrows(TransientCheckException.class,
                () -> readonly.expectedCommitmentForCandidate(store, configuredParams(), SLOTS,
                        2 * SLOTS, Sha256Hash.of(fill(1))));

        SnapshotCommitmentService failingProvider = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> {
                    throw new TransientCheckException("row source unavailable");
                },
                (s, params, bh, cl, slot, parent) -> selection(fill(2), 2 * SLOTS, SLOTS, 1L));
        assertThrows(TransientCheckException.class,
                () -> failingProvider.expectedCommitmentForCandidate(store, configuredParams(),
                        SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))));

        SnapshotCommitmentService zeroProvider = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> new byte[32],
                (s, params, bh, cl, slot, parent) -> selection(fill(2), 2 * SLOTS, SLOTS, 1L));
        assertThrows(TransientCheckException.class,
                () -> zeroProvider.expectedCommitmentForCandidate(store, configuredParams(),
                        SLOTS, 2 * SLOTS, Sha256Hash.of(fill(1))),
                "a zero provider result is a defer, never a fabricated zero commitment");
    }

    @Test
    void configuredProposalAssignsExpectedAndDefersWithoutWritingWrongValue() {
        byte[] expected = commitment(31);
        SnapshotCommitmentService ok = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> expected,
                (s, params, bh, cl, slot, parent) -> selection(fill(31), 2 * SLOTS, SLOTS, 1L));
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(SLOTS, 1L, 0L,
                Sha256Hash.wrap(fill(4)));
        assertTrue(ok.assignProposalCommitment(sd, mock(BlockStoreInterface.class),
                configuredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(4))));
        assertEquals(Sha256Hash.wrap(expected), sd.getSnapshotCommitment());

        SnapshotCommitmentService deferred = new SnapshotCommitmentService(
                (s, params, cp, cl, slot, epoch, witness) -> {
                    throw new TransientCheckException("state missing");
                },
                (s, params, bh, cl, slot, parent) -> selection(fill(31), 2 * SLOTS, SLOTS, 1L));
        net.bigtai.core.SlotData sd2 = new net.bigtai.core.SlotData(SLOTS, 1L, 0L,
                Sha256Hash.wrap(fill(4)));
        sd2.setSnapshotCommitment(Sha256Hash.wrap(fill(99)));
        assertTrue(!deferred.assignProposalCommitment(sd2, mock(BlockStoreInterface.class),
                configuredParams(), SLOTS, 2 * SLOTS, Sha256Hash.of(fill(4))),
                "explicit defer returns false");
        assertEquals(Sha256Hash.ZERO_HASH, sd2.getSnapshotCommitment(),
                "deferred proposal must not leave a wrong nonzero commitment");
    }
}
