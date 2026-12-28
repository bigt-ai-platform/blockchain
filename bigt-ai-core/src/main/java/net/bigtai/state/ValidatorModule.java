package net.bigtai.state;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * The R16/Appendix A.5 validator-module leaf encoding and active-set root.
 *
 * <p>Each active validator is one SMT leaf in namespace {@code validator} with
 * domain tag {@code validator-module}, {@code keyBytes = pubkey} (raw 2592-byte
 * ML-DSA-87 key) and
 * {@code valueBytes = u32(len(wb)) || wb || u64(activationIndex)} where
 * {@code wb = weight.toByteArray()}. The active set is sorted by raw pubkey
 * bytes, has no duplicates, positive weights and 1..1024 entries. The empty
 * root is {@code SHA256("BIGT-SMT-EMPTY-V1")}.</p>
 */
public final class ValidatorModule {

    public static final String NAMESPACE = "validator";
    public static final String DOMAIN_TAG = "validator-module";
    public static final int MAX_ACTIVE_VALIDATORS = 1024;
    public static final int PUBKEY_BYTES = 2592;

    private ValidatorModule() {
    }

    /** One ordered active-set entry. */
    public record Entry(byte[] pubkey, BigInteger weight) {
        public Entry {
            pubkey = pubkey == null ? null : pubkey.clone();
        }
    }

    /** One ordered active-set entry paired with its 0-based activation index. */
    public record IndexedEntry(byte[] pubkey, BigInteger weight, long activationIndex) {
        public IndexedEntry {
            pubkey = pubkey.clone();
        }
    }

    /** A.5 golden vector: {@code valueBytes} for a weight/activation index. */
    public static byte[] encodeValue(BigInteger weight, long activationIndex) {
        if (weight == null || weight.signum() <= 0) {
            throw new StateCodec.MalformedEncodingException("validator weight must be positive");
        }
        byte[] wb = weight.toByteArray();
        return new StateCodec.Writer().u32(wb.length).raw(wb).u64(activationIndex).toBytes();
    }

    public static byte[] keyMaterial(byte[] pubkey) {
        if (pubkey == null || pubkey.length != PUBKEY_BYTES) {
            throw new StateCodec.MalformedEncodingException("validator pubkey must be "
                    + PUBKEY_BYTES + " bytes");
        }
        return StateTree.keyMaterial(DOMAIN_TAG, pubkey);
    }

    /** Validates and sorts entries by raw pubkey bytes; rejects duplicates. */
    public static List<Entry> sortAndValidate(List<Entry> input) {
        if (input == null || input.isEmpty()) {
            throw new StateCodec.MalformedEncodingException("validator set must not be empty");
        }
        if (input.size() > MAX_ACTIVE_VALIDATORS) {
            throw new StateCodec.MalformedEncodingException("validator set exceeds "
                    + MAX_ACTIVE_VALIDATORS + " entries");
        }
        List<Entry> sorted = new ArrayList<>(input.size());
        for (Entry e : input) {
            if (e.pubkey() == null || e.pubkey().length != PUBKEY_BYTES) {
                throw new StateCodec.MalformedEncodingException("validator pubkey must be "
                        + PUBKEY_BYTES + " bytes");
            }
            if (e.weight() == null || e.weight().signum() <= 0) {
                throw new StateCodec.MalformedEncodingException("validator weight must be positive");
            }
            sorted.add(e);
        }
        sorted.sort(Comparator.comparing(Entry::pubkey, StateCodec::compareUnsigned));
        for (int i = 1; i < sorted.size(); i++) {
            if (Arrays.equals(sorted.get(i - 1).pubkey(), sorted.get(i).pubkey())) {
                throw new StateCodec.MalformedEncodingException("duplicate validator pubkey");
            }
        }
        return sorted;
    }

    /** Rejects an input that is not already strictly ascending by pubkey bytes. */
    public static void requireSorted(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new StateCodec.MalformedEncodingException("validator set must not be empty");
        }
        if (entries.size() > MAX_ACTIVE_VALIDATORS) {
            throw new StateCodec.MalformedEncodingException("validator set exceeds "
                    + MAX_ACTIVE_VALIDATORS + " entries");
        }
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (e.pubkey() == null || e.pubkey().length != PUBKEY_BYTES) {
                throw new StateCodec.MalformedEncodingException("validator pubkey must be "
                        + PUBKEY_BYTES + " bytes");
            }
            if (e.weight() == null || e.weight().signum() <= 0) {
                throw new StateCodec.MalformedEncodingException("validator weight must be positive");
            }
            if (i > 0 && StateCodec.compareUnsigned(entries.get(i - 1).pubkey(), e.pubkey()) >= 0) {
                throw new StateCodec.MalformedEncodingException(
                        "validator set must be strictly sorted by raw pubkey and unique");
            }
        }
    }

    /** Computes the validator-module SMT root over a sorted, validated set. */
    public static byte[] root(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return StateTree.EMPTY_ROOT.clone();
        }
        requireSorted(entries);
        List<StateTree.Leaf> leaves = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            leaves.add(new StateTree.Leaf(keyMaterial(e.pubkey()),
                    encodeValue(e.weight(), i)));
        }
        return StateTree.root(NAMESPACE, leaves);
    }

    /** Validator entry at a QC validator index. */
    public static IndexedEntry at(List<Entry> sortedEntries, int index) {
        requireSorted(sortedEntries);
        if (index < 0 || index >= sortedEntries.size()) {
            throw new StateCodec.MalformedEncodingException("validator index out of range " + index);
        }
        Entry e = sortedEntries.get(index);
        return new IndexedEntry(e.pubkey(), e.weight(), index);
    }
}
