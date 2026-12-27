package net.bigtai.server.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.bigtai.core.AttestationData;
import net.bigtai.core.AttestationSchedule;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * Server-side resolver for the chain-derived balanced attestation schedule.
 *
 * <p>The schedule is a pure function of the frozen seat snapshot for the
 * slot's epoch and the boundary hash resolved from the same ancestry anchor the
 * election uses. Both the duty that signs a vote and every validation path
 * (vote intake, embedded attestations, slashing evidence) call this one
 * resolver so they cannot drift.
 */
public final class AttestationScheduleService {

    private static final int CACHE_MAX = 512;
    private static final ConcurrentHashMap<String, View> CACHE = new ConcurrentHashMap<>();

    private AttestationScheduleService() {
    }

    /** Immutable schedule view for one epoch. */
    public static final class View {
        private final long epoch;
        private final long slotsPerEpoch;
        private final byte[] seed;
        private final List<StakeRecord> validators;
        private final List<byte[]> pubkeys;
        private final Map<String, Long> slotByPubkey;

        View(long epoch, long slotsPerEpoch, byte[] seed, List<StakeRecord> validators,
                List<byte[]> pubkeys, Map<String, Long> slotByPubkey) {
            this.epoch = epoch;
            this.slotsPerEpoch = slotsPerEpoch;
            this.seed = seed == null ? new byte[0] : seed.clone();
            this.validators = Collections.unmodifiableList(new ArrayList<>(validators));
            this.pubkeys = new ArrayList<>(pubkeys.size());
            for (byte[] pubkey : pubkeys) {
                this.pubkeys.add(pubkey == null ? null : pubkey.clone());
            }
            this.slotByPubkey = Collections.unmodifiableMap(new LinkedHashMap<>(slotByPubkey));
        }

        public long epoch() {
            return epoch;
        }

        public long slotsPerEpoch() {
            return slotsPerEpoch;
        }

        public byte[] seed() {
            return seed.clone();
        }

        public List<StakeRecord> validators() {
            return validators;
        }

        public List<byte[]> pubkeys() {
            List<byte[]> out = new ArrayList<>(pubkeys.size());
            for (byte[] pubkey : pubkeys) {
                out.add(pubkey == null ? null : pubkey.clone());
            }
            return out;
        }

        /** Assigned absolute slot for this validator, or -1 when unseated. */
        public long assignedSlot(byte[] validatorPubkey) {
            if (validatorPubkey == null || validatorPubkey.length == 0) {
                return -1L;
            }
            Long slot = slotByPubkey.get(Utils.HEX.encode(validatorPubkey));
            return slot == null ? -1L : slot;
        }

        public boolean isAssignedSlot(AttestationData att, long slot) {
            return att != null && slot >= 0 && att.getSlot() == slot
                    && att.getEpoch() == epoch
                    && assignedSlot(att.getValidatorPubkey()) == slot;
        }

        /**
         * Full consensus authenticity: slot assignment under this epoch's
         * balanced schedule plus the chain-bound ML-DSA signature.
         */
        public boolean authentic(AttestationData att, NetworkParameters params) {
            if (att == null || params == null || att.getValidatorPubkey() == null
                    || att.getSlot() < 0) {
                return false;
            }
            long expected = assignedSlot(att.getValidatorPubkey());
            if (expected < 0 || att.getSlot() != expected || att.getEpoch() != epoch) {
                return false;
            }
            return att.verifySignature(params);
        }
    }

