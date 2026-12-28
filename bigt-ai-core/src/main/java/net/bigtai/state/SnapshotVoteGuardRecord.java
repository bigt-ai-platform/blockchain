package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * R25/A.12 durable snapshot-vote guard record for the Node-local {@code duty}
 * service key {@code snapshot_vote_<sha256(pubkey)>_<epoch>}.
 */
public final class SnapshotVoteGuardRecord {

    public static final int VERSION = 1;
    public static final String KEY_PREFIX = "snapshot_vote_";

    private SnapshotVoteGuardRecord() {
    }

    public record Guard(int version, long checkpointEpoch, byte[] checkpointHash,
            byte[] snapshotVoteDigest, byte[] snapshotCommitment) {
        public Guard {
            checkpointHash = checkpointHash.clone();
            snapshotVoteDigest = snapshotVoteDigest.clone();
            snapshotCommitment = snapshotCommitment.clone();
        }

        public byte[] encode() {
            return new StateCodec.Writer().u16(version).i64(checkpointEpoch)
                    .raw(checkpointHash).raw(snapshotVoteDigest).raw(snapshotCommitment)
                    .toBytes();
        }

        public static Guard decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            if (version != VERSION) {
                throw new StateCodec.MalformedEncodingException("unsupported snapshot vote guard version "
                        + version);
            }
            Guard guard = new Guard(version, r.i64(), r.raw(32), r.raw(32), r.raw(32));
            r.requireFinished();
            return guard;
        }

        /** Identical idempotent re-sign for the same checkpoint (R25). */
        public boolean matches(long epoch, byte[] checkpointHash, byte[] voteDigest,
                byte[] commitment) {
            return checkpointEpoch == epoch
                    && java.util.Arrays.equals(this.checkpointHash, checkpointHash)
                    && java.util.Arrays.equals(this.snapshotVoteDigest, voteDigest)
                    && java.util.Arrays.equals(this.snapshotCommitment, commitment);
        }
    }

    /** Duty service key for one validator pubkey and checkpoint epoch. */
    public static String key(byte[] validatorPubkey, long checkpointEpoch) {
        byte[] hash = StateCodec.sha256(validatorPubkey);
        return KEY_PREFIX + HexFormat.of().formatHex(hash) + "_" + checkpointEpoch;
    }

    /** Key prefix for all guards of one validator (never time-pruned while active). */
    public static String keyPrefix(byte[] validatorPubkey) {
        return KEY_PREFIX + HexFormat.of().formatHex(StateCodec.sha256(validatorPubkey)) + "_";
    }

    /** Public key hash identity used in logs/metrics. */
    public static String pubkeyIdentity(byte[] validatorPubkey) {
        return HexFormat.of().formatHex(StateCodec.sha256(validatorPubkey));
    }

    public static Guard create(long checkpointEpoch, byte[] checkpointHash, byte[] voteDigest,
            byte[] snapshotCommitment) {
        return new Guard(VERSION, checkpointEpoch, checkpointHash, voteDigest,
                snapshotCommitment);
    }

    /** Ensures a key string round-trips ASCII/UTF-8 safely. */
    public static byte[] keyBytes(String key) {
        return key.getBytes(StandardCharsets.UTF_8);
    }
}
