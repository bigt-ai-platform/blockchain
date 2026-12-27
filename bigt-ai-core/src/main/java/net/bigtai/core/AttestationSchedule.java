package net.bigtai.core;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic, exactly-balanced attestation-slot assignment for an active
 * validator set.
 *
 * <p>At N=1,024 validators and 8 slots per epoch the legacy hash-per-key
 * assignment has a binomial overflow tail: some slot receives more than the
 * 180-attestation beacon cap about once every 120 days. This schedule ranks
 * the active set by {@code SHA-256(domain || epochSeed || epoch || pubkey)}
 * and assigns ranks round-robin across the epoch's slots, so with N divisible
 * by the slot count every slot receives exactly N / slotsPerEpoch validators
 * and no honest slot overflows the cap.
 *
 * <p>The epoch seed must be a chain-derived value (finalized checkpoint /
 * election seed), never wall-clock time or node-local state. The function is
 * a pure function of (active set, epoch, slots per epoch, seed); callers must
 * pass the same frozen active set at the same chain anchor.
 */
public final class AttestationSchedule {

    private static final byte[] DOMAIN =
            "bigtai/attestation-schedule/v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EPOCH_SEED_DOMAIN =
            "bigtai/attestation-epoch-seed/v1".getBytes(StandardCharsets.UTF_8);

    private AttestationSchedule() {
    }

    /** One validator's assigned absolute slot in the epoch. */
    public record Assignment(byte[] pubkey, String pubkeyHex, int rank, long slot) {
        public Assignment {
            pubkey = pubkey == null ? null : pubkey.clone();
        }

        @Override
        public byte[] pubkey() {
            return pubkey == null ? null : pubkey.clone();
        }
    }

    /**
     * Builds the complete deterministic schedule for {@code epoch}. Duplicate
     * public keys are rejected (one validator, one assignment). The returned
     * map preserves schedule order by slot then rank.
     */
    public static List<Assignment> assignments(Collection<byte[]> activePubkeys, long epoch,
            long slotsPerEpoch, byte[] epochSeed) {
        if (epoch < 0) {
            throw new IllegalArgumentException("epoch must be non-negative");
        }
        if (slotsPerEpoch <= 0) {
            throw new IllegalArgumentException("slotsPerEpoch must be positive");
        }
        List<Entry> entries = canonicalEntries(activePubkeys);
        if (entries.isEmpty()) {
            return List.of();
        }
        // A sparse set cannot overflow the per-beacon attestation cap (the
        // whole set is smaller than the slot count). Keep the historical
        // hash-per-key slot in that range so bootstrap fixtures and sparse
        // chains stay simple; from one full slot round onward the round-robin
        // rank schedule is used and removes the binomial overflow tail.
        if (entries.size() < slotsPerEpoch) {
            long epochBase = Math.multiplyExact(epoch, slotsPerEpoch);
            List<Assignment> sparse = new ArrayList<>(entries.size());
            for (Entry entry : entries) {
                long slot = epochBase + sparseSlotModulo(entry.pubkey, epoch, slotsPerEpoch);
                sparse.add(new Assignment(entry.pubkey, Utils.HEX.encode(entry.pubkey), 0, slot));
            }
            sparse.sort(Comparator.comparingLong(Assignment::slot)
                    .thenComparing(a -> a.pubkey, AttestationSchedule::compareBytes));
            List<Assignment> ranked = new ArrayList<>(sparse.size());
            for (int rank = 0; rank < sparse.size(); rank++) {
                Assignment a = sparse.get(rank);
                ranked.add(new Assignment(a.pubkey(), a.pubkeyHex(), rank, a.slot()));
            }
            return ranked;
        }
        byte[] seed = epochSeed == null ? new byte[0] : epochSeed;
        for (Entry entry : entries) {
            entry.rankKey = rankKey(seed, epoch, entry.pubkey);
        }
        entries.sort(Comparator
                .comparing((Entry e) -> e.rankKey, AttestationSchedule::compareBytes)
                .thenComparing(e -> e.pubkey, AttestationSchedule::compareBytes));
        long epochBase = Math.multiplyExact(epoch, slotsPerEpoch);
        List<Assignment> ordered = new ArrayList<>(entries.size());
        for (int rank = 0; rank < entries.size(); rank++) {
            Entry entry = entries.get(rank);
            long slot = Math.addExact(epochBase, rank % slotsPerEpoch);
            ordered.add(new Assignment(entry.pubkey, Utils.HEX.encode(entry.pubkey), rank, slot));
        }
        ordered.sort(Comparator.comparingLong(Assignment::slot).thenComparingInt(Assignment::rank));
        return ordered;
    }