    /**
     * Builds or returns the cached schedule for {@code slot}. The anchor is the
     * block whose reward ancestry defines the seat snapshot; callers that
     * validate an embedded beacon pass its reward parent, and live intake
     * passes the confirmed reward tip.
     */
    public static View forSlot(long slot, Block ancestryAnchor, BlockStoreInterface store,
            long slotsPerEpoch) throws Exception {
        if (slot < 0 || slotsPerEpoch <= 0 || store == null) {
            return empty(slot >= 0 ? slot / Math.max(1L, slotsPerEpoch) : 0L, slotsPerEpoch);
        }
        long epoch = slot / slotsPerEpoch;
        Block anchor = ancestryAnchor != null ? ancestryAnchor : confirmedTip(store);
        List<StakeRecord> validators;
        if (anchor != null) {
            validators = SlotService.selectionValidators(slot, anchor, store, slotsPerEpoch);
        } else {
            // Pre-anchor/bootstrap fallback (cold start or a minimal fixture
            // store with no reward tip): use the epoch's active deposits. The
            // seed is epoch-only and deterministic; once a reward anchor exists
            // every production caller takes the frozen snapshot path above.
            try {
                validators = store.getActiveStakeDeposits(epoch);
            } catch (UnsupportedOperationException e) {
                validators = store.getActiveStakeDeposits();
            }
        }
        if (validators == null || validators.isEmpty()) {
            return empty(epoch, slotsPerEpoch);
        }
        List<StakeRecord> ordered = new ArrayList<>(validators.size());
        List<byte[]> pubkeys = new ArrayList<>(validators.size());
        for (StakeRecord record : validators) {
            if (record == null || record.getPubkey() == null || record.getPubkey().length == 0) {
                continue;
            }
            ordered.add(record);
            pubkeys.add(record.getPubkey());
        }
        if (pubkeys.isEmpty()) {
            return empty(epoch, slotsPerEpoch);
        }
        Sha256Hash boundary = anchor == null ? null
                : RandaoService.boundaryHashForSnapshot(anchor, slot, slotsPerEpoch, store);
        byte[] seed = AttestationSchedule.epochSeed(epoch,
                boundary == null ? null : boundary.getBytes());
        String cacheKey = cacheKey(epoch, slotsPerEpoch, seed, pubkeys);
        View cached = CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Map<String, Long> slots = AttestationSchedule.slotByPubkey(pubkeys, epoch, slotsPerEpoch, seed);
        View view = new View(epoch, slotsPerEpoch, seed, ordered, pubkeys, slots);
        if (CACHE.size() >= CACHE_MAX) {
            CACHE.clear();
        }
        CACHE.put(cacheKey, view);
        return view;
    }

    /** Schedule for one attestation, using the confirmed reward tip as anchor. */
    public static View forVote(AttestationData att, BlockStoreInterface store,
            NetworkParameters params) throws Exception {
        if (att == null || params == null) {
            return empty(0L, 1L);
        }
        long slotsPerEpoch = Math.max(1L, params.getSlotsPerEpoch());
        return forSlot(att.getSlot(), null, store, slotsPerEpoch);
    }

    private static View empty(long epoch, long slotsPerEpoch) {
        return new View(epoch, Math.max(1L, slotsPerEpoch), new byte[0], List.of(), List.of(),
                Map.of());
    }

    private static Block confirmedTip(BlockStoreInterface store) {
        try {
            TXReward tip = store.getMaxConfirmedReward();
            return tip == null ? null : store.get(tip.getBlockHash());
        } catch (Exception e) {
            return null;
        }
    }

    private static String cacheKey(long epoch, long slotsPerEpoch, byte[] seed,
            List<byte[]> pubkeys) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update("bigtai/attestation-schedule-cache/v1".getBytes(StandardCharsets.UTF_8));
            sha.update(java.nio.ByteBuffer.allocate(16).putLong(epoch).putLong(slotsPerEpoch).array());
            sha.update(java.nio.ByteBuffer.allocate(4).putInt(seed.length).array());
            sha.update(seed);
            sha.update(java.nio.ByteBuffer.allocate(4).putInt(pubkeys.size()).array());
            for (byte[] pubkey : pubkeys) {
                sha.update(java.nio.ByteBuffer.allocate(4).putInt(pubkey.length).array());
                sha.update(pubkey);
            }
            return Utils.HEX.encode(sha.digest());
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
