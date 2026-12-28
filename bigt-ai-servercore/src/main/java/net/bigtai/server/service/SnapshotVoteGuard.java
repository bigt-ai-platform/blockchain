package net.bigtai.server.service;

import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotVoteGuardRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * R25/A.12 durable snapshot-vote guard in the Node-local {@code duty}
 * service. Before a validator returns a snapshot-vote signature it must claim
 * the guard for {@code (pubkey, checkpointEpoch)}:
 *
 * <ul>
 *   <li>absent: write the exact record then sign;</li>
 *   <li>existing with identical checkpoint hash, digest and commitment:
 *       idempotent (same digest);</li>
 *   <li>existing with any differing field: refuse the signature and log
 *       equivocation evidence;</li>
 *   <li>unreadable/corrupt guard store: fail closed (no signature).</li>
 * </ul>
 *
 * The guard is never carried in a snapshot/root and is reset on snapshot
 * import; a restored validator refuses epochs at/below the imported floor
 * checkpoint epoch until an explicit out-of-band guard import/acknowledgement.
 */
public final class SnapshotVoteGuard {

    private static final Logger log = LoggerFactory.getLogger(SnapshotVoteGuard.class);

    public static final String SERVICE = "duty";
    private static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();

    private SnapshotVoteGuard() {
    }

    /** Result of a successful claim. */
    public enum Claim {
        /** First claim for this validator and checkpoint epoch. */
        NEW,
        /** Idempotent re-sign of the identical digest. */
        IDENTICAL
    }

    /** A conflicting existing guard: signing must be refused (never overwrite). */
    public static final class GuardConflictException extends Exception {
        private static final long serialVersionUID = 1L;

        public GuardConflictException(String message) {
            super(message);
        }
    }

    /**
     * A restored validator may not sign snapshot votes for epochs at or below
     * its imported floor epoch until an operator imports/acknowledges its
     * per-validator guard out of band (R25).
     */
    public static final class RestoredValidatorException extends Exception {
        private static final long serialVersionUID = 1L;

        public RestoredValidatorException(String message) {
            super(message);
        }
    }

    /**
     * Claims the durable guard for one validator and checkpoint epoch. Throws
     * {@link TransientCheckException} when the guard store is unreadable or
     * corrupt (caller must not sign), and {@link GuardConflictException} on a
     * conflicting digest (caller must refuse and log equivocation).
     */
    public static Claim claim(BlockStoreInterface store, byte[] validatorPubkey, long checkpointEpoch,
            byte[] checkpointHash, byte[] snapshotCommitment, boolean restoredValidator)
            throws BlockStoreException, GuardConflictException, RestoredValidatorException {
        if (store == null) {
            throw new TransientCheckException("snapshot vote guard store is unavailable");
        }
        if (validatorPubkey == null || validatorPubkey.length != 2592) {
            throw new TransientCheckException("snapshot vote guard requires a 2592-byte validator key");
        }
        if (checkpointHash == null || checkpointHash.length != 32
                || snapshotCommitment == null || snapshotCommitment.length != 32) {
            throw new TransientCheckException("snapshot vote guard requires 32-byte checkpoint/commitment");
        }
        if (restoredValidator) {
            throw new RestoredValidatorException(
                    "restored validator has no imported snapshot-vote guard for epoch " + checkpointEpoch
                            + " (operator acknowledgement required)");
        }
        byte[] digest = SnapshotVoteCodec.snapshotVoteDigest(snapshotCommitment);
        String key = SnapshotVoteGuardRecord.key(validatorPubkey, checkpointEpoch);
        Object lock = LOCKS.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            byte[] raw;
            try {
                raw = store.getPosState(SERVICE, key);
            } catch (UnsupportedOperationException e) {
                throw new TransientCheckException("snapshot vote guard store is unsupported", e);
            } catch (Exception e) {
                throw new TransientCheckException("snapshot vote guard read failed at epoch "
                        + checkpointEpoch, e);
            }
            SnapshotVoteGuardRecord.Guard candidate = SnapshotVoteGuardRecord.create(checkpointEpoch,
                    checkpointHash, digest, snapshotCommitment);
            if (raw == null) {
                try {
                    store.savePosState(SERVICE, key, candidate.encode());
                } catch (Exception e) {
                    throw new TransientCheckException("snapshot vote guard write failed at epoch "
                            + checkpointEpoch, e);
                }
                return Claim.NEW;
            }
            SnapshotVoteGuardRecord.Guard existing;
            try {
                existing = SnapshotVoteGuardRecord.Guard.decode(raw);
            } catch (RuntimeException e) {
                throw new TransientCheckException("snapshot vote guard is corrupt at epoch "
                        + checkpointEpoch, e);
            }
            if (existing.matches(checkpointEpoch, checkpointHash, digest, snapshotCommitment)) {
                return Claim.IDENTICAL;
            }
            String identity = SnapshotVoteGuardRecord.pubkeyIdentity(validatorPubkey);
            log.warn("snapshot vote equivocation refused for validator {} epoch {}: existing "
                    + "checkpoint {} differs from requested checkpoint {}",
                    identity, checkpointEpoch, hex(existing.checkpointHash()),
                    hex(checkpointHash));
            throw new GuardConflictException("conflicting snapshot vote digest for validator "
                    + identity + " at checkpoint epoch " + checkpointEpoch);
        }
    }

    private static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes, 0, Math.min(8, bytes.length));
    }
}
