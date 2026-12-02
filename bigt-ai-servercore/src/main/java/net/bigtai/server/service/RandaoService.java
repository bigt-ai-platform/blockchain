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
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.store.BlockStoreInterface;

/**
 * Proposer-election seed.
 *
 * <p>H11 (2026-12-01 review): the seed is no longer a block hash or a signature
 * mix. Validators carry a commit/reveal pair inside their existing signed
 * attestations; the seed for a slot is
 * {@code H("randao-cr" || checkpoint(B) || sorted(pubkey, commitment, reveal))}
 * for the boundary epoch {@code B = slot/epoch - 2}, read strictly from the
 * boundary block's pre-boundary ancestry. A proposer cannot grind its own
 * boundary block into the seed, and a validator cannot choose its revealed value
 * after seeing the set because the reveal is bound by an earlier commitment.
 * With no commit/reveal set the documented chain fallback is the boundary
 * beacon hash.
 */
@Service
public class RandaoService {

    private static final Logger log = LoggerFactory.getLogger(RandaoService.class);

    /** Domain separator for the H11 commit–reveal epoch mix. */
    public static final byte[] RANDAO_CR_DOMAIN = "randao-cr".getBytes(StandardCharsets.US_ASCII);
    /** Domain separator for a validator's per-epoch RANDAO secret. */
    static final byte[] RANDAO_SECRET_DOMAIN = "randao-secret".getBytes(StandardCharsets.US_ASCII);
    /** Domain separator for a validator's commitment to an epoch secret. */
    static final byte[] RANDAO_COMMIT_DOMAIN = "randao-commit".getBytes(StandardCharsets.US_ASCII);

    /**
     * Invalid reveals observed while deriving a seed (reveal present but not the
     * preimage of the matching commitment). They never contribute entropy; the
     * counter exists so an operator can see a validator withholding/corrupting
     * its reveal.
     */
    private static final AtomicLong INVALID_REVEALS = new AtomicLong();

    /**
     * The commit–reveal seed is a pure function of the boundary block and its
     * ancestry (which the boundary hash commits to), so it is memoized by
     * (boundary epoch, boundary hash, slots-per-epoch). This keeps the per-slot
     * election from re-walking the attestation lookback for every check.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, byte[]> COMMIT_REVEAL_SEED_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int COMMIT_REVEAL_SEED_CACHE_MAX = 4_096;

    /** pos_state key holding the last FINALIZED checkpoint block hash (legacy seed). */
    public static final String FINALIZED_SELECTION_SEED_KEY = "fseed";

    /**
     * pos_state key holding the epoch of the checkpoint that produced
     * {@link #FINALIZED_SELECTION_SEED_KEY}. {@code 0} (or absent) means finality
     * has never advanced past the genesis checkpoint.
     */
    public static final String FINALIZED_SELECTION_EPOCH_KEY = "fsep";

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

    /**
     * H11 commit–reveal: the key material a validator uses to derive its
     * per-epoch secret. It is the compact private-key seed when the key has one
     * (the normal keystore/config path) and the ML-DSA private key otherwise.
     * The material is never persisted or broadcast; only the derived secret's
     * commitment and the secret itself enter the chain.
     */
    public static byte[] validatorSeedMaterial(PQKey validatorKey) {
        if (validatorKey == null) {
            return null;
        }
        String seedHex = validatorKey.getPrivateKeySeedAsHex();
        if (seedHex != null && !seedHex.isEmpty()) {
            return Utils.HEX.decode(seedHex);
        }
        return validatorKey.getMLDSAPrivateKey();
    }

