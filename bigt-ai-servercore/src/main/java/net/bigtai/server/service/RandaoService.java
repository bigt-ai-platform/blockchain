package net.bigtai.server.service;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.store.BlockStoreInterface;

/**
 * Proposer-election seed.
 *
 * <p>H11 (2026-12-01 review): the seed is no longer a block hash. Once the
 * slot's boundary ancestry has a finalized epoch, the seed is
 * {@code H("randao-mix" || finalizedCheckpoint || sorted validator signatures)},
 * mixed from the ML-DSA signatures that finalized that epoch. A proposer cannot
 * predict other validators' signatures and cannot grind its own boundary block
 * into the seed. Before any finality the documented bootstrap fallback is the
 * chain-derived boundary beacon hash.
 */
@Service
public class RandaoService {

    /** pos_state key holding the last FINALIZED checkpoint block hash (legacy seed). */
    public static final String FINALIZED_SELECTION_SEED_KEY = "fseed";

    /**
     * pos_state key holding the epoch of the checkpoint that produced
     * {@link #FINALIZED_SELECTION_SEED_KEY}. {@code 0} (or absent) means finality
     * has never advanced past the genesis checkpoint.
     */
    public static final String FINALIZED_SELECTION_EPOCH_KEY = "fsep";

    /** Domain separator for the H11 finalized-attestation signature mix. */
    static final byte[] RANDAO_MIX_DOMAIN = "randao-mix".getBytes(StandardCharsets.US_ASCII);

    /**
     * The finalized mix is a pure function of the boundary block's pre-boundary
     * ancestry, so it can be memoized by boundary hash (the ancestry is committed
     * by that hash). Keeps the per-slot election cheap on a mature chain; the
     * bound mirrors the other small consensus caches.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, byte[]> FINALIZED_SEED_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int FINALIZED_SEED_CACHE_MAX = 4_096;

    @Autowired
    private net.bigtai.params.NetworkParameters networkParameters;

    private long slotsPerEpoch() {
        return networkParameters != null ? networkParameters.getSlotsPerEpoch()
                : net.bigtai.server.service.SlotService.SLOTS_PER_EPOCH_DEFAULT;
    }

    /**
     * The legacy seed used to elect a proposer: the last FINALIZED checkpoint's
     * block hash ({@code randao/fseed}), else the deterministic epoch seed.
     *
     * <p>H11: this is no longer the election seed consumed by the slot verifier.
     * It is kept for the persisted-finality fallback readers; the election uses
     * {@link #seedForAncestry}, whose mix is ungrindable.
     */
    public static byte[] selectionMixForSlot(long slot, long slotsPerEpoch, BlockStoreInterface store) {
        if (store != null) {
            try {
                byte[] seed = store.getPosState("randao", FINALIZED_SELECTION_SEED_KEY);
                if (seed != null && seed.length > 0) {
                    return seed;
                }
            } catch (Exception e) {
                // fall through to the deterministic seed
            }
        }
        return deterministicEpochSeed(slot, slotsPerEpoch);
    }

    public byte[] getSelectionMix(long slot, BlockStoreInterface store) {
        return selectionMixForSlot(slot, slotsPerEpoch(), store);
    }

    /** Epoch whose last beacon is the election boundary for {@code slot}. */
    public static long boundaryEpochForSlot(long slot, long slotsPerEpoch) {
        return slotsPerEpoch > 0 ? slot / slotsPerEpoch - 2 : -2L;
    }

    /** Longest ancestry walk accepted before falling back to the legacy seed. */
    private static final int MAX_BOUNDARY_WALK = 4 * 256;

