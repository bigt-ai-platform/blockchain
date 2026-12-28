package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.service.SnapshotVoteCollector.AcceptedVote;
import net.bigtai.server.service.SnapshotVoteCollector.ExpectedSnapshot;
import net.bigtai.server.service.SnapshotVoteCollector.SnapshotVoteRejectedException;
import net.bigtai.server.service.SnapshotVoteCollector.Status;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotVoteGuardRecord;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.StateCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;

/** R14/A.11 snapshot vote collector and R25 guard tests. */
class SnapshotVoteCollectorTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();
    private static final List<PQSignatureProvider.KeyPair> PAIRS;
    private static final List<ValidatorModule.Entry> VALIDATORS;

    private static final byte[] BODY_HASH = h(5);
    private static final byte[] COMMITMENT = SnapshotVoteCodec.snapshotCommitment(BODY_HASH);
    private static final byte[] OTHER_BODY_HASH = h(55);
    private static final byte[] OTHER_COMMITMENT =
            SnapshotVoteCodec.snapshotCommitment(OTHER_BODY_HASH);
    private static final byte[] SNAPSHOT_ID = SnapshotVoteCodec.snapshotId(BODY_HASH);
    private static final byte[] CHECKPOINT = h(9);
    private static final long CL = 100L;
    private static final long EPOCH = 3L;

    static {
        List<PQSignatureProvider.KeyPair> pairs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            pairs.add(key(10 + i));
        }
        pairs.sort(Comparator.comparing(PQSignatureProvider.KeyPair::publicKey,
                StateCodec::compareUnsigned));
        PAIRS = List.copyOf(pairs);
        List<ValidatorModule.Entry> entries = new ArrayList<>();
        for (PQSignatureProvider.KeyPair pair : PAIRS) {
            entries.add(new ValidatorModule.Entry(pair.publicKey(), BigInteger.ONE));
        }
        VALIDATORS = List.copyOf(entries);
    }

    private static byte[] h(int fill) {
        byte[] out = new byte[32];
        Arrays.fill(out, (byte) fill);
        return out;
    }

    private static PQSignatureProvider.KeyPair key(int seedByte) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) seedByte);
        return PROVIDER.generateKeyPair(PQConstants.ALG_ML_DSA_87, seed);
    }

    private static ExpectedSnapshot expected() {
        return new ExpectedSnapshot(SNAPSHOT_ID, COMMITMENT, CHECKPOINT, CL, EPOCH);
    }

    private static SnapshotVoteCodec.Vote vote(int signerIndex, byte[] commitment,
            byte[] checkpointHash, long cl, long epoch) {
        PQSignatureProvider.KeyPair pair = PAIRS.get(signerIndex);
        return SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(), commitment, checkpointHash,
                cl, epoch, pair.publicKey());
    }

    private static SnapshotVoteCodec.Vote vote(int signerIndex) {
        return vote(signerIndex, COMMITMENT, CHECKPOINT, CL, EPOCH);
    }

    private static BlockStoreInterface dutyStore(Map<String, byte[]> rows) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            if (!"duty".equals(inv.getArgument(0))) {
                return null;
            }
            return rows.get(inv.getArgument(1));
        });
        org.mockito.Mockito.doAnswer(inv -> {
            rows.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(store).savePosState(anyString(), anyString(), any());
        return store;
    }

    @Test
    void strictSupermajorityAssemblesCanonicalQcInSignerOrder() {
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, VALIDATORS, expected());
        // Votes arrive out of canonical validator order: indices 3, 1, 0.
        AcceptedVote first = collector.accept(vote(3));
        assertEquals(Status.ACCEPTED_NEW, first.status());
        assertNull(first.assembledQc());
        AcceptedVote second = collector.accept(vote(1));
        assertEquals(Status.ACCEPTED_NEW, second.status());
        assertNull(second.assembledQc());
        assertTrue(collector.tryAssembleQc().isEmpty());
        AcceptedVote third = collector.accept(vote(0));
        assertEquals(Status.ACCEPTED_NEW, third.status());
        assertNotNull(third.assembledQc());

        SnapshotVoteCodec.Qc qc = collector.requireQc();
        assertEquals(3, qc.signatureCount());
        assertEquals(1, qc.signerBitmap().length);
        // Canonical LSB-first bits for indices 0, 1 and 3: 1 | 2 | 8 = 0x0B.
        assertEquals((byte) 0x0B, qc.signerBitmap()[0]);
        // Signatures are listed in ascending validator index order.
        assertArrayEquals(vote(0).signature(), qc.signatures().get(0));
        assertArrayEquals(vote(1).signature(), qc.signatures().get(1));
        assertArrayEquals(vote(3).signature(), qc.signatures().get(2));
        assertTrue(collector.verifyQc(qc, BODY_HASH));
        assertTrue(collector.verifyQc(qc, expected(), BODY_HASH));
        assertTrue(collector.verifyQcBytes(qc.encode(), BODY_HASH));
        assertFalse(collector.verifyQc(qc, OTHER_BODY_HASH));
        assertFalse(collector.verifyQc(qc, expected(), OTHER_BODY_HASH));
        assertArrayEquals(qc.encode(), SnapshotVoteCodec.Qc.decode(qc.encode()).encode());
    }

    @Test
    void duplicateResendIsIdempotentAndConflictingDigestIsRefused() {
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, VALIDATORS, expected());
        SnapshotVoteCodec.Vote v0 = vote(0);
        assertEquals(Status.ACCEPTED_NEW, collector.accept(v0).status());
        assertEquals(Status.ACCEPTED_DUPLICATE, collector.accept(v0).status());
        assertEquals(1, collector.acceptedCount());

        SnapshotVoteCodec.Vote conflicting = vote(0, OTHER_COMMITMENT, CHECKPOINT, CL, EPOCH);
        SnapshotVoteRejectedException conflict = assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.accept(conflicting));
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, conflict.code());
        assertEquals(1, collector.acceptedCount());

        // Same signer/epoch with a differing checkpoint hash is also refused.
        SnapshotVoteCodec.Vote otherCheckpoint = vote(0, COMMITMENT, h(17), CL, EPOCH);
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.accept(otherCheckpoint)).code());

        // A different signer with a mismatched commitment is rejected (code 7).
        SnapshotVoteCodec.Vote mismatch = vote(1, OTHER_COMMITMENT, CHECKPOINT, CL, EPOCH);
        assertEquals(SnapshotWireCodec.CODE_PROOF_MISMATCH, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.accept(mismatch)).code());

        // Unknown signer (valid signature, not in pinned set) is code 9.
        PQSignatureProvider.KeyPair outsider = key(77);
        SnapshotVoteCodec.Vote unknown = SnapshotVoteCodec.sign(PROVIDER, outsider.privateKey(),
                COMMITMENT, CHECKPOINT, CL, EPOCH, outsider.publicKey());
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.accept(unknown)).code());

        // Tampered signature is code 9.
        SnapshotVoteCodec.Vote good = vote(2);
        byte[] badSig = good.signature().clone();
        badSig[0] ^= 0x01;
        SnapshotVoteCodec.Vote bad = new SnapshotVoteCodec.Vote(good.version(),
                good.snapshotCommitment(), good.checkpointHash(), good.checkpointChainlength(),
                good.checkpointEpoch(), good.validatorPubkey(), badSig);
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.accept(bad)).code());
    }

    @Test
    void framedVoteHandlingReturnsStatusAndRejectCodes() {
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, VALIDATORS, expected());
        SnapshotVoteCodec.Vote v = vote(1);
        SnapshotWireCodec.Frame req = new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                SnapshotWireCodec.FRAME_REQUEST, 42L, SNAPSHOT_ID, v.encode());
        // Exercise real wire framing round-trip.
        SnapshotWireCodec.Frame wireReq = SnapshotWireCodec.Frame.decode(req.encode());
        SnapshotWireCodec.Frame response = collector.handleVoteFrame(Command.SNAPVOTE,
                new SnapshotWireCodec.Frame(Command.SNAPVOTE, wireReq.frameKind(),
                        wireReq.requestId(), wireReq.snapshotId(), wireReq.payload()));
        assertEquals(Command.SNAPVOTE, response.command());
        assertEquals(SnapshotWireCodec.FRAME_RESPONSE, response.frameKind());
        assertEquals(42L, response.requestId());
        assertArrayEquals(SNAPSHOT_ID, response.snapshotId());
        assertEquals(SnapshotWireCodec.SnapVoteStatus.ACCEPTED_NEW,
                SnapshotWireCodec.SnapVoteStatus.decode(response.payload()).status());

        SnapshotWireCodec.Frame duplicate = collector.handleVoteFrame(Command.SNAPVOTE,
                new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                        SnapshotWireCodec.FRAME_REQUEST, 43L, SNAPSHOT_ID, v.encode()));
        assertEquals(SnapshotWireCodec.SnapVoteStatus.ACCEPTED_DUPLICATE,
                SnapshotWireCodec.SnapVoteStatus.decode(duplicate.payload()).status());

        SnapshotVoteCodec.Vote conflicting = vote(1, OTHER_COMMITMENT, CHECKPOINT, CL, EPOCH);
        SnapshotWireCodec.Frame reject = collector.handleVoteOrReject(Command.SNAPVOTE,
                new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                        SnapshotWireCodec.FRAME_REQUEST, 44L, SNAPSHOT_ID,
                        conflicting.encode()));
        assertEquals(Command.SNAPREJ, reject.command());
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                SnapshotWireCodec.SnapRej.decode(reject.payload()).code());

        SnapshotWireCodec.Frame malformed = collector.handleVoteOrReject(Command.SNAPVOTE,
                new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                        SnapshotWireCodec.FRAME_REQUEST, 45L, SNAPSHOT_ID, new byte[10]));
        assertEquals(SnapshotWireCodec.CODE_MALFORMED,
                SnapshotWireCodec.SnapRej.decode(malformed.payload()).code());

        SnapshotWireCodec.Frame wrongSnapshotId = collector.handleVoteOrReject(Command.SNAPVOTE,
                new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                        SnapshotWireCodec.FRAME_REQUEST, 46L, h(1), v.encode()));
        assertEquals(SnapshotWireCodec.CODE_SNAPSHOT_ID,
                SnapshotWireCodec.SnapRej.decode(wrongSnapshotId.payload()).code());

        SnapshotWireCodec.Frame overCap = collector.handleVoteOrReject(Command.SNAPVOTE,
                new SnapshotWireCodec.Frame(Command.SNAPVOTE,
                        SnapshotWireCodec.FRAME_REQUEST, 47L, SNAPSHOT_ID, new byte[9000]));
        assertEquals(SnapshotWireCodec.CODE_OVER_CAP,
                SnapshotWireCodec.SnapRej.decode(overCap.payload()).code());
    }

    @Test
    void weightedStrictSupermajorityThreshold() {
        List<ValidatorModule.Entry> weighted = new ArrayList<>();
        weighted.add(new ValidatorModule.Entry(PAIRS.get(0).publicKey(), BigInteger.valueOf(5)));
        weighted.add(new ValidatorModule.Entry(PAIRS.get(1).publicKey(), BigInteger.ONE));
        weighted.add(new ValidatorModule.Entry(PAIRS.get(2).publicKey(), BigInteger.ONE));
        weighted.add(new ValidatorModule.Entry(PAIRS.get(3).publicKey(), BigInteger.ONE));
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, weighted, expected());
        collector.accept(vote(0));
        // 5 * 3 = 15 is not > 8 * 2 = 16.
        assertTrue(collector.tryAssembleQc().isEmpty());
        SnapshotVoteRejectedException notEnough = assertThrows(
                SnapshotVoteRejectedException.class, collector::requireQc);
        assertEquals(SnapshotWireCodec.CODE_CONFLICT, notEnough.code());
        collector.accept(vote(1));
        // 6 * 3 = 18 > 16.
        assertTrue(collector.tryAssembleQc().isPresent());
        assertTrue(collector.verifyQc(collector.requireQc(), BODY_HASH));
    }

    @Test
    void qcVerificationRejectsWrongSetBitmapAndInsufficientThreshold() {
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, VALIDATORS, expected());
        for (int i : new int[] {0, 1, 2}) {
            collector.accept(vote(i));
        }
        SnapshotVoteCodec.Qc qc = collector.requireQc();
        // Wrong validator set root in the QC.
        byte[] badRoot = qc.validatorSetRoot().clone();
        badRoot[0] ^= 0x01;
        SnapshotVoteCodec.Qc badRootQc = new SnapshotVoteCodec.Qc(qc.version(),
                qc.snapshotCommitment(), qc.checkpointHash(), qc.checkpointChainlength(),
                qc.checkpointEpoch(), badRoot, qc.signatureCount(), qc.signerBitmap(),
                qc.signatures());
        assertFalse(collector.verifyQc(badRootQc, BODY_HASH));

        // Only two signed bits with the matching two signatures: no supermajority.
        byte[] twoBitmap = new byte[] {(byte) 0x03};
        SnapshotVoteCodec.Qc twoVotes = new SnapshotVoteCodec.Qc(qc.version(),
                qc.snapshotCommitment(), qc.checkpointHash(), qc.checkpointChainlength(),
                qc.checkpointEpoch(), qc.validatorSetRoot(), 2, twoBitmap,
                List.of(vote(0).signature(), vote(1).signature()));
        assertFalse(collector.verifyQc(twoVotes, BODY_HASH));

        // Padding bits above N are rejected.
        byte[] padded = new byte[] {(byte) 0x0B, (byte) 0x80};
        SnapshotVoteCodec.Qc paddedQc = new SnapshotVoteCodec.Qc(qc.version(),
                qc.snapshotCommitment(), qc.checkpointHash(), qc.checkpointChainlength(),
                qc.checkpointEpoch(), qc.validatorSetRoot(), qc.signatureCount(), padded,
                qc.signatures());
        assertFalse(collector.verifyQc(paddedQc, BODY_HASH));

        // A different pinned validator set rejects the same QC.
        List<ValidatorModule.Entry> subset = VALIDATORS.subList(0, 3);
        SnapshotVoteCollector otherSet =
                new SnapshotVoteCollector(PROVIDER, subset, expected());
        assertFalse(otherSet.verifyQc(qc, BODY_HASH));
        assertFalse(otherSet.verifyQc(SnapshotVoteCodec.Qc.decode(qc.encode()), BODY_HASH));

        // Wrong commitment binding.
        ExpectedSnapshot wrongCommitment = new ExpectedSnapshot(SNAPSHOT_ID, OTHER_COMMITMENT,
                CHECKPOINT, CL, EPOCH);
        assertFalse(collector.verifyQc(qc, wrongCommitment, BODY_HASH));
        assertFalse(collector.verifyQcBytes(qc.encode(), OTHER_BODY_HASH));
        assertFalse(collector.verifyQcBytes(new byte[] {1, 2, 3}, BODY_HASH));
    }

    @Test
    void pendingVotesAreFilteredOnBind() {
        SnapshotVoteCollector unbound = new SnapshotVoteCollector(PROVIDER, VALIDATORS);
        unbound.accept(vote(0));
        unbound.accept(vote(1));
        unbound.accept(vote(2, OTHER_COMMITMENT, CHECKPOINT, CL, EPOCH));
        assertEquals(3, unbound.acceptedCount());
        assertTrue(unbound.tryAssembleQc().isEmpty());
        unbound.bind(expected());
        assertEquals(2, unbound.acceptedCount());
        assertTrue(unbound.tryAssembleQc().isEmpty());
        unbound.accept(vote(3));
        assertTrue(unbound.tryAssembleQc().isPresent());
    }

    @Test
    void signVoteEnforcesDurableGuardConflictAndRestoredFailClosed() throws Exception {
        Map<String, byte[]> rows = new HashMap<>();
        BlockStoreInterface store = dutyStore(rows);
        ExpectedSnapshot expected = expected();
        SnapshotVoteCollector collector =
                new SnapshotVoteCollector(PROVIDER, VALIDATORS, expected);
        byte[] pub0 = PAIRS.get(0).publicKey();
        byte[] priv0 = PAIRS.get(0).privateKey();

        SnapshotVoteCodec.Vote first = collector.signVote(store, priv0, pub0, expected, false);
        assertNotNull(first);
        assertTrue(SnapshotVoteCodec.verifyVoteSignature(PROVIDER, first));
        assertEquals(1, rows.size());
        SnapshotVoteGuardRecord.Guard stored = SnapshotVoteGuardRecord.Guard.decode(
                rows.get(SnapshotVoteGuardRecord.key(pub0, EPOCH)));
        assertTrue(stored.matches(EPOCH, CHECKPOINT,
                SnapshotVoteCodec.snapshotVoteDigest(COMMITMENT), COMMITMENT));

        // Identical re-sign is idempotent and returns the same digest/message.
        SnapshotVoteCodec.Vote second = collector.signVote(store, priv0, pub0, expected, false);
        assertArrayEquals(first.snapshotCommitment(), second.snapshotCommitment());
        assertArrayEquals(first.checkpointHash(), second.checkpointHash());
        assertEquals(EPOCH, second.checkpointEpoch());
        assertTrue(SnapshotVoteCodec.verifyVoteSignature(PROVIDER, second));

        // A different commitment at the same epoch is refused, guard preserved.
        byte[] guardBefore = rows.get(SnapshotVoteGuardRecord.key(pub0, EPOCH)).clone();
        ExpectedSnapshot conflictingExpected = new ExpectedSnapshot(SNAPSHOT_ID,
                OTHER_COMMITMENT, CHECKPOINT, CL, EPOCH);
        SnapshotVoteRejectedException conflict = assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.signVote(store, priv0, pub0, conflictingExpected, false));
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, conflict.code());
        assertArrayEquals(guardBefore, rows.get(SnapshotVoteGuardRecord.key(pub0, EPOCH)));

        // Restored validator without an out-of-band guard import fails closed.
        SnapshotVoteRejectedException restored = assertThrows(
                SnapshotVoteRejectedException.class,
                () -> collector.signVote(store, priv0, pub0, expected, true));
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, restored.code());

        // A restarted collector over the same durable store sees the guard.
        SnapshotVoteCollector restarted =
                new SnapshotVoteCollector(PROVIDER, VALIDATORS, expected);
        SnapshotVoteCodec.Vote afterRestart =
                restarted.signVote(store, priv0, pub0, expected, false);
        assertTrue(SnapshotVoteCodec.verifyVoteSignature(PROVIDER, afterRestart));
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> restarted.signVote(store, priv0, pub0, conflictingExpected, false)).code());

        // Unknown validator is refused before any guard write.
        PQSignatureProvider.KeyPair outsider = key(88);
        int rowsBefore = rows.size();
        assertEquals(SnapshotWireCodec.CODE_VOTE_CONFLICT, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> restarted.signVote(store, outsider.privateKey(), outsider.publicKey(),
                        expected, false)).code());
        assertEquals(rowsBefore, rows.size());

        // Unreadable guard store fails closed (no signature).
        BlockStoreInterface failing = mock(BlockStoreInterface.class);
        when(failing.getPosState(anyString(), anyString()))
                .thenThrow(new BlockStoreException("store down"));
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, assertThrows(
                SnapshotVoteRejectedException.class,
                () -> restarted.signVote(failing, priv0, pub0, expected, false)).code());
    }

}