    /**
     * {@code secret(E) = H("randao-secret" || validatorSeed || E)}. Deterministic
     * per (validator key, epoch): the validator cannot choose a different value
     * at reveal time, and no plaintext secret is ever persisted.
     */
    public static byte[] randaoSecret(byte[] validatorSeed, long epoch) {
        if (validatorSeed == null || validatorSeed.length == 0) {
            throw new IllegalArgumentException("RANDAO secret needs validator key material");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_SECRET_DOMAIN);
            writeFramed(dos, validatorSeed);
            dos.writeLong(epoch);
            dos.flush();
            return sha256(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * {@code commitment(E) = H("randao-commit" || secret(E) || pubkey || E)}.
     * Length framing keeps the preimage unambiguous.
     */
    public static byte[] randaoCommitment(byte[] secret, byte[] validatorPubkey, long epoch) {
        if (secret == null || secret.length == 0 || validatorPubkey == null || validatorPubkey.length == 0) {
            throw new IllegalArgumentException("RANDAO commitment needs a secret and a validator pubkey");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_COMMIT_DOMAIN);
            writeFramed(dos, secret);
            writeFramed(dos, validatorPubkey);
            dos.writeLong(epoch);
            dos.flush();
            return sha256(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** True when {@code reveal} is the preimage of {@code commitment} for (pubkey, epoch). */
    public static boolean randaoRevealMatches(byte[] reveal, byte[] commitment, byte[] validatorPubkey,
            long epoch) {
        if (reveal == null || reveal.length == 0 || commitment == null || commitment.length == 0
                || validatorPubkey == null || validatorPubkey.length == 0) {
            return false;
        }
        byte[] expected = randaoCommitment(reveal, validatorPubkey, epoch);
        return MessageDigest.isEqual(expected, commitment);
    }

    /** Test/ops visibility: reveals rejected by the commitment check since JVM start. */
    public static long invalidRevealCount() {
        return INVALID_REVEALS.get();
    }

    /** Epoch whose last beacon is the election boundary for {@code slot}. */
    public static long boundaryEpochForSlot(long slot, long slotsPerEpoch) {
        return slotsPerEpoch > 0 ? slot / slotsPerEpoch - 2 : -2L;
    }

    /** Longest ancestry walk accepted before falling back to the legacy seed. */
    private static final int MAX_BOUNDARY_WALK = 4 * 256;

    /**
     * H11 commit–reveal: the election seed for {@code slot} derived entirely
     * from the {@code ancestryAnchor}'s ancestry.
     *
     * <p>When the slot's boundary ancestry carries a commit/reveal set for the
     * boundary epoch, the seed is the epoch mix (see
     * {@link #electionSeedForAncestry}). The boundary proposer cannot vary the
     * inputs because they are read strictly before the boundary block, and no
     * validator can choose its revealed value after seeing the set (the reveal
     * is bound by a commitment recorded in an earlier epoch).
     *
     * <p>With no commit/reveal set, the documented chain-boundary fallback is the
     * boundary beacon's hash on the SAME ancestry. When even the boundary is
     * unreachable (deep cold start) the deterministic epoch seed is used — never
     * this node's {@code randao/fseed}/{@code fsep} or a wall clock.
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
     * H11 commit–reveal: the chain-derived election seed, or {@code null} when the
     * ancestry cannot reach the boundary at all. Slashing-evidence verification
     * uses this strict form so a missing chain fact fails closed instead of
     * selecting a proposer from a node-local value.
     */
    public static byte[] electionSeedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        Sha256Hash boundary = boundaryHashForAncestry(ancestryAnchor, slot, slotsPerEpoch, store);
        if (boundary == null) {
            return null;
        }
        long boundaryEpoch = boundaryEpochForSlot(slot, slotsPerEpoch);
        byte[] mixed = commitRevealSeedAtBoundary(boundaryEpoch, boundary, slotsPerEpoch, store);
        return mixed != null ? mixed : boundary.getBytes();
    }

    /**
     * H11 commit–reveal epoch mix, or {@code null} when the pre-boundary ancestry
     * has no commitment for {@code boundaryEpoch}.
     *
     * <p>The set is read from the boundary block's REWARD PARENT, never from the
     * boundary block itself, so the boundary proposer cannot change the seed by
     * choosing its block hash, contents, timestamp, or attestation inclusion.
     *
     * <p>A commitment for epoch {@code E} is carried by attestations whose target
     * epoch is {@code E - 1}; the matching reveal is carried by attestations whose
     * target epoch is {@code E}. One attestation is selected per validator (latest
     * slot, byte tie-break), the set is sorted by public key, and every field is
     * length-framed. A missing or mismatched reveal contributes the commitment
     * only: the commitment set is fixed before {@code E}, so withholding can
     * remove a validator's entropy but cannot remove it from the set or move the
     * seed to a value of the withholder's choosing.
     */
    static byte[] commitRevealSeedAtBoundary(long boundaryEpoch, Sha256Hash boundaryHash,
            long slotsPerEpoch, BlockStoreInterface store) {
        if (boundaryEpoch < 1 || boundaryHash == null || store == null || slotsPerEpoch <= 0) {
            return null;
        }
        String cacheKey = boundaryEpoch + ":" + boundaryHash + ":" + slotsPerEpoch;
        byte[] cached = COMMIT_REVEAL_SEED_CACHE.get(cacheKey);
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
            return null; // genesis / no pre-boundary ancestry: chain fallback
        }
        // FAIL CLOSED ON A GAP: walk the reward ancestry down past epoch B-1.
        // A node missing one of these blocks must not derive a partial set (or
        // cache it); it falls back to the chain boundary until it has synced.
        if (!preBoundaryAncestryComplete(anchor, boundaryEpoch, slotsPerEpoch, store)) {
            return null;
        }
        Map<String, AttestationData> included;
        try {
            included = CasperService.includedAttestationsFrom(anchor.getHash(), store, slotsPerEpoch);
        } catch (Exception e) {
            return null;
        }
        if (included == null || included.isEmpty()) {
            return null;
        }

        Map<String, byte[]> commitments = new HashMap<>();
        Map<String, Long> commitmentSlots = new HashMap<>();
        Map<String, byte[]> reveals = new HashMap<>();
        Map<String, Long> revealSlots = new HashMap<>();
        for (AttestationData att : included.values()) {
            if (att == null || att.getValidatorPubkey() == null || att.getValidatorPubkey().length == 0) {
                continue;
            }
            String pk = Utils.HEX.encode(att.getValidatorPubkey());
            if (att.getTargetEpoch() == boundaryEpoch - 1) {
                byte[] commitment = att.getRandaoCommitment();
                if (commitment != null && commitment.length > 0
                        && preferAttestation(att.getSlot(), commitment, commitmentSlots.get(pk),
                                commitments.get(pk))) {
                    commitments.put(pk, commitment);
                    commitmentSlots.put(pk, att.getSlot());
                }
            } else if (att.getTargetEpoch() == boundaryEpoch) {
                byte[] reveal = att.getRandaoReveal();
                if (reveal != null && reveal.length > 0
                        && preferAttestation(att.getSlot(), reveal, revealSlots.get(pk),
                                reveals.get(pk))) {
                    reveals.put(pk, reveal);
                    revealSlots.put(pk, att.getSlot());
                }
            }
        }
        if (commitments.isEmpty()) {
            return null;
        }

        // The checkpoint term is derived from the pre-boundary ancestry. Prefer
        // the canonical epoch-B boundary (the last block of B-1); fall back to the
        // pre-boundary anchor itself, never to the boundary block.
        long anchorChainlength = rewardChainlength(anchor, store);
        Sha256Hash checkpoint = anchorChainlength >= 0
                ? CasperService.epochBoundaryHash(boundaryEpoch, anchor.getHash(), anchorChainlength,
                        slotsPerEpoch, store)
                : null;
        if (checkpoint == null) {
            checkpoint = anchor.getHash();
        }

        List<String> sorted = new ArrayList<>(commitments.keySet());
        Collections.sort(sorted);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_CR_DOMAIN);
            dos.write(checkpoint.getBytes());
            for (String pk : sorted) {
                byte[] pubkey = Utils.HEX.decode(pk);
                byte[] commitment = commitments.get(pk);
                byte[] reveal = reveals.get(pk);
                if (reveal != null && !randaoRevealMatches(reveal, commitment, pubkey, boundaryEpoch)) {
                    INVALID_REVEALS.incrementAndGet();
                    log.debug("H11: ignoring invalid RANDAO reveal for validator {} epoch {}",
                            shortPubkey(pubkey), boundaryEpoch);
                    reveal = null;
                }
                writeFramed(dos, pubkey);
                writeFramed(dos, commitment);
                writeFramed(dos, reveal == null ? new byte[0] : reveal);
            }
            dos.flush();
            byte[] seed = Sha256Hash.of(baos.toByteArray()).getBytes();
            if (COMMIT_REVEAL_SEED_CACHE.size() >= COMMIT_REVEAL_SEED_CACHE_MAX) {
                COMMIT_REVEAL_SEED_CACHE.clear();
            }
            COMMIT_REVEAL_SEED_CACHE.put(cacheKey, seed);
            return seed;
        } catch (IOException e) {
            return null;
        }
    }

