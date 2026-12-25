package net.bigtai.bridge.lightclient;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.StakeRecord;

/**
 * Canonical weighted validator snapshot used by the decentralized bridge
 * light client. Entries are sorted by public key so two nodes derive the same
 * snapshot hash regardless of collection order.
 */
public final class ValidatorSetSnapshot {

    /** H2: same consensus maximum as {@link BridgeValidatorSetCommitment#MAX_VALIDATORS}. */
    public static final int MAX_VALIDATORS = BridgeValidatorSetCommitment.MAX_VALIDATORS;
    private static final byte[] DOMAIN =
            "bigtai/validator-set/v1".getBytes(StandardCharsets.US_ASCII);

    public static final class Validator {
        private final byte[] pubkey;
        private final BigInteger weight;

        public Validator(byte[] pubkey, BigInteger weight) {
            if (pubkey == null || pubkey.length == 0) {
                throw new IllegalArgumentException("validator pubkey is required");
            }
            if (weight == null || weight.signum() <= 0) {
                throw new IllegalArgumentException("validator weight must be positive");
            }
            this.pubkey = pubkey.clone();
            this.weight = weight;
        }

        public byte[] getPubkey() {
            return pubkey.clone();
        }

        public BigInteger getWeight() {
            return weight;
        }

        public String getPubkeyHex() {
            return Utils.HEX.encode(pubkey);
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Validator)) {
                return false;
            }
            Validator that = (Validator) other;
            return java.util.Arrays.equals(pubkey, that.pubkey) && weight.equals(that.weight);
        }

        @Override
        public int hashCode() {
            return 31 * java.util.Arrays.hashCode(pubkey) + weight.hashCode();
        }
    }

    private final List<Validator> validators;
    private final BigInteger totalWeight;
    private final Sha256Hash hash;

    private ValidatorSetSnapshot(List<Validator> sorted) {
        this.validators = Collections.unmodifiableList(new ArrayList<>(sorted));
        BigInteger total = BigInteger.ZERO;
        for (Validator v : sorted) {
            total = total.add(v.weight);
        }
        this.totalWeight = total;
        this.hash = computeHash(sorted);
    }

    public static ValidatorSetSnapshot of(Collection<Validator> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("validator set must not be empty");
        }
        if (entries.size() > MAX_VALIDATORS) {
            throw new IllegalArgumentException("too many validators: " + entries.size());
        }
        List<Validator> sorted = new ArrayList<>(entries.size());
        Set<String> seen = new HashSet<>();
        for (Validator v : entries) {
            if (v == null) {
                throw new IllegalArgumentException("null validator entry");
            }
            if (!seen.add(v.getPubkeyHex())) {
                throw new IllegalArgumentException("duplicate validator pubkey: " + v.getPubkeyHex());
            }
            sorted.add(v);
        }
        sorted.sort(Comparator
                .comparing((Validator v) -> v.getPubkeyHex()));
        return new ValidatorSetSnapshot(sorted);
    }

    public static ValidatorSetSnapshot fromStakeRecords(Collection<StakeRecord> records) {
        List<Validator> entries = new ArrayList<>();
        for (BridgeValidatorSetCommitment.Entry entry
                : BridgeValidatorSetCommitment.fromStakeRecords(records)) {
            entries.add(new Validator(entry.getPubkey(), entry.getWeight()));
        }
        return of(entries);
    }

    public List<Validator> getValidators() {
        return validators;
    }

    public BigInteger getTotalWeight() {
        return totalWeight;
    }

    public Sha256Hash getHash() {
        return hash;
    }

    public Validator find(byte[] pubkey) {
        if (pubkey == null) {
            return null;
        }
        String target = Utils.HEX.encode(pubkey);
        for (Validator v : validators) {
            if (v.getPubkeyHex().equals(target)) {
                return v;
            }
        }
        return null;
    }

    /** Strict supermajority: 3 * signedWeight > 2 * totalWeight. */
    public boolean hasSupermajority(BigInteger signedWeight) {
        if (signedWeight == null || signedWeight.signum() < 0 || totalWeight.signum() <= 0) {
            return false;
        }
        return signedWeight.multiply(BigInteger.valueOf(3))
                .compareTo(totalWeight.multiply(BigInteger.valueOf(2))) > 0;
    }

    public byte[] toByteArray() {
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        for (Validator v : validators) {
            entries.add(new BridgeValidatorSetCommitment.Entry(v.pubkey, v.weight));
        }
        return BridgeValidatorSetCommitment.encode(entries);
    }

    public static ValidatorSetSnapshot parse(byte[] data) throws IOException {
        if (data == null) {
            throw new IOException("missing validator set");
        }
        DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(data));
        byte[] domain = new byte[DOMAIN.length];
        in.readFully(domain);
        if (!java.util.Arrays.equals(domain, DOMAIN)) {
            throw new IOException("unsupported validator set domain");
        }
        int count = in.readInt();
        if (count <= 0 || count > MAX_VALIDATORS) {
            throw new IOException("invalid validator count: " + count);
        }
        List<Validator> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int keyLen = in.readInt();
            if (keyLen <= 0 || keyLen > 64 * 1024) {
                throw new IOException("invalid validator pubkey length: " + keyLen);
            }
            byte[] pubkey = new byte[keyLen];
            in.readFully(pubkey);
            int weightLen = in.readInt();
            if (weightLen <= 0 || weightLen > 1024) {
                throw new IOException("invalid validator weight length: " + weightLen);
            }
            byte[] weightBytes = new byte[weightLen];
            in.readFully(weightBytes);
            entries.add(new Validator(pubkey, new BigInteger(weightBytes)));
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in validator set");
        }
        ValidatorSetSnapshot parsed = of(entries);
        if (!java.util.Arrays.equals(parsed.toByteArray(), data)) {
            throw new IOException("validator set is not canonically encoded");
        }
        return parsed;
    }

    private static Sha256Hash computeHash(List<Validator> sorted) {
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        for (Validator v : sorted) {
            entries.add(new BridgeValidatorSetCommitment.Entry(v.pubkey, v.weight));
        }
        return BridgeValidatorSetCommitment.hash(entries);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ValidatorSetSnapshot && hash.equals(((ValidatorSetSnapshot) other).hash)
                && validators.equals(((ValidatorSetSnapshot) other).validators);
    }

    @Override
    public int hashCode() {
        return Objects.hash(validators, hash);
    }
}