    /**
     * Chain-derived 32-byte epoch seed from a fixed boundary hash. The boundary
     * must be the same frozen chain position every validator resolves for the
     * epoch (for example the election snapshot boundary). A null boundary is a
     * bootstrap pre-snapshot value and collapses to a deterministic epoch-only
     * seed, never wall-clock time or node-local state.
     */
    public static byte[] epochSeed(long epoch, byte[] boundaryHash) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(EPOCH_SEED_DOMAIN);
            sha.update(ByteBuffer.allocate(8).putLong(epoch).array());
            if (boundaryHash != null && boundaryHash.length > 0) {
                sha.update(ByteBuffer.allocate(4).putInt(boundaryHash.length).array());
                sha.update(boundaryHash);
            } else {
                sha.update(ByteBuffer.allocate(4).putInt(-1).array());
            }
            return sha.digest();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static long sparseSlotModulo(byte[] pubkey, long epoch, long slotsPerEpoch) {
        byte[] seed = new byte[pubkey.length + 8];
        System.arraycopy(pubkey, 0, seed, 0, pubkey.length);
        for (int i = 0; i < 8; i++) {
            seed[pubkey.length + i] = (byte) (epoch >>> (56 - 8 * i));
        }
        byte[] h = Sha256Hash.of(seed).getBytes();
        long r = ((h[0] & 0xffL) << 24 | (h[1] & 0xffL) << 16 | (h[2] & 0xffL) << 8
                | (h[3] & 0xffL)) % slotsPerEpoch;
        return r;
    }

    /** Map by public-key hex to assigned absolute slot. */
    public static Map<String, Long> slotByPubkey(Collection<byte[]> activePubkeys, long epoch,
            long slotsPerEpoch, byte[] epochSeed) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (Assignment a : assignments(activePubkeys, epoch, slotsPerEpoch, epochSeed)) {
            out.put(a.pubkeyHex(), a.slot());
        }
        return out;
    }

    /** The assigned slot for one validator, or -1 when it is not in the set. */
    public static long assignedSlot(byte[] validatorPubkey, long epoch, long slotsPerEpoch,
            byte[] epochSeed, Collection<byte[]> activePubkeys) {
        if (validatorPubkey == null || validatorPubkey.length == 0) {
            return -1L;
        }
        String target = Utils.HEX.encode(validatorPubkey);
        Long slot = slotByPubkey(activePubkeys, epoch, slotsPerEpoch, epochSeed).get(target);
        return slot == null ? -1L : slot;
    }

    private static final class Entry {
        private final byte[] pubkey;
        private byte[] rankKey;

        private Entry(byte[] pubkey) {
            this.pubkey = pubkey;
        }
    }

    private static List<Entry> canonicalEntries(Collection<byte[]> activePubkeys) {
        if (activePubkeys == null || activePubkeys.isEmpty()) {
            return new ArrayList<>();
        }
        List<Entry> entries = new ArrayList<>(activePubkeys.size());
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (byte[] pubkey : activePubkeys) {
            if (pubkey == null || pubkey.length == 0) {
                continue;
            }
            if (!seen.add(Utils.HEX.encode(pubkey))) {
                throw new IllegalArgumentException("duplicate validator pubkey in schedule");
            }
            entries.add(new Entry(pubkey.clone()));
        }
        return entries;
    }

    private static byte[] rankKey(byte[] seed, long epoch, byte[] pubkey) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(DOMAIN);
            sha.update(ByteBuffer.allocate(4).putInt(seed.length).array());
            sha.update(seed);
            sha.update(ByteBuffer.allocate(8).putLong(epoch).array());
            sha.update(ByteBuffer.allocate(4).putInt(pubkey.length).array());
            sha.update(pubkey);
            return sha.digest();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static int compareBytes(byte[] left, byte[] right) {
        if (left == null) {
            return right == null ? 0 : -1;
        }
        if (right == null) {
            return 1;
        }
        int limit = Math.min(left.length, right.length);
        for (int i = 0; i < limit; i++) {
            int cmp = Integer.compare(left[i] & 0xff, right[i] & 0xff);
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(left.length, right.length);
    }
}