    /** Latest slot wins; equal slots break ties on the smaller field bytes. */
    private static boolean preferAttestation(long slot, byte[] value, Long currentSlot,
            byte[] currentValue) {
        if (currentValue == null) {
            return true;
        }
        if (slot != currentSlot) {
            return slot > currentSlot;
        }
        return compareBytes(value, currentValue) < 0;
    }

    /**
     * True when the reward ancestry from {@code anchor} is fully present down to
     * a block whose SLOT epoch is below {@code boundaryEpoch - 1} (or to
     * genesis). The seed only reads attestations targeting {@code boundaryEpoch}
     * and {@code boundaryEpoch - 1}, but their embedding blocks can be anywhere
     * in epochs B and B-1; this walk proves those links exist before the set is
     * used (and before it may be memoized). Missing ancestry fails closed to the
     * documented chain-boundary fallback.
     */
    private static boolean preBoundaryAncestryComplete(net.bigtai.core.Block anchor,
            long boundaryEpoch, long slotsPerEpoch, BlockStoreInterface store) {
        if (anchor == null || store == null || slotsPerEpoch <= 0) {
            return false;
        }
        net.bigtai.core.Block cursor = anchor;
        int steps = 0;
        long limit = Math.max(MAX_BOUNDARY_WALK, 2L * slotsPerEpoch + 2);
        while (cursor != null && steps++ < limit) {
            if (cursor.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                return true;
            }
            net.bigtai.core.SlotData sd;
            try {
                sd = net.bigtai.core.SlotDataCodec.of(cursor);
            } catch (Exception e) {
                return false;
            }
            if (sd == null) {
                return false;
            }
            if (sd.getSlot() / slotsPerEpoch < boundaryEpoch - 1) {
                return true;
            }
            Sha256Hash prev = rewardPrevHash(cursor);
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                return false;
            }
            try {
                cursor = store.get(prev);
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    private static long rewardChainlength(net.bigtai.core.Block block, BlockStoreInterface store) {
        try {
            long chainlength = store.getRewardChainLength(block.getHash());
            if (chainlength >= 0) {
                return chainlength;
            }
        } catch (Exception e) {
            // fall through to the block's own reward data
        }
        try {
            return new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData()).getChainlength();
        } catch (Exception e) {
            return -1L;
        }
    }

    private static String shortPubkey(byte[] pubkey) {
        String hex = Utils.HEX.encode(pubkey);
        return hex.length() <= 16 ? hex : hex.substring(0, 16);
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

    /** Length-framed bytes: {@code -1} for null, otherwise the length then bytes. */
    static void writeFramed(DataOutputStream dos, byte[] value) throws IOException {
        if (value == null) {
            dos.writeInt(-1);
            return;
        }
        dos.writeInt(value.length);
        dos.write(value);
    }
}
