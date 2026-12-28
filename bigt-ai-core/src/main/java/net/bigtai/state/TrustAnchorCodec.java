package net.bigtai.state;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * R2/R3 pinned trust anchor: an operator-trusted finalized checkpoint plus its
 * pinned sorted validator set. The anchor is never derived from a snapshot or
 * from peers, carries no embedded finality certificate in Phase 3c and must
 * satisfy {@code C == A} for every snapshot import.
 */
public final class TrustAnchorCodec {

    public static final int VERSION = 1;

    private TrustAnchorCodec() {
    }

    public record Validator(byte[] pubkey, BigInteger weight, long activationIndex) {
        public Validator {
            pubkey = pubkey.clone();
        }
    }

    public record TrustAnchor(int version, int schemaVersion, int ruleVersion, String chainId,
            long eraId, byte[] genesisHash, byte[] parametersDigest, byte[] checkpointHash,
            long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
            byte[] validatorSetRoot, List<Validator> validatorSet) {

        public TrustAnchor {
            genesisHash = genesisHash.clone();
            parametersDigest = parametersDigest.clone();
            checkpointHash = checkpointHash.clone();
            validatorSetRoot = validatorSetRoot.clone();
            List<Validator> copy = new ArrayList<>(validatorSet.size());
            for (Validator v : validatorSet) {
                copy.add(new Validator(v.pubkey(), v.weight(), v.activationIndex()));
            }
            validatorSet = List.copyOf(copy);
        }

        public byte[] encode() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.u16(version).u32(schemaVersion).u32(ruleVersion).str(chainId).u64(eraId)
                    .raw(genesisHash).raw(parametersDigest).raw(checkpointHash)
                    .i64(checkpointChainlength).i64(checkpointSlot).i64(checkpointEpoch)
                    .raw(validatorSetRoot).u32(validatorSet.size());
            for (Validator v : validatorSet) {
                w.raw(v.pubkey()).bigInt(v.weight()).u64(v.activationIndex());
            }
            return w.toBytes();
        }

        public static TrustAnchor decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            int schemaVersion = (int) r.u32();
            int ruleVersion = (int) r.u32();
            String chainId = r.str();
            long eraId = r.u64();
            byte[] genesisHash = r.raw(32);
            byte[] parametersDigest = r.raw(32);
            byte[] checkpointHash = r.raw(32);
            long cl = r.i64();
            long slot = r.i64();
            long epoch = r.i64();
            byte[] validatorSetRoot = r.raw(32);
            long count = r.u32();
            if (count > ValidatorModule.MAX_ACTIVE_VALIDATORS) {
                throw new StateCodec.MalformedEncodingException("anchor validator count out of range "
                        + count);
            }
            List<Validator> validators = new ArrayList<>((int) count);
            for (long i = 0; i < count; i++) {
                byte[] pubkey = r.raw(ValidatorModule.PUBKEY_BYTES);
                BigInteger weight = r.bigInt();
                long index = r.u64();
                validators.add(new Validator(pubkey, weight, index));
            }
            r.requireFinished();
            return new TrustAnchor(version, schemaVersion, ruleVersion, chainId, eraId,
                    genesisHash, parametersDigest, checkpointHash, cl, slot, epoch,
                    validatorSetRoot, validators);
        }
    }

    /** Validation result: invalid anchors refuse snapshot sync and fall back to full sync. */
    public static final class AnchorValidationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public AnchorValidationException(String message) {
            super(message);
        }
    }

    /**
     * Validates an anchor (R3): version/schema/rule identity, validator set
     * ordering/duplicates/weight/index rules, recomputed {@code validatorSetRoot}
     * equality and the freshness formula.
     */
    public static void validate(TrustAnchor anchor, int expectedRuleVersion, String chainId,
            long eraId, byte[] genesisHash, byte[] parametersDigest, long currentSlot) {
        if (anchor.version() != VERSION) {
            throw new AnchorValidationException("unsupported anchor version " + anchor.version());
        }
        if (anchor.ruleVersion() != expectedRuleVersion) {
            throw new AnchorValidationException("anchor ruleVersion mismatch");
        }
        if (!anchor.chainId().equals(chainId)
                || anchor.eraId() != eraId
                || !Arrays.equals(anchor.genesisHash(), genesisHash)
                || !Arrays.equals(anchor.parametersDigest(), parametersDigest)) {
            throw new AnchorValidationException("anchor chain/era/genesis/parameters mismatch");
        }
        List<ValidatorModule.Entry> entries = new ArrayList<>(anchor.validatorSet().size());
        for (int i = 0; i < anchor.validatorSet().size(); i++) {
            Validator v = anchor.validatorSet().get(i);
            if (v.activationIndex() != i) {
                throw new AnchorValidationException("anchor activationIndex must equal sorted index "
                        + i);
            }
            entries.add(new ValidatorModule.Entry(v.pubkey(), v.weight()));
        }
        ValidatorModule.requireSorted(entries);
        byte[] recomputed = ValidatorModule.root(entries);
        if (!Arrays.equals(recomputed, anchor.validatorSetRoot())) {
            throw new AnchorValidationException("anchor validatorSetRoot does not match its validator set");
        }
        long delta = currentSlot - anchor.checkpointSlot();
        if (delta < 0 || delta > SnapshotConstants.WITHDRAWAL_DELAY_SLOTS) {
            throw new AnchorValidationException("anchor checkpointSlot is stale or ahead of the clock");
        }
    }

    /**
     * R3 anchor-to-snapshot binding: Phase 3c accepts only {@code C == A} and
     * requires exact equality of every identity field.
     */
    public static void requireSnapshotAtAnchor(TrustAnchor anchor, int snapshotSchemaVersion,
            int snapshotRuleVersion, String chainId, long eraId, byte[] genesisHash,
            byte[] parametersDigest, byte[] checkpointHash, long checkpointChainlength,
            long checkpointSlot, long checkpointEpoch, byte[] validatorSetRoot) {
        if (anchor.schemaVersion() != snapshotSchemaVersion
                || anchor.ruleVersion() != snapshotRuleVersion
                || !anchor.chainId().equals(chainId)
                || anchor.eraId() != eraId
                || !Arrays.equals(anchor.genesisHash(), genesisHash)
                || !Arrays.equals(anchor.parametersDigest(), parametersDigest)
                || !Arrays.equals(anchor.checkpointHash(), checkpointHash)
                || anchor.checkpointChainlength() != checkpointChainlength
                || anchor.checkpointSlot() != checkpointSlot
                || anchor.checkpointEpoch() != checkpointEpoch
                || !Arrays.equals(anchor.validatorSetRoot(), validatorSetRoot)) {
            throw new AnchorValidationException("snapshot checkpoint C is not the pinned anchor A");
        }
    }
}
