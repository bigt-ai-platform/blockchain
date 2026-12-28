package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.StateCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;

/**
 * R14/A.11 snapshot vote validation, collection and QC assembly against the
 * pinned anchor validator set (C == A) plus the local R25/A.12 signing guard.
 *
 * <p>Votes are off-consensus: there is no new block vote type. A vote is
 * accepted only when it is canonical, signed by a member of the pinned sorted
 * anchor validator set, over the expected {@code snapshotVoteDigest}, and
 * agrees with the verified snapshot commitment and checkpoint fields. A
 * validator may cast exactly one digest per checkpoint epoch: an identical
 * re-send is {@code accepted_duplicate}, a conflicting digest is refused with
 * code 9 and logged and never overwrites the accepted vote. QC assembly uses
 * the canonical R14/A.11 bit order and strict supermajority.</p>
 */
public final class SnapshotVoteCollector {

    private static final Logger log = LoggerFactory.getLogger(SnapshotVoteCollector.class);

    /** The verified snapshot binding from the body/anchor (C == A). */
    public record ExpectedSnapshot(byte[] snapshotId, byte[] snapshotCommitment,
            byte[] checkpointHash, long checkpointChainlength, long checkpointEpoch) {
        public ExpectedSnapshot {
            snapshotId = snapshotId == null ? null : snapshotId.clone();
            snapshotCommitment = snapshotCommitment.clone();
            checkpointHash = checkpointHash.clone();
            if (snapshotCommitment.length != 32 || checkpointHash.length != 32) {
                throw new IllegalArgumentException("commitment/checkpoint hash must be 32 bytes");
            }
        }

        public boolean matchesVote(SnapshotVoteCodec.Vote vote) {
            return Arrays.equals(snapshotCommitment, vote.snapshotCommitment())
                    && Arrays.equals(checkpointHash, vote.checkpointHash())
                    && checkpointChainlength == vote.checkpointChainlength()
                    && checkpointEpoch == vote.checkpointEpoch();
        }
    }

    public enum Status {
        ACCEPTED_NEW,
        ACCEPTED_DUPLICATE
    }

    public record AcceptedVote(Status status, SnapshotVoteCodec.Qc assembledQc) {
    }

    /** Rejected vote carrying the A.11 reject code. */
    public static final class SnapshotVoteRejectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int code;

