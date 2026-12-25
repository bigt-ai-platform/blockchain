package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Canonical encoding shared by consensus commitments and the bridge light
 * client. A validator set is a sorted list of distinct public keys with
 * positive stake weights; the encoded bytes are the preimage of both the
 * on-chain commitment and the light-client snapshot hash.
 */
public final class BridgeValidatorSetCommitment {

    public static final byte[] DOMAIN =
            "bigtai/validator-set/v1".getBytes(StandardCharsets.US_ASCII);
    /**
     * H2 (2026-12-25 review): ONE shared consensus maximum for every validator
     * set that can be committed, snapshotted or certified. A rotating bridge
     * certificate for 64 validators already fits the 380 KiB proof budget;
     * accepting a larger set anywhere would create a checkpoint whose link
     * certificates can never be built. This is a consensus rule, not a builder
     * heuristic.
     */
    public static final int MAX_VALIDATORS = 64;

    public static final class Entry {
        private final byte[] pubkey;
        private final BigInteger weight;

        public Entry(byte[] pubkey, BigInteger weight) {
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
    }

    private BridgeValidatorSetCommitment() {
    }

    /**
     * Converts active stake records to the canonical weighted set. Genesis
     * seed rows and duplicate rows are merged by public key so every node
     * derives one weight for a validator.
     */
    public static List<Entry> fromStakeRecords(Collection<StakeRecord> records) {
        TreeMap<String, BigInteger> byKey = new TreeMap<>();
        if (records != null) {
            for (StakeRecord record : records) {
                if (record == null || record.isRefundLock() || record.getPubkey() == null
                        || record.getPubkey().length == 0 || record.getAmount() == null
                        || record.getAmount().signum() <= 0) {
                    continue;
                }
                String hex = Utils.HEX.encode(record.getPubkey());
                BigInteger weight = StakeWeights.effectiveBalance(record);
                if (weight.signum() <= 0) {
                    continue;
                }
                byKey.merge(hex, weight, BigInteger::add);
            }
        }
        byKey.replaceAll((hex, weight) -> StakeWeights.effectiveBalance(weight));
        if (byKey.size() > MAX_VALIDATORS) {
            throw new IllegalArgumentException("too many validators: " + byKey.size());
        }
        List<Entry> entries = new ArrayList<>(byKey.size());
        for (Map.Entry<String, BigInteger> e : byKey.entrySet()) {
            entries.add(new Entry(Utils.HEX.decode(e.getKey()), e.getValue()));
        }
        return entries;
    }

    public static byte[] encode(List<Entry> entries) {
        List<Entry> sorted = new ArrayList<>(entries == null ? List.of() : entries);
        sorted.sort(Comparator.comparing(Entry::getPubkeyHex));
        if (sorted.isEmpty()) {
            throw new IllegalArgumentException("validator set must not be empty");
        }
        if (sorted.size() > MAX_VALIDATORS) {
            throw new IllegalArgumentException("too many validators: " + sorted.size());
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Entry entry : sorted) {
            if (entry == null || !seen.add(entry.getPubkeyHex())) {
                throw new IllegalArgumentException("duplicate validator pubkey");
            }
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write(DOMAIN);
            out.writeInt(sorted.size());
            for (Entry entry : sorted) {
                byte[] pubkey = entry.getPubkey();
                out.writeInt(pubkey.length);
                out.write(pubkey);
                byte[] weightBytes = entry.getWeight().toByteArray();
                out.writeInt(weightBytes.length);
                out.write(weightBytes);
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode validator set", e);
        }
    }

    public static Sha256Hash hash(List<Entry> entries) {
        return Sha256Hash.of(encode(entries));
    }

    public static Sha256Hash hashStakeRecords(Collection<StakeRecord> records) {
        return hash(fromStakeRecords(records));
    }
}