    /**
     * H11: the election seed for {@code slot} derived entirely from the
     * {@code ancestryAnchor}'s ancestry.
     *
     * <p>Once the slot's boundary ancestry has a finalized epoch, the seed is the
     * finalized-attestation signature mix (see
     * {@link #electionSeedForAncestry}). The proposer cannot predict the other
     * validators' ML-DSA signatures and cannot vary its own boundary block to
     * choose the value.
     *
     * <p>Before any finality on that ancestry, the documented bootstrap fallback
     * is the boundary beacon's hash on the SAME ancestry. When even the boundary
     * is unreachable (deep cold start) the deterministic epoch seed is used —
     * never this node's {@code randao/fseed}/{@code fsep} or a wall clock.
     */
    public static byte[] seedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot, long slotsPerEpoch,
            BlockStoreInterface store) {
        byte[] chainSeed = electionSeedForAncestry(ancestryAnchor, slot, slotsPerEpoch, store);
        if (chainSeed != null) {
            return chainSeed;
        }
        return deterministicEpochSeed(slot, slotsPerEpoch);
    }

    /**
     * H11: the chain-derived election seed, or {@code null} when the ancestry
     * cannot reach the boundary at all. Slashing-evidence verification uses this
     * strict form so a missing chain fact fails closed instead of selecting a
     * proposer from a node-local value.
     */
    public static byte[] electionSeedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        Sha256Hash boundary = boundaryHashForAncestry(ancestryAnchor, slot, slotsPerEpoch, store);
        if (boundary == null) {
            return null;
        }
        byte[] mixed = finalizedSeedAtBoundary(boundary, slotsPerEpoch, store);
        return mixed != null ? mixed : boundary.getBytes();
    }

    /**
     * H11: mix the finalized checkpoint and the signatures that certified it, or
     * {@code null} when the pre-boundary ancestry has no finalized epoch yet.
     *
     * <p>The mix is read from the boundary block's REWARD PARENT, never from the
     * boundary block itself: the boundary proposer must not be able to choose the
     * seed by including/omitting attestations or changing its block contents.
     */
    static byte[] finalizedSeedAtBoundary(Sha256Hash boundaryHash, long slotsPerEpoch,
            BlockStoreInterface store) {
        if (boundaryHash == null || store == null || slotsPerEpoch <= 0) {
            return null;
        }
        String cacheKey = boundaryHash.toString() + ":" + slotsPerEpoch;
        byte[] cached = FINALIZED_SEED_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        net.bigtai.core.Block boundary;
        try {
            boundary = store.get(boundaryHash);
        } catch (Exception e) {
            return null;
        }
        if (boundary == null) {
            return null;
        }
        net.bigtai.core.Block anchor;
        try {
            anchor = net.bigtai.server.service.SlotService.storedAncestryAnchor(boundary, store);
        } catch (Exception e) {
            return null;
        }
        if (anchor == null || boundaryHash.equals(anchor.getHash())) {
            return null; // genesis / no pre-boundary ancestry: bootstrap
        }
        CasperService.FinalizedAncestryVotes votes = CasperService.finalizedVotesOnAncestry(anchor, store,
                slotsPerEpoch);
        if (votes == null || votes.epoch <= 0) {
            return null;
        }
        byte[] mixed = signatureMix(votes.epoch, votes.checkpointHash, votes.included);
        if (mixed != null) {
            if (FINALIZED_SEED_CACHE.size() >= FINALIZED_SEED_CACHE_MAX) {
                FINALIZED_SEED_CACHE.clear();
            }
            FINALIZED_SEED_CACHE.put(cacheKey, mixed);
        }
        return mixed;
    }

    /** Test hook: drop memoized finalized seeds. */
    static void clearSeedCache() {
        FINALIZED_SEED_CACHE.clear();
    }

    /**
     * {@code H("randao-mix" || checkpointHash || canonical(validator, signature))}.
     *
     * <p>The votes are the supermajority link into {@code finalizedEpoch + 1} —
     * the attestations that certified the finalized epoch. One latest attestation
     * is kept per validator, sorted by public key, and every public key and
     * signature is length-framed so the serialization is canonical.
     */
    static byte[] signatureMix(long finalizedEpoch, Sha256Hash checkpointHash,
            Map<String, AttestationData> included) {
        if (checkpointHash == null || included == null || included.isEmpty()) {
            return null;
        }
        long targetEpoch = finalizedEpoch + 1;
        Map<String, AttestationData> latestPerValidator = new HashMap<>();
        for (AttestationData att : included.values()) {
            if (att == null || att.getTargetEpoch() != targetEpoch) {
                continue;
            }
            byte[] pubkey = att.getValidatorPubkey();
            byte[] signature = att.getSignature();
            if (pubkey == null || pubkey.length == 0 || signature == null || signature.length == 0) {
                continue;
            }
            String key = Utils.HEX.encode(pubkey);
            AttestationData current = latestPerValidator.get(key);
            if (current == null || att.getSlot() > current.getSlot()
                    || (att.getSlot() == current.getSlot()
                            && compareBytes(signature, current.getSignature()) > 0)) {
                latestPerValidator.put(key, att);
            }
        }
        if (latestPerValidator.isEmpty()) {
            return null;
        }
        List<String> sorted = new ArrayList<>(latestPerValidator.keySet());
        Collections.sort(sorted);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_MIX_DOMAIN);
            dos.write(checkpointHash.getBytes());
            for (String key : sorted) {
                AttestationData att = latestPerValidator.get(key);
                dos.writeInt(att.getValidatorPubkey().length);
                dos.write(att.getValidatorPubkey());
                dos.writeInt(att.getSignature().length);
                dos.write(att.getSignature());
            }
            dos.flush();
            return Sha256Hash.of(baos.toByteArray()).getBytes();
        } catch (IOException e) {
            return null;
        }
    }

    private static int compareBytes(byte[] left, byte[] right) {
        int limit = Math.min(left.length, right.length);
        for (int i = 0; i < limit; i++) {
            int cmp = Integer.compare(left[i] & 0xff, right[i] & 0xff);
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(left.length, right.length);
    }

    /** Deterministic, chain-independent seed for the pre-boundary cold start. */
    static byte[] deterministicEpochSeed(long slot, long slotsPerEpoch) {
        long sourceEpoch = slotsPerEpoch > 0 ? slot / slotsPerEpoch - 2 : -2;
        return sha256(String.valueOf(sourceEpoch).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The boundary beacon for {@code slot} on {@code ancestryAnchor}'s ancestry,
     * or null when the walk cannot reach it (the caller then falls back to the
     * legacy seed/snapshot).
     */
    public static Sha256Hash boundaryHashForAncestry(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        long boundaryEpoch = boundaryEpochForSlot(slot, slotsPerEpoch);
        if (boundaryEpoch < 0 || ancestryAnchor == null || store == null) {
            return null;
        }
        return boundaryHashAtEpoch(ancestryAnchor, boundaryEpoch, slotsPerEpoch, store);
    }

    /**
     * K6 (2026-11-29 review): the beacons that WRITE the election snapshot use
     * the key convention {@code validators_<beaconSlotEpoch - 1>}. The snapshot
     * consumed by a slot in epoch {@code E} is therefore written by a beacon in
     * epoch {@code E - 1}, i.e. one epoch LATER than
     * {@link #boundaryEpochForSlot}. The old reader resolved the
     * {@code E - 2} boundary, which could never name that writer, so every
     * boundary-keyed row was unreachable and both sides silently used the shared
     * legacy row.
     *
     * <p>
     * This resolves the newest beacon at or below {@code sourceEpoch + 1} on the
     * SAME ancestry the verifier walks, so the proposer and verifier load the
     * identical row.
     */
    public static Sha256Hash boundaryHashForSnapshot(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        long sourceEpoch = boundaryEpochForSlot(slot, slotsPerEpoch);
        if (sourceEpoch < 0 || ancestryAnchor == null || store == null) {
            return null;
        }
        return boundaryHashAtEpoch(ancestryAnchor, sourceEpoch + 1, slotsPerEpoch, store);
    }

    /**
     * The newest beacon on {@code anchor}'s reward ancestry whose slot epoch is
     * at or below {@code boundaryEpoch}; null when the walk cannot get there.
     */
    private static Sha256Hash boundaryHashAtEpoch(net.bigtai.core.Block anchor, long boundaryEpoch,
            long slotsPerEpoch, BlockStoreInterface store) {
        net.bigtai.core.Block cursor = anchor;
        int steps = 0;
        while (cursor != null && steps++ < MAX_BOUNDARY_WALK) {
            net.bigtai.core.SlotData sd;
            try {
                sd = net.bigtai.core.SlotDataCodec.of(cursor);
            } catch (java.io.IOException e) {
                return null;
            }
            long epoch = sd == null || slotsPerEpoch <= 0 ? -1 : sd.getSlot() / slotsPerEpoch;
            if (epoch <= boundaryEpoch) {
                return cursor.getHash();
            }
            Sha256Hash prev = rewardPrevHash(cursor);
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                return null;
            }
            try {
                cursor = store.get(prev);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static Sha256Hash rewardPrevHash(net.bigtai.core.Block block) {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        try {
            return new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData()).getPrevRewardHash();
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