        public SnapshotVoteRejectedException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int code() {
            return code;
        }
    }

    private record VoteKey(int signerIndex, long checkpointEpoch) {
    }

    private record StoredVote(byte[] checkpointHash, byte[] snapshotCommitment,
            byte[] snapshotVoteDigest, SnapshotVoteCodec.Vote vote) {
        StoredVote {
            checkpointHash = checkpointHash.clone();
            snapshotCommitment = snapshotCommitment.clone();
            snapshotVoteDigest = snapshotVoteDigest.clone();
        }

        boolean sameDigest(SnapshotVoteCodec.Vote other, byte[] digest) {
            return Arrays.equals(checkpointHash, other.checkpointHash())
                    && Arrays.equals(snapshotCommitment, other.snapshotCommitment())
                    && Arrays.equals(snapshotVoteDigest, digest);
        }
    }

    private final PQSignatureProvider provider;
    private final List<ValidatorModule.Entry> sortedValidators;
    private final Map<Integer, BigInteger> weightsByIndex;
    private final BigInteger totalWeight;
    private volatile ExpectedSnapshot expected;
    private volatile SnapshotLiveReadiness readiness;
    private final Map<VoteKey, StoredVote> accepted = new LinkedHashMap<>();

    public SnapshotVoteCollector(PQSignatureProvider provider,
            List<ValidatorModule.Entry> sortedValidators) {
        this(provider, sortedValidators, null);
    }

    public SnapshotVoteCollector(PQSignatureProvider provider,
            List<ValidatorModule.Entry> sortedValidators, ExpectedSnapshot expected) {
        if (provider == null) {
            throw new IllegalArgumentException("signature provider is required");
        }
        ValidatorModule.requireSorted(sortedValidators);
        this.provider = provider;
        this.sortedValidators = List.copyOf(sortedValidators);
        Map<Integer, BigInteger> weights = new HashMap<>();
        BigInteger total = BigInteger.ZERO;
        for (int i = 0; i < this.sortedValidators.size(); i++) {
            BigInteger w = this.sortedValidators.get(i).weight();
            weights.put(i, w);
            total = total.add(w);
        }
        this.weightsByIndex = Map.copyOf(weights);
        this.totalWeight = total;
        this.expected = expected;
    }

    public ExpectedSnapshot expected() {
        return expected;
    }

    /** Optional live readiness gate; signing is refused while not ready. */
    public void setReadiness(SnapshotLiveReadiness readiness) {
        this.readiness = readiness;
    }

    public SnapshotLiveReadiness readiness() {
        return readiness;
    }

    /**
     * Binds the collector to a verified snapshot. Pending unbound votes that
     * do not match the verified binding are discarded; the rest are kept if
     * conflict-free.
     */
    public synchronized void bind(ExpectedSnapshot expected) {
        if (expected == null) {
            throw new IllegalArgumentException("expected snapshot binding is required");
        }
        Map<VoteKey, StoredVote> kept = new LinkedHashMap<>();
        for (Map.Entry<VoteKey, StoredVote> e : accepted.entrySet()) {
            StoredVote stored = e.getValue();
            if (expected.matchesVote(stored.vote)) {
                kept.put(e.getKey(), stored);
            }
        }
        accepted.clear();
        accepted.putAll(kept);
        this.expected = expected;
    }

    /** Parses and accepts one canonical vote. */
    public synchronized AcceptedVote accept(SnapshotVoteCodec.Vote vote) {
        if (vote == null) {
            throw reject(SnapshotWireCodec.CODE_MALFORMED, "missing snapshot vote");
        }
        if (vote.version() != SnapshotVoteCodec.VOTE_VERSION) {
            throw reject(SnapshotWireCodec.CODE_VERSION, "unsupported snapshot vote version "
                    + vote.version());
        }
        if (vote.validatorPubkey() == null
                || vote.validatorPubkey().length != ValidatorModule.PUBKEY_BYTES
                || vote.signature() == null
                || vote.signature().length != SnapshotVoteCodec.SIGNATURE_BYTES) {
            throw reject(SnapshotWireCodec.CODE_MALFORMED, "malformed snapshot vote fields");
        }
        ExpectedSnapshot binding = this.expected;
        int signerIndex = indexOf(vote.validatorPubkey());
        if (signerIndex < 0) {
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                    "snapshot vote signer is not in the pinned anchor validator set");
        }
        byte[] digest = SnapshotVoteCodec.snapshotVoteDigest(vote.snapshotCommitment());
        if (!provider.verify(PQConstants.ALG_ML_DSA_87, vote.validatorPubkey(), digest,
                vote.signature())) {
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                    "snapshot vote signature is invalid");
        }
        VoteKey key = new VoteKey(signerIndex, vote.checkpointEpoch());
        StoredVote existing = accepted.get(key);
        if (existing != null) {
            if (existing.sameDigest(vote, digest)) {
                if (binding != null && !binding.matchesVote(vote)) {
                    throw reject(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                            "snapshot vote checkpoint/commitment does not match the verified snapshot");
                }
                return new AcceptedVote(Status.ACCEPTED_DUPLICATE, null);
            }
            log.warn("snapshot vote equivocation refused for signer index {} epoch {}",
                    signerIndex, vote.checkpointEpoch());
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                    "conflicting snapshot vote digest for signer index " + signerIndex
                            + " at epoch " + vote.checkpointEpoch());
        }
        if (binding != null && !binding.matchesVote(vote)) {
            throw reject(SnapshotWireCodec.CODE_PROOF_MISMATCH,
                    "snapshot vote checkpoint/commitment does not match the verified snapshot");
        }
        accepted.put(key, new StoredVote(vote.checkpointHash().clone(),
                vote.snapshotCommitment().clone(), digest.clone(), vote));
        Optional<SnapshotVoteCodec.Qc> qc = tryAssembleQc();
        return new AcceptedVote(Status.ACCEPTED_NEW, qc.orElse(null));
    }

    /**
     * Handles a framed {@code snapvote} request and returns the response
     * frame carrying {@code SnapVoteStatus}; throws the A.11 reject code on a
     * bad vote.
     */
    public SnapshotWireCodec.Frame handleVoteFrame(Command command,
            SnapshotWireCodec.Frame request) {
        if (command != Command.SNAPVOTE) {
            throw reject(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                    "vote collector only handles snapvote frames");
        }
        if (request == null || request.frameKind() != SnapshotWireCodec.FRAME_REQUEST) {
            throw reject(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                    "snapvote must be a request frame");
        }
        int cap = SnapshotWireCodec.maxPayloadBytes(Command.SNAPVOTE,
                SnapshotWireCodec.FRAME_REQUEST);
        if (request.payload().length > cap) {
            throw reject(SnapshotWireCodec.CODE_OVER_CAP, "snapvote payload exceeds cap " + cap);
        }
        ExpectedSnapshot binding = this.expected;
        if (binding != null && binding.snapshotId() != null
                && !Arrays.equals(binding.snapshotId(), request.snapshotId())) {
            throw reject(SnapshotWireCodec.CODE_SNAPSHOT_ID,
                    "snapvote frame snapshotId does not match the verified snapshot");
        }
        SnapshotVoteCodec.Vote vote;
        try {
            vote = SnapshotVoteCodec.Vote.decode(request.payload());
        } catch (RuntimeException e) {
            throw reject(SnapshotWireCodec.CODE_MALFORMED, "malformed snapshot vote: "
                    + e.getMessage());
        }
        if (vote.version() != SnapshotWireCodec.VERSION) {
            throw reject(SnapshotWireCodec.CODE_VERSION,
                    "snapshot vote version must equal the frame version");
        }
        AcceptedVote result = accept(vote);
        int status = result.status() == Status.ACCEPTED_NEW
                ? SnapshotWireCodec.SnapVoteStatus.ACCEPTED_NEW
                : SnapshotWireCodec.SnapVoteStatus.ACCEPTED_DUPLICATE;
        byte[] payload = new SnapshotWireCodec.SnapVoteStatus(status).encode();
        return new SnapshotWireCodec.Frame(Command.SNAPVOTE, SnapshotWireCodec.FRAME_RESPONSE,
                request.requestId(), request.snapshotId(), payload);
    }

    /** Handles a framed vote request and turns rejections into {@code snaprej}. */
    public SnapshotWireCodec.Frame handleVoteOrReject(Command command,
            SnapshotWireCodec.Frame request) {
        try {
            return handleVoteFrame(command, request);
        } catch (SnapshotVoteRejectedException e) {
            long requestId = request == null || request.requestId() == 0
                    ? 1L : request.requestId();
            byte[] snapshotId = request == null ? new byte[32] : request.snapshotId();
            return SnapshotServingSource.rejectFrame(requestId, snapshotId, e.code(),
                    e.getMessage());
        }
    }

    /**
     * Attempts to assemble a canonical QC when the collected votes reach the
     * strict supermajority {@code signedWeight * 3 > totalWeight * 2}.
     */
    public synchronized Optional<SnapshotVoteCodec.Qc> tryAssembleQc() {
        ExpectedSnapshot binding = this.expected;
        if (binding == null) {
            return Optional.empty();
        }
        List<SnapshotVoteCodec.Vote> votes = matchingVotes(binding);
        BigInteger signedWeight = BigInteger.ZERO;
        for (SnapshotVoteCodec.Vote vote : votes) {
            int index = indexOf(vote.validatorPubkey());
            if (index >= 0) {
                signedWeight = signedWeight.add(weightsByIndex.get(index));
            }
        }
        if (signedWeight.multiply(BigInteger.valueOf(3))
                .compareTo(totalWeight.multiply(BigInteger.TWO)) <= 0) {
            return Optional.empty();
        }
        try {
            SnapshotVoteCodec.Qc qc = SnapshotVoteCodec.assemble(provider, sortedValidators,
                    votes, binding.snapshotCommitment(), binding.checkpointHash(),
                    binding.checkpointChainlength(), binding.checkpointEpoch());
            return Optional.of(qc);
        } catch (RuntimeException e) {
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                    "snapshot QC assembly failed: " + e.getMessage());
        }
    }

    /** Requires a strict-supermajority QC over the bound snapshot. */
    public SnapshotVoteCodec.Qc requireQc() {
        return tryAssembleQc().orElseThrow(() -> reject(SnapshotWireCodec.CODE_CONFLICT,
                "snapshot votes have not reached a strict supermajority"));
    }

    /** Verifies a QC against the pinned anchor validator set and snapshot body hash. */
    public boolean verifyQc(SnapshotVoteCodec.Qc qc, byte[] snapshotBodyHash) {
        ExpectedSnapshot binding = this.expected;
        if (binding == null || qc == null || snapshotBodyHash == null) {
            return false;
        }
        try {
            if (!Arrays.equals(binding.snapshotCommitment(),
                    SnapshotVoteCodec.snapshotCommitment(snapshotBodyHash))) {
                return false;
            }
            if (!Arrays.equals(qc.snapshotCommitment(), binding.snapshotCommitment())) {
                return false;
            }
            return SnapshotVoteCodec.verify(provider, qc, snapshotBodyHash, sortedValidators,
                    binding.checkpointHash(), binding.checkpointChainlength(),
                    binding.checkpointEpoch());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Decodes and verifies a raw QC payload against the pinned anchor set. */
    public boolean verifyQcBytes(byte[] qcBytes, byte[] snapshotBodyHash) {
        if (qcBytes == null || qcBytes.length == 0
                || qcBytes.length > SnapshotConstants.MAX_QC_BYTES) {
            return false;
        }
        try {
            return verifyQc(SnapshotVoteCodec.Qc.decode(qcBytes), snapshotBodyHash);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Verifies a QC against an explicit verified snapshot binding and body hash. */
    public boolean verifyQc(SnapshotVoteCodec.Qc qc, ExpectedSnapshot binding,
            byte[] snapshotBodyHash) {
        if (binding == null || qc == null || snapshotBodyHash == null) {
            return false;
        }
        try {
            if (!Arrays.equals(binding.snapshotCommitment(),
                    SnapshotVoteCodec.snapshotCommitment(snapshotBodyHash))
                    || !Arrays.equals(qc.snapshotCommitment(), binding.snapshotCommitment())) {
                return false;
            }
            return SnapshotVoteCodec.verify(provider, qc, snapshotBodyHash, sortedValidators,
                    binding.checkpointHash(), binding.checkpointChainlength(),
                    binding.checkpointEpoch());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Produces a locally signed snapshot vote after atomically claiming the
     * durable R25/A.12 guard. A conflicting digest or a restored validator
     * without an out-of-band guard acknowledgement refuses (no signature is
     * returned).
     */
    public SnapshotVoteCodec.Vote signVote(BlockStoreInterface store, byte[] validatorPrivateKey,
            byte[] validatorPubkey, ExpectedSnapshot expected, boolean restoredValidator) {
        if (expected == null) {
            throw reject(SnapshotWireCodec.CODE_MALFORMED, "expected snapshot binding is required");
        }
        if (validatorPrivateKey == null || validatorPubkey == null
                || validatorPubkey.length != ValidatorModule.PUBKEY_BYTES) {
            throw reject(SnapshotWireCodec.CODE_MALFORMED, "invalid validator signing key");
        }
        if (indexOf(validatorPubkey) < 0) {
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                    "validator is not in the pinned anchor validator set");
        }
        if (this.expected != null && !sameBinding(this.expected, expected)) {
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT,
                    "expected snapshot binding differs from the collector binding");
        }
        SnapshotLiveReadiness gate = this.readiness;
        if (gate != null) {
            String reason = gate.notReadyReason(SnapshotLiveReadiness.Operation.SIGNING);
            if (reason != null) {
                throw reject(SnapshotWireCodec.CODE_UNAVAILABLE,
                        "snapshot vote signing refused: " + reason);
            }
        }
        try {
            SnapshotVoteGuard.claim(store, validatorPubkey, expected.checkpointEpoch(),
                    expected.checkpointHash(), expected.snapshotCommitment(), restoredValidator);
        } catch (SnapshotVoteGuard.GuardConflictException e) {
            log.warn("local snapshot vote signing refused: {}", e.getMessage());
            throw reject(SnapshotWireCodec.CODE_VOTE_CONFLICT, e.getMessage());
        } catch (SnapshotVoteGuard.RestoredValidatorException e) {
            throw reject(SnapshotWireCodec.CODE_UNAVAILABLE, e.getMessage());
        } catch (TransientCheckException e) {
            throw reject(SnapshotWireCodec.CODE_UNAVAILABLE, e.getMessage());
        } catch (BlockStoreException e) {
            throw reject(SnapshotWireCodec.CODE_UNAVAILABLE, e.getMessage());
        }
        byte[] signature = provider.sign(PQConstants.ALG_ML_DSA_87, validatorPrivateKey,
                SnapshotVoteCodec.snapshotVoteDigest(expected.snapshotCommitment()));
        return new SnapshotVoteCodec.Vote(SnapshotVoteCodec.VOTE_VERSION,
                expected.snapshotCommitment(), expected.checkpointHash(),
                expected.checkpointChainlength(), expected.checkpointEpoch(), validatorPubkey,
                signature);
    }

    public synchronized int acceptedCount() {
        return accepted.size();
    }

    public List<ValidatorModule.Entry> validators() {
        return sortedValidators;
    }

    private List<SnapshotVoteCodec.Vote> matchingVotes(ExpectedSnapshot binding) {
        List<SnapshotVoteCodec.Vote> votes = new ArrayList<>();
        for (StoredVote stored : accepted.values()) {
            if (binding.matchesVote(stored.vote)) {
                votes.add(stored.vote);
            }
        }
        return votes;
    }

    private int indexOf(byte[] pubkey) {
        int lo = 0;
        int hi = sortedValidators.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = StateCodec.compareUnsigned(sortedValidators.get(mid).pubkey(), pubkey);
            if (cmp == 0) {
                return mid;
            }
            if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return -1;
    }

    private static boolean sameBinding(ExpectedSnapshot a, ExpectedSnapshot b) {
        return Arrays.equals(a.snapshotCommitment(), b.snapshotCommitment())
                && Arrays.equals(a.checkpointHash(), b.checkpointHash())
                && a.checkpointChainlength() == b.checkpointChainlength()
                && a.checkpointEpoch() == b.checkpointEpoch();
    }

    private static SnapshotVoteRejectedException reject(int code, String message) {
        return new SnapshotVoteRejectedException(code, message);
    }
}
