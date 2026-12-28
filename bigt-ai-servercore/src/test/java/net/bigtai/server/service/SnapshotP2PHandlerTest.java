package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.p2p.node.SnapshotTransport;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PCommands;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.SnapshotWireCodec.Frame;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.ValidatorModule;

/** A.11/R26 snapshot P2P handler dispatch, caps, rate limit and rejection tests. */
class SnapshotP2PHandlerTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();
    private static final NetAddress PEER = NetAddress.fromHost("127.0.0.1", 41000);
    private static final NetAddress OTHER_PEER = NetAddress.fromHost("127.0.0.1", 41001);
    private static final String CHAIN = "snap-p2p-test";
    private static final long ERA = 4L;
    private static final long CL = 5000L;
    private static final long SLOT = 40_000L;
    private static final long EPOCH = CL / SnapshotConstants.SLOTS_PER_EPOCH;

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static byte[] u64(long value) {
        return new StateCodec.Writer().u64(value).toBytes();
    }

    private static StateTree.Leaf outputLeaf(int i) {
        return new StateTree.Leaf(
                StateTree.keyMaterial("outputs", u64(i)),
                ("value-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static final class Fixture {
        final SnapshotServingSource source;
        final byte[] snapshotId;
        final byte[] qcBytes;
        final byte[] manifestBytes;
        final SnapshotWireCodec.SnapReq snapReq;

        Fixture() {
            byte[] genesis = filled(0x01, 32);
            byte[] params = filled(0x02, 32);
            byte[] checkpoint = filled(0x03, 32);
            Map<String, Integer> versions = Map.of("core", 1);
            CoverageManifest coverage = CoverageManifest.baseline(versions);
            List<StateTree.Leaf> leaves = List.of(outputLeaf(0), outputLeaf(1));
            StateSnapshotBuilder builder = new StateSnapshotBuilder(CHAIN, ERA, genesis,
                    checkpoint, CL, SLOT, EPOCH, params, 2, coverage);
            builder.addModule("core", 1, leaves);
            StateSnapshotBuilder.Result built = builder.build();
            this.manifestBytes = filled(0x7a, 12);
            this.qcBytes = filled(0x7b, 20);
            Map<String, List<StateTree.Leaf>> byModule = new LinkedHashMap<>();
            byModule.put("core", leaves);
            this.source = SnapshotServingSource.fromBuilt(built, byModule, manifestBytes,
                    qcBytes);
            this.snapshotId = source.snapshotId();
            this.snapReq = new SnapshotWireCodec.SnapReq(CHAIN, ERA, genesis, checkpoint, CL,
                    EPOCH, built.body().schemaVersion(), built.body().ruleVersion(), 0);
        }

        byte[] requestFrame(Command command, long requestId, byte[] snapshotId, byte[] payload) {
            return new Frame(command, SnapshotWireCodec.FRAME_REQUEST, requestId, snapshotId,
                    payload).encode();
        }
    }

    private static P2PMessage send(SnapshotP2PHandler handler, String command, byte[] payload) {
        return send(handler, command, payload, PEER);
    }

    private static P2PMessage send(SnapshotP2PHandler handler, String command, byte[] payload,
            NetAddress peer) {
        return handler.handleSnapshot(new SnapshotTransport.Request(command, peer,
                SnapshotTransport.peekRequestId(payload), payload));
    }

    private static Frame decode(P2PMessage message) {
        assertNotNull(message);
        return Frame.decode(message.payload());
    }

    private static SnapshotWireCodec.SnapRej reject(P2PMessage message) {
        assertEquals(P2PCommands.SNAPREJ, message.command());
        Frame frame = decode(message);
        assertEquals(SnapshotWireCodec.FRAME_REJECT, frame.frameKind());
        return SnapshotWireCodec.SnapRej.decode(frame.payload());
    }

    @Test
    void validSnapshotFramesDispatchToServingSource() {
        Fixture fx = new Fixture();
        SnapshotP2PHandler handler = new SnapshotP2PHandler(fx.source, null, 1000,
                () -> 1000L);
        assertTrue(handler.servingSnapshot());

        byte[] offerBytes = fx.requestFrame(Command.SNAPREQ, 1L, new byte[32],
                fx.snapReq.encode());
        P2PMessage offerMsg = send(handler, P2PCommands.SNAPREQ, offerBytes);
        assertEquals(P2PCommands.SNAPOFF, offerMsg.command());
        Frame offerFrame = decode(offerMsg);
        assertEquals(SnapshotWireCodec.FRAME_RESPONSE, offerFrame.frameKind());
        assertEquals(1L, offerFrame.requestId());
        assertArrayEquals(fx.source.snapshotId(), offerFrame.snapshotId());
        SnapshotWireCodec.SnapOff offer = SnapshotWireCodec.SnapOff.decode(offerFrame.payload());
        assertEquals(SnapshotWireCodec.SnapOff.FLAG_QC_AVAILABLE
                | SnapshotWireCodec.SnapOff.FLAG_MANIFEST_INDEXED, offer.flags());

        byte[] bodBytes = fx.requestFrame(Command.SNAPBOD, 2L, fx.snapshotId, new byte[0]);
        P2PMessage bodMsg = send(handler, P2PCommands.SNAPBOD, bodBytes);
        assertEquals(P2PCommands.SNAPBOD, bodMsg.command());
        Frame bodFrame = decode(bodMsg);
        assertEquals(2L, bodFrame.requestId());
        assertArrayEquals(fx.snapshotId, bodFrame.snapshotId());
        SnapshotWireCodec.SnapBod bod = SnapshotWireCodec.SnapBod.decode(bodFrame.payload());
        assertArrayEquals(fx.manifestBytes, bod.moduleSelectionManifest());
        assertTrue(bod.body().length > 0);

        byte[] mnfBytes = fx.requestFrame(Command.SNAPMNF, 3L, fx.snapshotId,
                new SnapshotWireCodec.SnapMnfRequest("core", 0, 64).encode());
        P2PMessage mnfMsg = send(handler, P2PCommands.SNAPMNF, mnfBytes);
        assertEquals(P2PCommands.SNAPMNF, mnfMsg.command());
        SnapshotWireCodec.SnapMnfResponse mnf =
                SnapshotWireCodec.SnapMnfResponse.decode(decode(mnfMsg).payload());
        assertEquals("core", mnf.moduleName());
        assertEquals(1, mnf.entries().size());

        byte[] chnkBytes = fx.requestFrame(Command.SNAPCHNK, 4L, fx.snapshotId,
                new SnapshotWireCodec.SnapChunkRequest("core", 0).encode());
        P2PMessage chnkMsg = send(handler, P2PCommands.SNAPCHNK, chnkBytes);
        assertEquals(P2PCommands.SNAPCHNK, chnkMsg.command());
        SnapshotWireCodec.SnapChunkResponse chunk =
                SnapshotWireCodec.SnapChunkResponse.decode(decode(chnkMsg).payload());
        assertEquals("core", chunk.moduleName());
        assertEquals(0, chunk.chunkIndex());
        assertTrue(chunk.rawBytes() > 0);

        byte[] prfBytes = fx.requestFrame(Command.SNAPPRF, 5L, fx.snapshotId,
                new SnapshotWireCodec.SnapProofRequest("core", 0, 10).encode());
        P2PMessage prfMsg = send(handler, P2PCommands.SNAPPRF, prfBytes);
        assertEquals(P2PCommands.SNAPPRF, prfMsg.command());
        SnapshotWireCodec.SnapProofResponse proof =
                SnapshotWireCodec.SnapProofResponse.decode(decode(prfMsg).payload());
        assertEquals(2, proof.leaves().size());

        byte[] absentMaterial = StateTree.keyMaterial("outputs", u64(99));
        byte[] absBytes = fx.requestFrame(Command.SNAPABS, 6L, fx.snapshotId,
                new SnapshotWireCodec.SnapAbsRequest("core", absentMaterial).encode());
        P2PMessage absMsg = send(handler, P2PCommands.SNAPABS, absBytes);
        assertEquals(P2PCommands.SNAPABS, absMsg.command());
        SnapshotWireCodec.SnapAbsResponse absent =
                SnapshotWireCodec.SnapAbsResponse.decode(decode(absMsg).payload());
        assertArrayEquals(absentMaterial, absent.keyMaterial());
        assertEquals(SnapshotWireCodec.SnapAbsResponse.TERMINAL_EMPTY, absent.terminal());

        byte[] qcBytes = fx.requestFrame(Command.SNAPQC, 7L, fx.snapshotId, new byte[0]);
        P2PMessage qcMsg = send(handler, P2PCommands.SNAPQC, qcBytes);
        assertEquals(P2PCommands.SNAPQC, qcMsg.command());
        SnapshotWireCodec.SnapQcResponse qc =
                SnapshotWireCodec.SnapQcResponse.decode(decode(qcMsg).payload());
        assertArrayEquals(fx.qcBytes, qc.qcBytes());
    }

    @Test
    void malformedWrongIdAndWrongFrameKindRejectWithCodes() {
        Fixture fx = new Fixture();
        SnapshotP2PHandler handler = new SnapshotP2PHandler(fx.source, null, 1000,
                () -> 1000L);

        // snapshotId mismatch -> code 2
        byte[] wrongId = fx.requestFrame(Command.SNAPBOD, 11L, filled(0x55, 32),
                new byte[0]);
        SnapshotWireCodec.SnapRej idReject = reject(send(handler, P2PCommands.SNAPBOD,
                wrongId));
        assertEquals(SnapshotWireCodec.CODE_SNAPSHOT_ID, idReject.code());
        assertEquals(11L, decode(send(handler, P2PCommands.SNAPBOD, wrongId)).requestId());

        // requestId correlation mismatch -> code 4
        byte[] validBod = fx.requestFrame(Command.SNAPBOD, 12L, fx.snapshotId, new byte[0]);
        SnapshotTransport.Request mismatched = new SnapshotTransport.Request(
                P2PCommands.SNAPBOD, PEER, 999L, validBod);
        SnapshotWireCodec.SnapRej reqReject = reject(handler.handleSnapshot(mismatched));
        assertEquals(SnapshotWireCodec.CODE_MALFORMED, reqReject.code());

        // zero requestId in the common header -> code 4
        byte[] zeroRequestId = new StateCodec.Writer().u16(SnapshotWireCodec.VERSION).u8(1)
                .u32(0).raw(new byte[32]).toBytes();
        assertEquals(SnapshotWireCodec.CODE_MALFORMED,
                reject(send(handler, P2PCommands.SNAPREQ, zeroRequestId)).code());

        // unsupported version -> code 1
        byte[] badVersion = new StateCodec.Writer().u16(2).u8(1).u32(13L)
                .raw(new byte[32]).toBytes();
        assertEquals(SnapshotWireCodec.CODE_VERSION,
                reject(send(handler, P2PCommands.SNAPREQ, badVersion)).code());

        // response frameKind sent as a request -> code 10
        byte[] responseKind = new Frame(Command.SNAPBOD, SnapshotWireCodec.FRAME_RESPONSE,
                14L, fx.snapshotId, new byte[0]).encode();
        assertEquals(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                reject(send(handler, P2PCommands.SNAPBOD, responseKind)).code());

        // truncated payload -> code 4
        assertEquals(SnapshotWireCodec.CODE_MALFORMED,
                reject(send(handler, P2PCommands.SNAPBOD, new byte[] {1})).code());

        // unknown command -> code 4
        assertEquals(SnapshotWireCodec.CODE_MALFORMED,
                reject(send(handler, "unknownsnap", new byte[0])).code());
    }

    @Test
    void overCapRequestsAndRelayFrameCapsUseSnapshotWireCodec() {
        Fixture fx = new Fixture();
        SnapshotP2PHandler handler = new SnapshotP2PHandler(fx.source, null, 1000,
                () -> 1000L);

        SnapshotWireCodec.SnapRej requestCap = reject(send(handler, P2PCommands.SNAPREQ,
                new byte[SnapshotConstants.MAX_REQUEST_BYTES + 1]));
        assertEquals(SnapshotWireCodec.CODE_OVER_CAP, requestCap.code());

        SnapshotWireCodec.SnapRej absCap = reject(send(handler, P2PCommands.SNAPABS,
                new byte[SnapshotConstants.MAX_ABS_REQUEST_BYTES + 1]));
        assertEquals(SnapshotWireCodec.CODE_OVER_CAP, absCap.code());

        // Relay frame caps stay at the A.11/R26 values.
        assertEquals(SnapshotConstants.MAX_CHUNK_MESSAGE_BYTES,
                SnapshotTransport.maxFrameBytes(P2PCommands.SNAPCHNK,
                        SnapshotWireCodec.FRAME_RESPONSE));
        assertEquals(SnapshotConstants.MAX_SINGLE_LEAF_PROOF_BYTES,
                SnapshotTransport.maxFrameBytes(P2PCommands.SNAPPRF,
                        SnapshotWireCodec.FRAME_RESPONSE));
        assertEquals(SnapshotConstants.MAX_REJECT_BYTES,
                SnapshotTransport.maxFrameBytes(P2PCommands.SNAPREJ,
                        SnapshotWireCodec.FRAME_REJECT));
    }

    @Test
    void perPeerRateLimitRejectsCode6AndRecoversNextWindow() {
        Fixture fx = new Fixture();
        AtomicLong clock = new AtomicLong(1000L);
        SnapshotP2PHandler handler = new SnapshotP2PHandler(fx.source, null, 1, clock::get);
        byte[] bod = fx.requestFrame(Command.SNAPBOD, 21L, fx.snapshotId, new byte[0]);

        assertEquals(P2PCommands.SNAPBOD, send(handler, P2PCommands.SNAPBOD, bod, PEER).command());
        SnapshotWireCodec.SnapRej limited = reject(
                send(handler, P2PCommands.SNAPBOD, bod, PEER));
        assertEquals(SnapshotWireCodec.CODE_RATE_LIMITED, limited.code());

        // Another peer has its own budget.
        assertEquals(P2PCommands.SNAPBOD,
                send(handler, P2PCommands.SNAPBOD, bod, OTHER_PEER).command());

        clock.addAndGet(1000L);
        assertEquals(P2PCommands.SNAPBOD, send(handler, P2PCommands.SNAPBOD, bod, PEER).command());
    }

    @Test
    void unavailableSourceAndVoteCollectorRejectCode5AndErrorsDoNotWrite() {
        Fixture fx = new Fixture();
        SnapshotP2PHandler empty = new SnapshotP2PHandler(null, null, 1000, () -> 1000L);
        byte[] bod = fx.requestFrame(Command.SNAPBOD, 31L, fx.snapshotId, new byte[0]);
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE,
                reject(send(empty, P2PCommands.SNAPBOD, bod)).code());
        byte[] voteFrame = fx.requestFrame(Command.SNAPVOTE, 32L, fx.snapshotId,
                new byte[0]);
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE,
                reject(send(empty, P2PCommands.SNAPVOTE, voteFrame)).code());

        byte[] validatorPubkey = new byte[ValidatorModule.PUBKEY_BYTES];
        validatorPubkey[0] = 1;
        SnapshotVoteCollector collector = new SnapshotVoteCollector(PROVIDER,
                List.of(new ValidatorModule.Entry(validatorPubkey, BigInteger.ONE)),
                new SnapshotVoteCollector.ExpectedSnapshot(fx.source.snapshotId(),
                        fx.source.body().snapshotCommitment(),
                        fx.source.body().checkpointHash(),
                        fx.source.body().checkpointChainlength(),
                        fx.source.body().checkpointEpoch()));
        SnapshotP2PHandler withVotes = new SnapshotP2PHandler(fx.source, collector, 1000,
                () -> 1000L);
        byte[] malformedVote = fx.requestFrame(Command.SNAPVOTE, 33L, fx.snapshotId,
                new byte[] {1, 2, 3});
        assertEquals(SnapshotWireCodec.CODE_MALFORMED,
                reject(send(withVotes, P2PCommands.SNAPVOTE, malformedVote)).code());
        assertEquals(0, collector.acceptedCount(),
                "a rejected vote must not write to the collector");
    }

    @Test
    void validVoteDispatchesToCollectorAndDuplicateIsReported() {
        Fixture fx = new Fixture();
        PQSignatureProvider.KeyPair pair = PROVIDER.generateKeyPair(
                PQConstants.ALG_ML_DSA_87, filled(0x44, 32));
        List<ValidatorModule.Entry> validators = List.of(
                new ValidatorModule.Entry(pair.publicKey(), BigInteger.ONE));
        SnapshotVoteCollector collector = new SnapshotVoteCollector(PROVIDER, validators,
                new SnapshotVoteCollector.ExpectedSnapshot(fx.source.snapshotId(),
                        fx.source.body().snapshotCommitment(),
                        fx.source.body().checkpointHash(),
                        fx.source.body().checkpointChainlength(),
                        fx.source.body().checkpointEpoch()));
        SnapshotP2PHandler handler = new SnapshotP2PHandler(fx.source, collector, 1000,
                () -> 1000L);
        SnapshotVoteCodec.Vote vote = SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(),
                fx.source.body().snapshotCommitment(),
                fx.source.body().checkpointHash(),
                fx.source.body().checkpointChainlength(),
                fx.source.body().checkpointEpoch(), pair.publicKey());
        byte[] request = fx.requestFrame(Command.SNAPVOTE, 41L, fx.snapshotId,
                vote.encode());

        P2PMessage first = send(handler, P2PCommands.SNAPVOTE, request);
        assertEquals(P2PCommands.SNAPVOTE, first.command());
        Frame firstFrame = decode(first);
        assertEquals(41L, firstFrame.requestId());
        assertArrayEquals(fx.snapshotId, firstFrame.snapshotId());
        assertEquals(SnapshotWireCodec.SnapVoteStatus.ACCEPTED_NEW,
                SnapshotWireCodec.SnapVoteStatus.decode(firstFrame.payload()).status());
        assertEquals(1, collector.acceptedCount());

        P2PMessage duplicate = send(handler, P2PCommands.SNAPVOTE, request);
        assertEquals(P2PCommands.SNAPVOTE, duplicate.command());
        assertEquals(SnapshotWireCodec.SnapVoteStatus.ACCEPTED_DUPLICATE,
                SnapshotWireCodec.SnapVoteStatus.decode(decode(duplicate).payload()).status());
        assertEquals(1, collector.acceptedCount());
    }
}
