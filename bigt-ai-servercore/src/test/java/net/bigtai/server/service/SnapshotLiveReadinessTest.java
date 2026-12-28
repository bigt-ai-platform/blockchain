package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.ImportJournal;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.SnapshotWireCodec.Frame;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapshotImportCoordinator;
import net.bigtai.store.SnapshotImportStore;

/** Live readiness refusal tests for serving, reads and snapshot-vote signing. */
class SnapshotLiveReadinessTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();
    private static final NetAddress PEER = NetAddress.fromHost("127.0.0.1", 41000);

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    // ------------------------------------------------------------------
    // Gate rules
    // ------------------------------------------------------------------

    @Test
    void preparedAndCommittedJournalsRefuseServingReadsAndSigning() throws Exception {
        FakeCoreJournal core = new FakeCoreJournal();
        SnapshotLiveReadiness gate = SnapshotLiveReadiness.fromCoordinator(coordinator(core));
        assertTrue(gate.isReady(SnapshotLiveReadiness.Operation.SERVING));
        assertTrue(gate.isReady(SnapshotLiveReadiness.Operation.READS));
        assertTrue(gate.isReady(SnapshotLiveReadiness.Operation.SIGNING));

        for (int phase : new int[] { ImportJournal.PHASE_PREPARED,
                ImportJournal.PHASE_COMMITTED }) {
            core.journal = new ImportJournal(phase, filled(1, 32), filled(2, 32), 5000L,
                    40_000L, 625L, filled(3, 32), filled(4, 32), List.of());
            for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
                assertFalse(gate.isReady(op), op + " must be refused at phase " + phase);
                String reason = gate.notReadyReason(op);
                assertTrue(reason.contains("PREPARED or COMMITTED"), reason);
                SnapshotLiveReadiness.NotReadyException ex = assertThrows(
                        SnapshotLiveReadiness.NotReadyException.class,
                        () -> gate.requireReady(op));
                assertEquals(op, ex.operation());
                assertTrue(ex.getMessage().contains("refused"));
            }
        }
        core.journal = null;
        assertTrue(gate.isReady(SnapshotLiveReadiness.Operation.SERVING));
    }

    @Test
    void unreadableJournalFailsClosedForAllOperations() {
        SnapshotLiveReadiness gate = new SnapshotLiveReadiness(() -> {
            throw new BlockStoreException("journal row corrupt");
        });
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertFalse(gate.isReady(op));
            String reason = gate.notReadyReason(op);
            assertTrue(reason.contains("unreadable"), reason);
            assertTrue(reason.contains("journal row corrupt"), reason);
        }
    }

    @Test
    void floorRebuildRefusesUntilBalancedCompletion() {
        SnapshotLiveReadiness gate = new SnapshotLiveReadiness();
        assertTrue(gate.isReady(SnapshotLiveReadiness.Operation.SERVING));
        gate.beginRebuild();
        gate.beginRebuild();
        assertTrue(gate.isRebuilding());
        for (SnapshotLiveReadiness.Operation op : SnapshotLiveReadiness.Operation.values()) {
            assertFalse(gate.isReady(op));
            assertTrue(gate.notReadyReason(op).contains("rebuilding"));
        }
        gate.endRebuild();
        assertFalse(gate.isReady(SnapshotLiveReadiness.Operation.SIGNING));
        gate.endRebuild();
        gate.endRebuild();
        assertFalse(gate.isRebuilding());
        assertTrue(gate.isReady(SnapshotLiveReadiness.Operation.SIGNING));
    }

    // ------------------------------------------------------------------
    // Serving / read refusal
    // ------------------------------------------------------------------

    @Test
    void handlerRefusesServingAndReadsWhileNotReadyThenServesWhenReady() {
        SnapshotServingSource source = source();
        SnapshotP2PHandler handler = new SnapshotP2PHandler(source, null, 60,
                System::currentTimeMillis);
        java.util.concurrent.atomic.AtomicBoolean busy =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        handler.setReadiness(new SnapshotLiveReadiness(busy::get));
        assertFalse(handler.servingSnapshot());

        SnapshotWireCodec.Frame req = snapReqFrame(source, 7L);
        P2PMessage rejected = handler.handleSnapshot(new net.bigtai.p2p.node.SnapshotTransport.Request(
                "snapreq", PEER, 7L, req.encode()));
        assertEquals("snaprej", rejected.command());
        SnapshotWireCodec.Frame rejFrame = Frame.decode(rejected.payload());
        assertEquals(7L, rejFrame.requestId());
        SnapshotWireCodec.SnapRej rej = SnapshotWireCodec.SnapRej.decode(rejFrame.payload());
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, rej.code());
        assertTrue(rej.detail().contains("not ready"), rej.detail());

        busy.set(false);
        assertTrue(handler.servingSnapshot());
        P2PMessage served = handler.handleSnapshot(new net.bigtai.p2p.node.SnapshotTransport.Request(
                "snapreq", PEER, 7L, req.encode()));
        assertEquals("snapoff", served.command());
    }

    @Test
    void handlerRefusesVotesWhileReadPathNotReady() {
        SnapshotP2PHandler handler = new SnapshotP2PHandler(null, null);
        handler.setReadiness(new SnapshotLiveReadiness(() -> true));
        byte[] voteFrame = new Frame(Command.SNAPVOTE, SnapshotWireCodec.FRAME_REQUEST, 9L,
                filled(0x21, 32), filled(0x22, 16)).encode();
        P2PMessage rejected = handler.handleSnapshot(new net.bigtai.p2p.node.SnapshotTransport.Request(
                "snapvote", PEER, 9L, voteFrame));
        assertEquals("snaprej", rejected.command());
        SnapshotWireCodec.SnapRej rej = SnapshotWireCodec.SnapRej.decode(
                Frame.decode(rejected.payload()).payload());
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, rej.code());
    }

    // ------------------------------------------------------------------
    // Signing refusal (no guard write, no signature)
    // ------------------------------------------------------------------

    @Test
    void signingIsRefusedWhileJournalPreparedAndGuardIsNotWritten() throws Exception {
        PQSignatureProvider.KeyPair pair = PROVIDER.generateKeyPair(
                PQConstants.ALG_ML_DSA_87, filled(0x33, 32));
        List<ValidatorModule.Entry> validators = List.of(
                new ValidatorModule.Entry(pair.publicKey(), BigInteger.ONE));
        byte[] commitment = filled(0x44, 32);
        byte[] checkpoint = filled(0x55, 32);
        SnapshotVoteCollector.ExpectedSnapshot expected =
                new SnapshotVoteCollector.ExpectedSnapshot(filled(0x66, 32), commitment,
                        checkpoint, 5000L, 625L);
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, validators, expected);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);

        collector.setReadiness(new SnapshotLiveReadiness(() -> true));
        SnapshotVoteCollector.SnapshotVoteRejectedException rejected = assertThrows(
                SnapshotVoteCollector.SnapshotVoteRejectedException.class,
                () -> collector.signVote(store, pair.privateKey(), pair.publicKey(), expected,
                        false));
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, rejected.code());
        assertTrue(rejected.getMessage().contains("not ready")
                || rejected.getMessage().contains("PREPARED"), rejected.getMessage());
        verify(store, never()).savePosState(anyString(), anyString(), any());

        // Floor rebuild also refuses signing without writing the guard.
        SnapshotLiveReadiness rebuilding = new SnapshotLiveReadiness();
        rebuilding.beginRebuild();
        collector.setReadiness(rebuilding);
        SnapshotVoteCollector.SnapshotVoteRejectedException rebuildRejected = assertThrows(
                SnapshotVoteCollector.SnapshotVoteRejectedException.class,
                () -> collector.signVote(store, pair.privateKey(), pair.publicKey(), expected,
                        false));
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, rebuildRejected.code());
        verify(store, never()).savePosState(anyString(), anyString(), any());

        // Once ready, signing succeeds and writes exactly the durable guard.
        rebuilding.endRebuild();
        SnapshotVoteCodecHolder.assertSignature(collector.signVote(store, pair.privateKey(),
                pair.publicKey(), expected, false));
        verify(store).savePosState(anyString(), anyString(), any());
    }

    private static final class SnapshotVoteCodecHolder {
        static void assertSignature(net.bigtai.state.SnapshotVoteCodec.Vote vote) {
            assertTrue(net.bigtai.state.SnapshotVoteCodec.verifyVoteSignature(PROVIDER, vote));
        }
    }

    // ------------------------------------------------------------------
    // Post-import hooks
    // ------------------------------------------------------------------

    @Test
    void standardPostImportHooksInvokeCacheResets() throws Exception {
        List<String> events = new java.util.ArrayList<>();
        SnapshotPostImportHooks hooks = new SnapshotPostImportHooks()
                .add("reset-a", outcome -> events.add("a"))
                .add("reset-b", outcome -> events.add("b"));
        List<String> executed = hooks.run(null);
        assertEquals(List.of("reset-a", "reset-b"), executed);
        assertEquals(List.of("a", "b"), events);
        assertEquals(2, hooks.hooks().size());

        // Registering without a name/hook is rejected.
        assertThrows(IllegalArgumentException.class,
                () -> new SnapshotPostImportHooks().add("", outcome -> {
                }));
        assertThrows(IllegalArgumentException.class,
                () -> new SnapshotPostImportHooks().add("x", null));

        // The standard hooks run without touching a live node/store.
        List<String> standard = SnapshotPostImportHooks.standard(null).run(null);
        assertTrue(standard.contains("clear-tx-validated-cache"));
        assertTrue(standard.contains("clear-justified-on-ancestry-cache"));
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static SnapshotServingSource source() {
        byte[] genesis = filled(0x01, 32);
        byte[] checkpoint = filled(0x03, 32);
        Map<String, Integer> versions = Map.of("core", 1);
        CoverageManifest coverage = CoverageManifest.baseline(versions);
        List<StateTree.Leaf> leaves = List.of(
                new StateTree.Leaf(
                        StateTree.keyMaterial("outputs",
                                new StateCodec.Writer().u64(0).toBytes()),
                        "value".getBytes(StandardCharsets.UTF_8)));
        StateSnapshotBuilder builder = new StateSnapshotBuilder("readiness-test", 0L,
                genesis, checkpoint, 5000L, 40_000L, 625L, filled(9, 32), 2, coverage);
        builder.addModule("core", 1, leaves);
        StateSnapshotBuilder.Result built = builder.build();
        Map<String, List<StateTree.Leaf>> byModule = new LinkedHashMap<>();
        byModule.put("core", leaves);
        return SnapshotServingSource.fromBuilt(built, byModule, filled(0x7a, 12),
                filled(0x7b, 20));
    }

    private static SnapshotWireCodec.Frame snapReqFrame(SnapshotServingSource source,
            long requestId) {
        net.bigtai.state.SnapshotBody.Body body = source.body();
        SnapshotWireCodec.SnapReq req = new SnapshotWireCodec.SnapReq(body.chainId(),
                body.eraId(), body.genesisHash(), body.checkpointHash(),
                body.checkpointChainlength(), body.checkpointEpoch(), body.schemaVersion(),
                body.ruleVersion(), 0);
        return new Frame(Command.SNAPREQ, SnapshotWireCodec.FRAME_REQUEST, requestId,
                new byte[32], req.encode());
    }

    private static final class FakeCoreJournal implements SnapshotImportCoordinator.CoreJournal {
        ImportJournal journal;

        @Override
        public ImportJournal loadJournal() {
            return journal;
        }

        @Override
        public void saveJournal(ImportJournal journal) {
            this.journal = journal;
        }

        @Override
        public void clearJournal() {
            journal = null;
        }

        @Override
        public net.bigtai.state.SnapshotRecords.SnapshotFloor loadFloor() {
            return null;
        }

        @Override
        public void writeCompletion(SnapshotImportCoordinator.Completion completion) {
            throw new UnsupportedOperationException();
        }
    }

    private static SnapshotImportCoordinator coordinator(FakeCoreJournal core) {
        return new SnapshotImportCoordinator(core, List.of(new DummyStore()));
    }

    private static final class DummyStore implements SnapshotImportStore {
        @Override
        public String storeName() {
            return "core";
        }

        @Override
        public void stage(byte[] snapshotId, List<StagedRow> rows) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void swapStaged(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void discardStaging(byte[] snapshotId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void discardOrphanStaging(byte[] snapshotIdOrNull) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<byte[]> listStagedSnapshotIds() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<StagedRow> readStaged(byte[] snapshotId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AppliedMarker readAppliedMarker() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void writeAppliedMarker(byte[] snapshotId, byte[] checkpointHash,
                long checkpointChainlength) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void clearAppliedMarker() {
            throw new UnsupportedOperationException();
        }
    }
}
