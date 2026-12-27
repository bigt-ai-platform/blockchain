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
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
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
     * 2026-12-22 review item 36: domain separator for the no-commitment seed
     * fallback. The seed is mixed from the PRE-boundary reward anchor, never
     * the boundary block hash: the boundary proposer can grind its own block
     * bytes, but not a parent that was fixed before it.
     */
    static final byte[] RANDAO_FALLBACK_DOMAIN = "randao-fallback".getBytes(StandardCharsets.US_ASCII);
    /** Domain separator for a validator's root proposer RANDAO secret. */
    static final byte[] RANDAO_PROPOSER_SECRET_DOMAIN = "randao-proposer-secret".getBytes(StandardCharsets.US_ASCII);
    /** Domain separator for the stake-registered proposer RANDAO commitment. */
    static final byte[] RANDAO_PROPOSER_COMMIT_DOMAIN = "randao-proposer-commit".getBytes(StandardCharsets.US_ASCII);
    /** Domain separator for the deterministic bootstrap reveal of an uncommitted genesis seed. */
    static final byte[] RANDAO_PROPOSER_BOOTSTRAP_DOMAIN = "randao-proposer-bootstrap".getBytes(StandardCharsets.US_ASCII);
    /** Domain separator for the per-beacon proposer reveal mix (2026-12-23 decision 3). */
    static final byte[] RANDAO_PROPOSER_SEED_DOMAIN = "randao-proposer-seed".getBytes(StandardCharsets.US_ASCII);

    /**
     * Invalid reveals observed while deriving a seed (reveal present but not the
     * preimage of the matching commitment). They never contribute entropy; the
     * counter exists so an operator can see a validator withholding/corrupting
     * its reveal.
     */
    private static final AtomicLong INVALID_REVEALS = new AtomicLong();

    /**
     * H11 missing-reveal evidence (2026-12-02): a validator that carries a
     * commitment for epoch {@code E} whose INCLUDED attestation targeting
     * {@code E} omits, or corrupts, the matching reveal.
     *
     * <p>These marker rows are <b>diagnostic only</b>: no consensus rule reads
     * them, no value moves because of them, and the seed is computed exactly as
     * before. The offence itself is enforced separately and unconditionally by
     * {@link #isWithholding(AttestationData, AttestationData)} through
     * {@code BLOCKTYPE_SLASHING} (full slash + ejection, H11 penalty), which
     * proves the charge from the two signed attestations rather than from these
     * rows. Ops surface: {@link #withheldAtBoundary} and
     * {@link #withholdingCount()}.
     *
     * <p>Only a signed, included boundary attestation is evidence. A validator
     * whose boundary attestation was censored has no included vote for
     * {@code E} at all and is never marked, so a proposer cannot manufacture
     * evidence against it. A validator with no prior commitment (joined late,
     * or pre-H11 history) is never marked either.
     */
    private static final AtomicLong WITHHOLDING_DETECTED = new AtomicLong();
    /** pos_state service + key prefix for the durable withholding markers. */
    static final String WITHHOLDING_SERVICE = "randao";
    static final String WITHHOLDING_PREFIX = "withheld_";
    /**
     * Bound on the replay memo below: a (boundary, store) is recorded once, so
     * the per-slot seed-cache hit does not re-read every marker row.
     *
     * <p>DB stores are keyed by their catalog/schema string (stable across the
     * per-call wrapper). Other stores use an identity map, not
     * {@code identityHashCode} in a string — a 32-bit hash can collide and
     * would silently skip a diagnostic write.
     */
    private static final java.util.Set<String> WITHHOLDING_REPLAYED_DB =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Map<BlockStoreInterface, java.util.Set<String>> WITHHOLDING_REPLAYED_OTHER =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());
    private static final int WITHHOLDING_REPLAYED_MAX = 8_192;

    /**
     * The commit–reveal seed is a pure function of the boundary block and its
     * ancestry (which the boundary hash commits to), so it is memoized by
     * (boundary epoch, boundary hash, slots-per-epoch). This keeps the per-slot
     * election from re-walking the attestation lookup for every check.
     *
     * <p>The WITHHOLDING set is memoized with it so a second store in the same
     * JVM (an embedded relay, a second chain context) still gets its own
     * diagnostic rows on a cache hit. It is never read by consensus.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, CommitRevealCacheEntry>
            COMMIT_REVEAL_SEED_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int COMMIT_REVEAL_SEED_CACHE_MAX = 4_096;

    /** Cached seed plus the withholding evidence derived while computing it. */
    private static final class CommitRevealCacheEntry {
        final byte[] seed;
        final java.util.List<String> withholding;

        CommitRevealCacheEntry(byte[] seed, java.util.List<String> withholding) {
            this.seed = seed;
            this.withholding = withholding;
        }
    }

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
        // 2026-12-21 review item 32: always use the same material. Preferring
        // the compact seed when present meant a key-format upgrade changed the
        // derived secret for every epoch, turning old commitments into a false
        // withholding slash. The ML-DSA private key is the stable identity; the
        // seed is only a fallback for a key that cannot expose it.
        byte[] mldsa = validatorKey.getMLDSAPrivateKey();
        if (mldsa != null && mldsa.length > 0) {
            return mldsa;
        }
        String seedHex = validatorKey.getPrivateKeySeedAsHex();
        return seedHex == null || seedHex.isEmpty() ? null : Utils.HEX.decode(seedHex);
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
        if (reveal == null || reveal.length != AttestationData.MAX_RANDAO_FIELD_BYTES
                || commitment == null || commitment.length != AttestationData.MAX_RANDAO_FIELD_BYTES
                || validatorPubkey == null || validatorPubkey.length == 0) {
            return false;
        }
        byte[] expected = randaoCommitment(reveal, validatorPubkey, epoch);
        return MessageDigest.isEqual(expected, commitment);
    }

    /**
     * 2026-12-23 decision 3: the validator's fixed proposer RANDAO root secret.
     * It is derived from the validator key material and its public key, so the
     * validator cannot choose a value at proposal time. The matching commitment
     * is published in its on-chain STAKE record.
     */
    public static byte[] proposerReveal(byte[] validatorSeed, byte[] validatorPubkey) {
        if (validatorSeed == null || validatorSeed.length == 0
                || validatorPubkey == null || validatorPubkey.length == 0) {
            throw new IllegalArgumentException("proposer RANDAO reveal needs validator key material");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_PROPOSER_SECRET_DOMAIN);
            writeFramed(dos, validatorSeed);
            writeFramed(dos, validatorPubkey);
            dos.flush();
            return sha256(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** {@code H("randao-proposer-commit" || reveal || pubkey)}. */
    public static byte[] proposerCommitmentForReveal(byte[] reveal, byte[] validatorPubkey) {
        if (reveal == null || reveal.length != AttestationData.MAX_RANDAO_FIELD_BYTES
                || validatorPubkey == null || validatorPubkey.length == 0) {
            throw new IllegalArgumentException("proposer RANDAO commitment needs a 32-byte reveal and pubkey");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_PROPOSER_COMMIT_DOMAIN);
            writeFramed(dos, reveal);
            writeFramed(dos, validatorPubkey);
            dos.flush();
            return sha256(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** The commitment a validator publishes in its STAKE record for {@code key}. */
    public static byte[] proposerCommitment(PQKey validatorKey) {
        if (validatorKey == null || validatorKey.getPubKey() == null) {
            return null;
        }
        byte[] seed = validatorSeedMaterial(validatorKey);
        if (seed == null || seed.length == 0) {
            return null;
        }
        return proposerCommitmentForReveal(proposerReveal(seed, validatorKey.getPubKey()),
                validatorKey.getPubKey());
    }

    public static byte[] proposerCommitment(byte[] validatorSeed, byte[] validatorPubkey) {
        return proposerCommitmentForReveal(proposerReveal(validatorSeed, validatorPubkey), validatorPubkey);
    }

    /** True when {@code reveal} is the preimage committed by a stake-registered commitment. */
    public static boolean proposerRevealMatches(byte[] reveal, byte[] commitment, byte[] validatorPubkey) {
        if (reveal == null || reveal.length != AttestationData.MAX_RANDAO_FIELD_BYTES
                || commitment == null || commitment.length != AttestationData.MAX_RANDAO_FIELD_BYTES
                || validatorPubkey == null || validatorPubkey.length == 0) {
            return false;
        }
        byte[] expected = proposerCommitmentForReveal(reveal, validatorPubkey);
        return MessageDigest.isEqual(expected, commitment);
    }

    /**
     * Deterministic reveal for a bootstrap/genesis-seed validator whose stake
     * record carries no commitment. It adds a mandatory, non-optional per-block
     * contribution without inventing a secret the chain never committed to.
     */
    public static byte[] bootstrapProposerReveal(byte[] validatorPubkey, long slot) {
        if (validatorPubkey == null || validatorPubkey.length == 0) {
            return null;
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_PROPOSER_BOOTSTRAP_DOMAIN);
            writeFramed(dos, validatorPubkey);
            dos.writeLong(slot);
            dos.flush();
            return sha256(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The RANDAO commitment of a validator record: the explicit field when
     * present, else the commitment carried by its origin STAKE block. Missing
     * stake ancestry is a transient read failure, never "uncommitted".
     */
    public static byte[] proposerCommitmentFor(StakeRecord record, BlockStoreInterface store) {
        if (record == null) {
            return null;
        }
        byte[] explicit = record.getRandaoCommitment();
        if (explicit != null) {
            // A present but malformed commitment is never "no commitment":
            // accepting the bootstrap reveal for it would let a committed
            // validator bypass its committed preimage on this node only.
            if (explicit.length != AttestationData.MAX_RANDAO_FIELD_BYTES) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "validator proposer commitment has invalid length " + explicit.length);
            }
            return explicit;
        }
        if (record.getBlockHash() == null) {
            // Only a genesis seed with no STAKE block is genuinely uncommitted.
            return null;
        }
        if (store == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "validator proposer commitment stake block is not readable: "
                            + record.getBlockHash());
        }
        net.bigtai.core.Block stakeBlock;
        try {
            stakeBlock = store.get(record.getBlockHash());
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "validator proposer commitment stake block is not readable", e);
        }
        if (stakeBlock == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "validator proposer commitment stake block is not available: "
                            + record.getBlockHash());
        }
        byte[] commitment = StakeService.randaoCommitmentFromStakeBlock(stakeBlock);
        if (commitment != null && commitment.length != AttestationData.MAX_RANDAO_FIELD_BYTES) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "validator proposer commitment has invalid length " + commitment.length);
        }
        return commitment;
    }

    /**
     * The mandatory per-block proposer reveal for a new proposal. A committed
     * validator reveals its fixed preimage; an uncommitted bootstrap seed uses
     * the deterministic bootstrap reveal. Returns null when the key cannot
     * satisfy the recorded commitment (the proposer must not build the block).
     */
    public static byte[] proposerRevealForProposal(StakeRecord record, PQKey proposerKey, long slot,
            BlockStoreInterface store) {
        if (record == null || record.getPubkey() == null) {
            return null;
        }
        byte[] commitment = proposerCommitmentFor(record, store);
        if (commitment == null) {
            // H2: only a configured genesis seed with NO STAKE block may use
            // the deterministic bootstrap reveal. A record that names a STAKE
            // block without a commitment is malformed (post-cut STAKEs are
            // committed) and can never build a proposal.
            if (record.getBlockHash() != null) {
                return null;
            }
            return bootstrapProposerReveal(record.getPubkey(), slot);
        }
        if (proposerKey == null || proposerKey.getPubKey() == null
                || !java.util.Arrays.equals(proposerKey.getPubKey(), record.getPubkey())) {
            return null;
        }
        byte[] seed = validatorSeedMaterial(proposerKey);
        if (seed == null || seed.length == 0) {
            return null;
        }
        byte[] reveal = proposerReveal(seed, record.getPubkey());
        return proposerRevealMatches(reveal, commitment, record.getPubkey()) ? reveal : null;
    }

    /**
     * Verify the beacon's mandatory per-block proposer reveal against the
     * elected validator record. A committed validator must supply the preimage
     * of its stake commitment. An uncommitted genesis-seed record must supply
     * the deterministic bootstrap reveal; omission and any other value are
     * invalid.
     */
    public static boolean verifyProposerReveal(StakeRecord record, SlotData sd, BlockStoreInterface store) {
        if (record == null || record.getPubkey() == null || sd == null) {
            return false;
        }
        byte[] reveal = sd.getProposerReveal();
        byte[] commitment = proposerCommitmentFor(record, store);
        if (commitment != null) {
            return proposerRevealMatches(reveal, commitment, record.getPubkey());
        }
        // H2: a record with a STAKE block is not an uncommitted bootstrap seed.
        // Never accept the public deterministic reveal for it.
        if (record.getBlockHash() != null) {
            return false;
        }
        if (reveal == null || reveal.length != AttestationData.MAX_RANDAO_FIELD_BYTES) {
            return false;
        }
        byte[] expected = bootstrapProposerReveal(record.getPubkey(), sd.getSlot());
        return expected != null && MessageDigest.isEqual(reveal, expected);
    }

    /**
     * H11 missing-reveal offence (2026-12-02): {@code prev} is a signed
     * attestation carrying a commitment for {@code prev.targetEpoch + 1}, and
     * {@code cur} is a signed attestation by the SAME validator targeting that
     * next epoch whose reveal is absent, or present but not the commitment's
     * preimage.
     *
     * <p>This is a COMPLETE proof from the two signatures alone. It does not
     * need the chain-inclusion set, and it cannot be manufactured by a
     * censoring proposer: an honest validator always writes the reveal for the
     * epoch it attests (the secret is derived from its key material, so a key
     * that can sign can always reveal), and a validator whose only boundary
     * attestation was censored left no signed empty-reveal attestation to use
     * as evidence.
     *
     * <p>A validator that holds no prior commitment (joined this epoch, or a
     * pre-H11 attestation with no commitment) is never an offender. The two
     * attestations must belong to the same validator; callers that accept a
     * proof from the network must also check {@code authentic} on both.
     *
     * <p>This is the full-slash form approved on 2026-12-02: it routes through
     * {@code BLOCKTYPE_SLASHING}, so it uses the existing confiscate/eject and
     * reorg-revert machinery rather than a new, unproven transition path.
     */
    public static boolean isWithholding(AttestationData prev, AttestationData cur) {
        if (prev == null || cur == null
                || prev.getValidatorPubkey() == null || cur.getValidatorPubkey() == null
                || prev.getValidatorPubkey().length == 0 || cur.getValidatorPubkey().length == 0) {
            return false;
        }
        if (!java.util.Arrays.equals(prev.getValidatorPubkey(), cur.getValidatorPubkey())) {
            return false;
        }
        // The commitment targets the NEXT epoch; a different pair is unrelated.
        if (cur.getTargetEpoch() < 0 || cur.getTargetEpoch() != prev.getTargetEpoch() + 1) {
            return false;
        }
        byte[] commitment = prev.getRandaoCommitment();
        if (commitment == null || commitment.length == 0) {
            return false; // nothing was promised: not an offence
        }
        byte[] reveal = cur.getRandaoReveal();
        if (reveal == null || reveal.length == 0) {
            return true; // signed the epoch it committed to, with no reveal
        }
        return !randaoRevealMatches(reveal, commitment, cur.getValidatorPubkey(), cur.getTargetEpoch());
    }

    /** Test/ops visibility: reveals rejected by the commitment check since JVM start. */
    public static long invalidRevealCount() {
        return INVALID_REVEALS.get();
    }

    /**
     * Ops visibility: distinct (boundary epoch, validator) withholding
     * detections in this JVM. Detection only — no consensus rule reads it.
     */
    public static long withholdingCount() {
        return WITHHOLDING_DETECTED.get();
    }

    /** Durable marker key for one validator's withholding at {@code boundaryEpoch}. */
    static String withholdingKey(long boundaryEpoch, String pubkeyHex) {
        return WITHHOLDING_PREFIX + String.format("%010d", boundaryEpoch) + "_" + pubkeyHex;
    }

    /**
     * The validators marked as withholding at {@code boundaryEpoch} on this
     * node, from the durable markers. Diagnostic only; a fresh node that has
     * not derived the seed yet has no rows.
     */
    public static java.util.Set<String> withheldAtBoundary(long boundaryEpoch, BlockStoreInterface store) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        if (store == null || boundaryEpoch < 0) {
            return out;
        }
        String prefix = withholdingKey(boundaryEpoch, "");
        try {
            Map<String, byte[]> rows = store.getPosStateByServicePrefix(WITHHOLDING_SERVICE, prefix);
            if (rows != null) {
                for (String key : rows.keySet()) {
                    if (key != null && key.startsWith(prefix) && key.length() > prefix.length()) {
                        out.add(key.substring(prefix.length()));
                    }
                }
            }
        } catch (Exception e) {
            log.debug("H11: withholding marker read failed for epoch {}: {}", boundaryEpoch, e.getMessage());
        }
        return out;
    }

    /**
     * Persists the withholding evidence for one boundary. Entries are
     * {@code hexPubkey|reason} so the seed cache can replay them for a second
     * store without re-walking the ancestry. The memo keyed by
     * {@code (seed cache key, store)} makes the replay a no-op after the first
     * time, so the per-slot cache hit does not re-read every marker row.
     */
    private static void recordWithholding(String cacheKey, long boundaryEpoch,
            java.util.List<String> entries, BlockStoreInterface store) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        if (!firstReplay(cacheKey, store)) {
            return;
        }
        for (String entry : entries) {
            if (entry == null || entry.isEmpty()) {
                continue;
            }
            int sep = entry.indexOf('|');
            String pk = sep < 0 ? entry : entry.substring(0, sep);
            boolean invalid = sep >= 0 && "invalid".equals(entry.substring(sep + 1));
            noteWithholding(boundaryEpoch, pk, invalid, store);
        }
    }

    /**
     * True the first time this (seed cache key, store) pair is seen. DB stores
     * are matched by catalog/schema; every other store by identity, so two
     * distinct in-memory stores never share a memo entry.
     */
    private static boolean firstReplay(String cacheKey, BlockStoreInterface store) {
        Object storeKey = CasperService.storeKey(store);
        if (storeKey instanceof String dbKey) {
            String key = cacheKey + "@db:" + dbKey;
            if (!WITHHOLDING_REPLAYED_DB.add(key)) {
                return false;
            }
            if (WITHHOLDING_REPLAYED_DB.size() > WITHHOLDING_REPLAYED_MAX) {
                WITHHOLDING_REPLAYED_DB.clear();
                WITHHOLDING_REPLAYED_DB.add(key);
            }
            return true;
        }
        synchronized (WITHHOLDING_REPLAYED_OTHER) {
            java.util.Set<String> seen = WITHHOLDING_REPLAYED_OTHER.computeIfAbsent(store,
                    k -> new java.util.HashSet<>());
            if (WITHHOLDING_REPLAYED_OTHER.size() > WITHHOLDING_REPLAYED_MAX) {
                WITHHOLDING_REPLAYED_OTHER.clear();
                seen = WITHHOLDING_REPLAYED_OTHER.computeIfAbsent(store,
                        k -> new java.util.HashSet<>());
            }
            return seen.add(cacheKey);
        }
    }

    /**
     * Records one withholding marker. Never throws: a diagnostic write must not
     * fail seed derivation or election. The marker is idempotent per key (the
     * seed is memoized per boundary, so this normally runs once per boundary).
     *
     * @param invalidReveal true when a reveal was present but did not match the
     *                      commitment, false when the reveal was simply empty
     */
    private static void noteWithholding(long boundaryEpoch, String pubkeyHex, boolean invalidReveal,
            BlockStoreInterface store) {
        String key = withholdingKey(boundaryEpoch, pubkeyHex);
        boolean newlyRecorded = false;
        try {
            if (store.getPosState(WITHHOLDING_SERVICE, key) == null) {
                store.savePosState(WITHHOLDING_SERVICE, key,
                        (invalidReveal ? "invalid" : "empty").getBytes(StandardCharsets.UTF_8));
                newlyRecorded = true;
            }
        } catch (Exception e) {
            log.debug("H11: withholding marker write failed for epoch {}: {}", boundaryEpoch, e.getMessage());
            return;
        }
        if (newlyRecorded) {
            WITHHOLDING_DETECTED.incrementAndGet();
            log.warn("H11: validator {} withheld its RANDAO reveal for epoch {} ({})",
                    shortPubkey(Utils.HEX.decode(pubkeyHex)), boundaryEpoch,
                    invalidReveal ? "invalid reveal" : "empty reveal");
        }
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
     * boundary beacon's hash on the SAME ancestry. The production entry point
     * NEVER falls back to a chain-independent deterministic seed: if the anchor
     * has no derivable reward-chainlength fact or the fixed ancestry cannot be
     * read, it raises a missing-dependency deferral. A pre-genesis/bootstrap
     * caller must explicitly select {@link #selectionMixForSlot}.
     */
    public static byte[] seedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot, long slotsPerEpoch,
            BlockStoreInterface store) {
        if (ancestryAnchor == null || store == null || slotsPerEpoch <= 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "election seed ancestry is unavailable");
        }
        byte[] chainSeed = electionSeedForAncestry(ancestryAnchor, slot, slotsPerEpoch, store, true);
        if (chainSeed == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "election seed has no chain-derived value for anchor "
                            + ancestryAnchor.getHash());
        }
        return chainSeed;
    }

    /**
     * H11 commit–reveal: the chain-derived election seed, or {@code null} when the
     * ancestry cannot reach the boundary at all. Slashing-evidence verification
     * uses this strict form so a missing chain fact fails closed instead of
     * selecting a proposer from a node-local value.
     */
    public static byte[] electionSeedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        return electionSeedForAncestry(ancestryAnchor, slot, slotsPerEpoch, store, false);
    }

    private static byte[] electionSeedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store, boolean strictMissingAncestry) {
        if (ancestryAnchor == null || store == null || slotsPerEpoch <= 0) {
            return null;
        }
        // 2026-12-23 review item 5: the boundary is a fixed position on the
        // CHAIN axis derived from the ancestry anchor itself. It never consults
        // the slot-selected boundary block, so skipped slots, a different
        // boundary block and boundary offsets cannot move the epoch or anchors.
        long anchorChainlength;
        try {
            anchorChainlength = rewardChainlength(ancestryAnchor, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "election seed ancestry chainlength is not derivable", e);
        }
        if (anchorChainlength < 0) {
            if (strictMissingAncestry) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "election seed ancestry has no reward chainlength at "
                                + ancestryAnchor.getHash());
            }
            return null;
        }
        // The commit/reveal epoch is fixed on the CHAIN axis, capped by the
        // requested slot's epoch so a lagging node's earlier slot uses the
        // same historical seed, and never read from a slot-selected boundary
        // block's chainlength.
        //
        // H1: the highest boundary epoch whose whole reveal window
        // [B*S, (B+1)*S) is available on this ancestry is:
        //     max B = floor((anchorChainlength + 1) / S) - 1
        // At the last position of a chain epoch (anchorChainlength = (B+1)*S-1)
        // the old `anchorChainlength / S` term dropped the epoch and picked
        // B-1, so a boundary-offset shift at that exact edge changed the seed.
        long anchorEpoch = anchorChainlength / slotsPerEpoch;
        long slotEpoch = slot >= 0 ? slot / slotsPerEpoch : anchorEpoch + 1L;
        long availableBoundaryEpoch = Math.floorDiv(anchorChainlength + 1L, slotsPerEpoch) - 1L;
        long commitRevealEpoch = Math.min(slotEpoch - 2L, availableBoundaryEpoch);
        long voteAnchorChainlength = commitRevealEpoch >= 0
                ? safeMultiply(commitRevealEpoch + 1L, slotsPerEpoch) : -1L;
        long checkpointChainlength = commitRevealEpoch >= 0
                ? safeMultiply(commitRevealEpoch, slotsPerEpoch) - 2L : 0L;
        if (checkpointChainlength < 0) {
            checkpointChainlength = 0;
        }
        net.bigtai.core.Block voteAnchor = commitRevealEpoch >= 0
                ? blockAtOrBelowChainlength(ancestryAnchor, Math.max(0L, voteAnchorChainlength - 1L),
                        slotsPerEpoch, store, strictMissingAncestry)
                : null;
        net.bigtai.core.Block checkpointAnchor = blockAtOrBelowChainlength(ancestryAnchor,
                checkpointChainlength, slotsPerEpoch, store, strictMissingAncestry);
        if (voteAnchor != null) {
            // The voteAnchor is the block at chainlength (B+1)*S - 1. Include it
            // in the fold: reveal collection accepts the whole [B*S, (B+1)*S)
            // window, and starting from its parent silently dropped the last
            // eligible reveal position.
            byte[] mixed = commitRevealSeedAtBoundary(commitRevealEpoch, voteAnchor.getHash(),
                    slotsPerEpoch, store);
            if (mixed != null) {
                return mixed;
            }
        }
        // Fallback: hash a FIXED ancestor before the boundary and its parent,
        // never the boundary or current block hash (both can be chosen by their
        // proposer). The checkpoint anchor is selected on fixed chain history
        // at chainlength max(0, B*S - 2); early/legacy ancestry uses genesis.
        if (checkpointAnchor != null) {
            // 2026-12-23 decision 3: mix the mandatory per-beacon proposer
            // reveals on the fixed boundary window into the fallback seed too,
            // so a no-attestation ancestry still carries every beacon's
            // committed proposer entropy. Legacy fixture chains with no reveal
            // keep the exact old preimage.
            List<ProposerRevealEntry> proposerReveals = commitRevealEpoch >= 0 && voteAnchor != null
                    ? collectProposerRevealEntries(voteAnchor, commitRevealEpoch, slotsPerEpoch, store)
                    : List.of();
            if (hasProposerReveal(proposerReveals)) {
                try {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    DataOutputStream dos = new DataOutputStream(baos);
                    dos.write(RANDAO_PROPOSER_SEED_DOMAIN);
                    dos.write(checkpointAnchor.getHash().getBytes());
                    dos.writeLong(commitRevealEpoch);
                    appendProposerRevealEntries(dos, proposerReveals);
                    dos.flush();
                    return Sha256Hash.of(baos.toByteArray()).getBytes();
                } catch (IOException e) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "proposer reveal fallback seed encoding failed", e);
                }
            }
            byte[] preimage = new byte[RANDAO_FALLBACK_DOMAIN.length + 32 + 8];
            System.arraycopy(RANDAO_FALLBACK_DOMAIN, 0, preimage, 0, RANDAO_FALLBACK_DOMAIN.length);
            System.arraycopy(checkpointAnchor.getHash().getBytes(), 0, preimage,
                    RANDAO_FALLBACK_DOMAIN.length, 32);
            java.nio.ByteBuffer.wrap(preimage, RANDAO_FALLBACK_DOMAIN.length + 32, 8)
                    .putLong(commitRevealEpoch);
            return Sha256Hash.of(preimage).getBytes();
        }
        return null;
    }

    /** One beacon's proposer reveal at a fixed chain position. */
    record ProposerRevealEntry(long chainlength, byte[] reveal) {
    }

    private static boolean hasProposerReveal(List<ProposerRevealEntry> entries) {
        if (entries == null) {
            return false;
        }
        for (ProposerRevealEntry e : entries) {
            if (e != null && e.reveal() != null && e.reveal().length > 0) {
                return true;
            }
        }
        return false;
    }

    private static void appendProposerRevealEntries(DataOutputStream dos,
            List<ProposerRevealEntry> entries) throws IOException {
        if (entries == null) {
            return;
        }
        for (ProposerRevealEntry e : entries) {
            if (e == null) {
                continue;
            }
            dos.writeLong(e.chainlength());
            writeFramed(dos, e.reveal() == null ? new byte[0] : e.reveal());
        }
    }

    /**
     * Collect the mandatory per-beacon proposer reveals in chain epochs
     * {@code [boundaryEpoch, boundaryEpoch + 1)} on {@code anchor}'s reward
     * ancestry. Every beacon in that fixed chain-position window contributes
     * one entry (empty when a legacy/uncommitted beacon carried none), in
     * ascending chainlength order, independent of any proposer's attestation
     * inclusion choices. Missing reward ancestry defers rather than silently
     * deriving a partial reveal set.
     */
    static List<ProposerRevealEntry> collectProposerRevealEntries(net.bigtai.core.Block anchor,
            long boundaryEpoch, long slotsPerEpoch, BlockStoreInterface store) {
        List<ProposerRevealEntry> entries = new ArrayList<>();
        if (anchor == null || store == null || slotsPerEpoch <= 0 || boundaryEpoch < 0) {
            return entries;
        }
        long lower;
        long upper;
        try {
            lower = Math.multiplyExact(boundaryEpoch, slotsPerEpoch);
            upper = Math.multiplyExact(boundaryEpoch + 1L, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            return entries;
        }
        net.bigtai.core.Block cursor = anchor;
        int steps = 0;
        java.util.HashSet<Sha256Hash> visited = new java.util.HashSet<>();
        while (cursor != null && steps++ < MAX_BOUNDARY_WALK && visited.add(cursor.getHash())) {
            if (cursor.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            long chainlength = rewardChainlength(cursor, store);
            if (chainlength < 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "proposer reveal ancestry chainlength is not derivable at " + cursor.getHash());
            }
            if (chainlength < lower) {
                break;
            }
            if (chainlength < upper) {
                byte[] reveal = null;
                try {
                    byte[] candidate = SlotDataCodec.proposerRevealOf(cursor);
                    if (candidate != null
                            && candidate.length == AttestationData.MAX_RANDAO_FIELD_BYTES) {
                        reveal = candidate;
                    }
                } catch (java.io.IOException parseFailure) {
                    // A malformed SlotData on the ancestry would make peers
                    // derive different seeds; fail closed instead of silently
                    // substituting an empty contribution.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "proposer reveal SlotData is malformed at " + cursor.getHash(), parseFailure);
                }
                entries.add(new ProposerRevealEntry(chainlength, reveal == null ? new byte[0] : reveal));
            }
            Sha256Hash prev = rewardPrevHash(cursor);
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                break;
            }
            net.bigtai.core.Block parent;
            try {
                parent = store.get(prev);
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "proposer reveal ancestry read failed at " + prev, e);
            }
            if (parent == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "proposer reveal ancestry block is missing at " + prev);
            }
            cursor = parent;
        }
        entries.sort(java.util.Comparator.comparingLong(ProposerRevealEntry::chainlength)
                .thenComparing(e -> Utils.HEX.encode(e.reveal())));
        return entries;
    }

    private static long safeMultiply(long left, long right) {
        try {
            return Math.multiplyExact(left, right);
        } catch (ArithmeticException overflow) {
            return -1L;
        }
    }

    /**
     * The reward-chain block at the highest chainlength at or below
     * {@code targetChainlength} on {@code ancestryAnchor}'s ancestry.
     */
    private static net.bigtai.core.Block blockAtOrBelowChainlength(net.bigtai.core.Block ancestryAnchor,
            long targetChainlength, long slotsPerEpoch, BlockStoreInterface store,
            boolean strictMissingAncestry) {
        if (ancestryAnchor == null || store == null || targetChainlength < 0) {
            return null;
        }
        net.bigtai.core.Block cursor = ancestryAnchor;
        int steps = 0;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        boolean first = true;
        while (cursor != null && steps++ < MAX_BOUNDARY_WALK && visited.add(cursor.getHash())) {
            if (cursor.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                return cursor;
            }
            long chainlength;
            try {
                chainlength = rewardChainlength(cursor, store);
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "seed ancestor chainlength read failed", e);
            }
            if (chainlength < 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "seed ancestor chainlength is not derivable for " + cursor.getHash());
            }
            if (chainlength <= targetChainlength) {
                if (first && chainlength < targetChainlength) {
                    // The requested fixed position is ahead of this (short)
                    // ancestry. Use its already-fixed reward parent rather than
                    // the block currently being proposed/verified; a missing
                    // parent is missing chain state and must defer.
                    if (cursor.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                        return cursor;
                    }
                    Sha256Hash parentHash = rewardPrevHash(cursor);
                    if (parentHash != null && !Sha256Hash.ZERO_HASH.equals(parentHash)) {
                        net.bigtai.core.Block parent;
                        try {
                            parent = store.get(parentHash);
                        } catch (Exception e) {
                            throw new net.bigtai.server.data.TransientCheckException(
                                    "seed parent ancestor read failed", e);
                        }
                        if (parent == null) {
                            if (strictMissingAncestry) {
                                throw new net.bigtai.server.data.TransientCheckException(
                                        "seed parent ancestor is missing at " + parentHash);
                            }
                            return null;
                        }
                        return parent;
                    }
                    if (strictMissingAncestry) {
                        throw new net.bigtai.server.data.TransientCheckException(
                                "seed ancestor has no reward parent at "
                                        + cursor.getHash());
                    }
                    return null;
                }
                return cursor;
            }
            first = false;
            Sha256Hash prev = rewardPrevHash(cursor);
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                if (strictMissingAncestry) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "seed ancestor chain ended before fixed position "
                                    + targetChainlength + " at " + cursor.getHash());
                }
                return null;
            }
            try {
                cursor = store.get(prev);
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "seed ancestor walk failed at " + prev, e);
            }
            if (cursor == null) {
                if (strictMissingAncestry) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "seed ancestor block is missing at " + prev);
                }
                return null;
            }
        }
        throw new net.bigtai.server.data.TransientCheckException(
                "seed ancestor walk exceeded its bound");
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
        CommitRevealCacheEntry cached = COMMIT_REVEAL_SEED_CACHE.get(cacheKey);
        if (cached != null) {
            recordWithholding(cacheKey, boundaryEpoch, cached.withholding, store);
            return cached.seed;
        }
        net.bigtai.core.Block boundary;
        try {
            boundary = store.get(boundaryHash);
        } catch (Exception e) {
            // H1 (2026-12-09 review): a read failure is missing chain state, not
            // "no commit/reveal set" (which changes the election seed).
            throw new net.bigtai.server.data.TransientCheckException(
                    "commit/reveal boundary read failed", e);
        }
        if (boundary == null) {
            return null;
        }
        // The supplied block is the fixed CHAIN-AXIS top of the collection
        // window and is INCLUDED in the fold (it can carry the last eligible
        // reveal at chainlength (B+1)*S - 1). It is never the current block or
        // a boundary block selected by slot.
        net.bigtai.core.Block anchor = boundary;
        if (anchor == null || anchor.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
            return null; // genesis / no pre-boundary ancestry: chain fallback
        }
        // FAIL CLOSED ON A GAP: walk the reward ancestry down past epoch B-1.
        // A node missing one of these blocks must not derive a partial set (or
        // cache it); it falls back to the chain boundary until it has synced.
        if (!preBoundaryAncestryComplete(anchor, boundaryEpoch, slotsPerEpoch, store)) {
            return null;
        }
        CommitRevealVotes votes;
        try {
            votes = collectCommitRevealVotes(anchor, boundaryEpoch, slotsPerEpoch, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // VAL-N15: an incomplete inclusion walk changes the seed. Defer.
            throw new net.bigtai.server.data.TransientCheckException(
                    "commit/reveal inclusion walk failed", e);
        }
        if (votes == null || votes.commitments.isEmpty()) {
            return null;
        }
        Map<String, byte[]> commitments = votes.commitments;
        Map<String, byte[]> reveals = votes.reveals;
        // Validators with an INCLUDED attestation targeting the boundary epoch.
        // Only these can be withholding: absence of a boundary vote is the
        // censorship/offline case and must never become evidence.
        java.util.Set<String> boundaryVoters = votes.boundaryVoters;

        // The checkpoint term is derived from an EARLIER fixed epoch boundary,
        // never from the boundary block or its parent: varying either must not
        // move the randomness.
        long anchorChainlength = rewardChainlength(anchor, store);
        long checkpointEpoch = Math.max(0L, boundaryEpoch - 1L);
        Sha256Hash checkpoint = anchorChainlength >= 0
                ? CasperService.epochBoundaryHash(checkpointEpoch, anchor.getHash(), anchorChainlength,
                        slotsPerEpoch, store)
                : null;
        if (checkpoint == null) {
            // Missing earlier fixed ancestry: fail/defer rather than substituting
            // the selected window/boundary block hash, which its proposer controls.
            return null;
        }

        List<String> sorted = new ArrayList<>(commitments.keySet());
        Collections.sort(sorted);
        List<String> withholding = new ArrayList<>();
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(RANDAO_CR_DOMAIN);
            dos.write(checkpoint.getBytes());
            for (String pk : sorted) {
                byte[] pubkey = Utils.HEX.decode(pk);
                byte[] commitment = commitments.get(pk);
                byte[] reveal = reveals.get(pk);
                boolean revealValid = reveal != null
                        && randaoRevealMatches(reveal, commitment, pubkey, boundaryEpoch);
                if (reveal != null && !revealValid) {
                    INVALID_REVEALS.incrementAndGet();
                    log.debug("H11: ignoring invalid RANDAO reveal for validator {} epoch {}",
                            shortPubkey(pubkey), boundaryEpoch);
                }
                // DETECTION ONLY (no consensus read): a commitment-bearing
                // validator that signed an included boundary attestation without
                // a valid reveal. A validator with no included boundary vote is
                // skipped by boundaryVoters, so censorship is not evidence.
                if (!revealValid && boundaryVoters.contains(pk)) {
                    withholding.add(pk + "|" + (reveal != null ? "invalid" : "empty"));
                }
                writeFramed(dos, pubkey);
                writeFramed(dos, commitment);
                writeFramed(dos, revealValid ? reveal : new byte[0]);
            }
            // 2026-12-23 decision 3: one mandatory reveal per beacon on the
            // fixed chain-position boundary window, independent of which
            // attestations this proposer chose to include.
            List<ProposerRevealEntry> proposerReveals = collectProposerRevealEntries(
                    anchor, boundaryEpoch, slotsPerEpoch, store);
            if (hasProposerReveal(proposerReveals)) {
                dos.write(RANDAO_PROPOSER_SEED_DOMAIN);
                appendProposerRevealEntries(dos, proposerReveals);
            }
            dos.flush();
            byte[] seed = Sha256Hash.of(baos.toByteArray()).getBytes();
            if (COMMIT_REVEAL_SEED_CACHE.size() >= COMMIT_REVEAL_SEED_CACHE_MAX) {
                COMMIT_REVEAL_SEED_CACHE.clear();
            }
            COMMIT_REVEAL_SEED_CACHE.put(cacheKey, new CommitRevealCacheEntry(seed, withholding));
            recordWithholding(cacheKey, boundaryEpoch, withholding, store);
            return seed;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 2026-12-22 review item 10: collect the commit/reveal set for
     * {@code boundaryEpoch} with the embedding position available.
     *
     * <p>A commitment for {@code B} is carried by an attestation targeting
     * {@code B-1}. It only enters the seed when it was embedded below
     * {@code B*S} (the shared {@link CasperService#commitmentEmbeddingAllowed} predicate):
     * otherwise the proposer of the boundary's parent could withhold its
     * commitment, wait for other reveals, and then back-date a vote that grinds
     * the seed. Late commitments are IGNORED here, never rejected in block
     * validation — rejecting the honest boundary vote stalled finality.
     *
     * <p>Both commitments and reveals are read from the ordered
     * {@link CasperService.VoteFoldResult} selected view (first copy valid at
     * its embedding position, with the fold's justified-source, canonical
     * checkpoint and equivocation rules). A copy ignored by the fold can
     * therefore neither contribute a commitment nor suppress a later valid
     * reveal. The last eligibility checks below remain the RANDAO-specific
     * chain-axis windows; they never reselect among copies.
     */
    static CommitRevealVotes collectCommitRevealVotes(net.bigtai.core.Block anchor,
            long boundaryEpoch, long slotsPerEpoch, BlockStoreInterface store) {
        CommitRevealVotes votes = new CommitRevealVotes();
        if (anchor == null || store == null || slotsPerEpoch <= 0) {
            return votes;
        }
        // Consume the one materialized branch-local vote set (every copy with
        // its exact embedding position) and its ordered fold. This guarantees
        // RANDAO selects the same copies/order as finality, voters, rewards,
        // leaks and slashing (justified source, canonical checkpoints,
        // first-valid-copy and equivocation exclusion).
        CasperService.IncludedVotes included = CasperService.materialized(
                CasperService.includedAttestationsFrom(anchor.getHash(), store, slotsPerEpoch));
        long anchorChainlength = rewardChainlength(anchor, store);
        if (anchorChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "RANDAO anchor chainlength is not derivable for " + anchor.getHash());
        }
        // Use the SAME branch-local justified fold as finality: persisted
        // justification seeds, canonical ancestry boundaries and the ordered
        // first-valid-copy selection. A fresh seed {0} over a bounded walk
        // loses every commitment/reveal once the boundary epoch is older than
        // the walk window because source checkpoints are no longer justified.
        CasperService.VoteFoldResult fold = CasperService.voteFoldOnAncestry(
                anchor.getHash(), anchorChainlength, included, anchor.getHash(),
                slotsPerEpoch, store);
        long revealLower;
        long revealUpper;
        try {
            revealLower = Math.multiplyExact(boundaryEpoch, slotsPerEpoch);
            revealUpper = Math.multiplyExact(boundaryEpoch + 1L, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            return votes;
        }
        for (CasperService.VoteCopy copy : fold.selected().orderedCopies()) {
            AttestationData att = copy.att;
            if (att == null || att.getValidatorPubkey() == null
                    || att.getValidatorPubkey().length == 0) {
                continue;
            }
            long embeddingChainlength = copy.embeddingChainlength;
            if (embeddingChainlength < 0) {
                continue;
            }
            String pk = Utils.HEX.encode(att.getValidatorPubkey());
            if (att.getTargetEpoch() == boundaryEpoch - 1) {
                byte[] commitment = att.getRandaoCommitment();
                if (commitment == null
                        || commitment.length != AttestationData.MAX_RANDAO_FIELD_BYTES) {
                    continue;
                }
                if (!CasperService.commitmentEmbeddingAllowed(embeddingChainlength,
                        att.getTargetEpoch(), true, slotsPerEpoch)) {
                    continue;
                }
                if (!votes.commitments.containsKey(pk)) {
                    votes.commitments.put(pk, commitment);
                    votes.commitmentSlots.put(pk, att.getSlot());
                    votes.commitmentEmbeddings.put(pk, embeddingChainlength);
                }
            } else if (att.getTargetEpoch() == boundaryEpoch) {
                // Reveal eligibility is a CHAIN-AXIS window: the vote for
                // epoch B must be embedded inside chain epochs [B, B+1).
                if (embeddingChainlength < revealLower || embeddingChainlength >= revealUpper) {
                    continue;
                }
                votes.boundaryVoters.add(pk);
                byte[] reveal = att.getRandaoReveal();
                // First accepted copy per validator/target epoch wins.
                if (reveal != null
                        && reveal.length == AttestationData.MAX_RANDAO_FIELD_BYTES
                        && !votes.reveals.containsKey(pk)) {
                    votes.reveals.put(pk, reveal);
                    votes.revealSlots.put(pk, att.getSlot());
                }
            }
        }
        return votes;
    }

    /** Per-boundary commit/reveal set, with the ordering fields used to pick one copy. */
    static final class CommitRevealVotes {
        final Map<String, byte[]> commitments = new HashMap<>();
        final Map<String, Long> commitmentSlots = new HashMap<>();
        final Map<String, Long> commitmentEmbeddings = new HashMap<>();
        final Map<String, byte[]> reveals = new HashMap<>();
        final Map<String, Long> revealSlots = new HashMap<>();
        final java.util.Set<String> boundaryVoters = new java.util.HashSet<>();
    }

    /**
     * Earliest embedding wins (a replayed vote cannot replace the first copy),
     * then earliest slot, then the smaller field bytes.
     */
    private static boolean preferFirst(long embeddingChainlength, long slot, byte[] value,
            Long currentEmbedding, Long currentSlot, byte[] currentValue) {
        if (currentValue == null) {
            return true;
        }
        if (embeddingChainlength != currentEmbedding) {
            return embeddingChainlength < currentEmbedding;
        }
        if (slot != currentSlot) {
            return slot < currentSlot;
        }
        return compareBytes(value, currentValue) < 0;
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
     * a block whose CHAIN epoch is below {@code boundaryEpoch - 1} (or to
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
            long cursorChainlength = rewardChainlength(cursor, store);
            if (cursorChainlength < 0) {
                // VAL-N15: an unreadable position is missing chain state; treating
                // it as "incomplete" changed the seed on this node only.
                throw new net.bigtai.server.data.TransientCheckException(
                        "commit/reveal ancestry position is not derivable for "
                                + cursor.getHashAsString());
            }
            if (cursorChainlength / slotsPerEpoch < boundaryEpoch - 1) {
                return true;
            }
            Sha256Hash prev = rewardPrevHash(cursor);
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "commit/reveal ancestry ends before the boundary at "
                                + cursor.getHashAsString());
            }
            try {
                cursor = store.get(prev);
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "commit/reveal ancestry walk failed at " + prev, e);
            }
        }
        throw new net.bigtai.server.data.TransientCheckException(
                "commit/reveal ancestry walk did not reach the boundary epoch");
    }

    private static long rewardChainlength(net.bigtai.core.Block block, BlockStoreInterface store) {
        if (block == null) {
            return -1L;
        }
        Exception readFailure = null;
        try {
            long chainlength = store.getRewardChainLength(block.getHash());
            if (chainlength >= 0) {
                return chainlength;
            }
        } catch (Exception e) {
            readFailure = e;
        }
        try {
            return new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData()).getChainlength();
        } catch (Exception parseFailure) {
            if (readFailure != null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "reward chainlength is not readable at " + block.getHash(), readFailure);
            }
            if (block.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_BEACON
                    && block.getTransactions() != null && !block.getTransactions().isEmpty()) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "reward chainlength is not derivable at " + block.getHash(), parseFailure);
            }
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
     * The newest beacon at or below {@code boundarySlotEpoch} on
     * {@code ancestryAnchor}'s reward ancestry. The seat-snapshot writer uses
     * this to locate the boundary beacon that froze the previous epoch's
     * lease state, so seat transitions chain across branch-keyed snapshots.
     */
    public static Sha256Hash boundaryHashAtOrBelowSlotEpoch(net.bigtai.core.Block ancestryAnchor,
            long boundarySlotEpoch, long slotsPerEpoch, BlockStoreInterface store) {
        if (boundarySlotEpoch < 0 || ancestryAnchor == null || store == null) {
            return null;
        }
        return boundaryHashAtEpoch(ancestryAnchor, boundarySlotEpoch, slotsPerEpoch, store);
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
                // H1 (2026-12-09 review): an unreadable ancestry block is missing
                // chain state, not "no boundary" (which changes the seed).
                throw new net.bigtai.server.data.TransientCheckException(
                        "boundary ancestry read failed", e);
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
