package net.bigtai.crypto.pq;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;

/**
 * Fixed PQ signature policy: ML-DSA-87 is mandatory, SLH-DSA is an OPTIONAL
 * backstop that is verified whenever it is present.
 *
 * <p>The dual-suite activation height was removed on 2026-12-02 (D7): it was a
 * node-local input (`-Dnet.bigtai.pq.dualActivationHeight` for transactions,
 * `NetworkParameters` for the proposer path), so two nodes could disagree on
 * whether an SLH-DSA signature was mandatory. The policy is now a constant of
 * the code, not configuration: no height, no property, no network parameter.
 */
class PQSignaturePolicyTest {

    private static final byte[] FILL_ML = new byte[32];
    private static final byte[] FILL_SLH = new byte[32];
    private static final String REMOVED_PROPERTY = "net.bigtai.pq.dualActivationHeight";

    static {
        java.util.Arrays.fill(FILL_ML, (byte) 0x01);
        java.util.Arrays.fill(FILL_SLH, (byte) 0x02);
    }

    private static final byte[] SIGNING_HASH =
            Sha256Hash.hash("proposer-header".getBytes(StandardCharsets.UTF_8));

    @AfterEach
    void clearRemovedProperty() {
        System.clearProperty(REMOVED_PROPERTY);
    }

    private static PQSignatureProvider provider() {
        return new BcPQSignatureProvider();
    }

    /** Dual proposer key (ML-DSA-87 + SLH-DSA-SHA2-256s). */
    private static PQKey dualKey() {
        return PQKey.fromSeeds(FILL_ML, FILL_SLH);
    }

    /** ML-DSA-87 only proposer key. */
    private static PQKey mlOnlyKey() {
        return PQKey.fromMLDSA(FILL_ML);
    }

    @Test
    void genesisPubMatchesMLDSAOnlySeed() {
        PQKey expected = PQKey.fromMLDSA(FILL_ML);
        byte[] genesisPub = Utils.HEX.decode(TestParams.get().getGenesisPub());
        assertTrue(PQScriptUtils.isPQPubkey(genesisPub), "genesis must be a PQ pubkey");
        KeyBundle bundle = PQScriptUtils.extractKeyBundle(genesisPub);
        assertNull(bundle.getEntry(PQConstants.ALG_SLH_DSA_SHA2_256S),
                "genesis must not carry an SLH-DSA entry (ML-DSA-87 only)");
        assertNotNull(bundle.getEntry(PQConstants.ALG_ML_DSA_87));
        assertArrayEquals(expected.getKeyBundle().getEntry(PQConstants.ALG_ML_DSA_87).publicKey(),
                bundle.getEntry(PQConstants.ALG_ML_DSA_87).publicKey());
    }

    /**
     * The removed system property must have no effect: even with it set, an
     * ML-DSA-only proposer verifies. This is the regression guard for the
     * node-local input D7 removes.
     */
    @Test
    void theRemovedActivationPropertyNoLongerRequiresSlhDsa() {
        System.setProperty(REMOVED_PROPERTY, "0");
        TestParams params = new TestParams();

        Block block = proposerBlock(params, 0, mlOnlyKey(), false);
        assertTrue(block.verifyProposer(),
                "ML-DSA-87 only must verify; the activation height must not exist as an input");

        Block high = proposerBlock(params, Long.MAX_VALUE, mlOnlyKey(), false);
        assertTrue(high.verifyProposer(),
                "no chain height may turn the optional SLH-DSA backstop into a requirement");
    }

    @Test
    void dualKeyWithBothSignaturesVerifies() {
        Block block = proposerBlock(new TestParams(), 42, dualKey(), true);
        assertTrue(block.verifyProposer(), "a dual-signed block must verify");
    }

    @Test
    void dualKeyWithoutSlhIsStillAccepted() {
        Block block = proposerBlock(new TestParams(), 42, dualKey(), false);
        assertTrue(block.verifyProposer(),
                "SLH-DSA is optional: dropping it is not a downgrade the chain rejects");
    }

    @Test
    void aPresentSlhSignatureIsStillVerified() {
        PQKey key = dualKey();
        PQSignatureProvider p = provider();
        Block b = proposerBlock(new TestParams(), 1, key, true);
        // Replace the SLH-DSA signature with a signature over a different hash.
        List<SignatureBundle.Entry> entries = new ArrayList<>();
        byte[] signingHash = b.computeProposerSigningHash();
        byte[] mlMsg = PQScriptUtils.domainSeparatedHash(signingHash, PQConstants.MLDSA_SIG_DOMAIN);
        entries.add(new SignatureBundle.Entry(PQConstants.ALG_ML_DSA_87,
                p.sign(PQConstants.ALG_ML_DSA_87, key.getMLDSAPrivateKey(), mlMsg)));
        byte[] wrongSlh = PQScriptUtils.domainSeparatedHash(SIGNING_HASH, PQConstants.SLHDSA_SIG_DOMAIN);
        entries.add(new SignatureBundle.Entry(PQConstants.ALG_SLH_DSA_SHA2_256S,
                p.sign(PQConstants.ALG_SLH_DSA_SHA2_256S, key.getSLHDSAPrivateKey(), wrongSlh)));
        b.setProposerSignatureBundle(new SignatureBundle(entries).serialize());

        assertFalse(b.verifyProposer(),
                "an SLH-DSA signature that is present must be checked, not ignored");
    }

    /**
     * A malformed SLH-DSA entry (present but not a valid signature) must be a
     * rejection, not an exception that a caller can accidentally treat as
     * "not present". Both verification passes must reach the same verdict; the
     * result is a pure function of the bytes, so every node agrees.
     */
    @Test
    void aMalformedSlhSignatureIsRejectedDeterministically() {
        PQKey key = dualKey();
        PQSignatureProvider p = provider();
        Block b = proposerBlock(new TestParams(), 1, key, true);
        byte[] signingHash = b.computeProposerSigningHash();
        byte[] mlMsg = PQScriptUtils.domainSeparatedHash(signingHash, PQConstants.MLDSA_SIG_DOMAIN);
        List<SignatureBundle.Entry> entries = new ArrayList<>();
        entries.add(new SignatureBundle.Entry(PQConstants.ALG_ML_DSA_87,
                p.sign(PQConstants.ALG_ML_DSA_87, key.getMLDSAPrivateKey(), mlMsg)));
        entries.add(new SignatureBundle.Entry(PQConstants.ALG_SLH_DSA_SHA2_256S,
                new byte[] { 1, 2, 3, 4 }));
        b.setProposerSignatureBundle(new SignatureBundle(entries).serialize());

        assertFalse(b.verifyProposer(), "a present-but-malformed SLH-DSA signature is invalid");
        assertFalse(b.verifyProposer(), "the same bytes must reach the same verdict on every pass");
    }

    @Test
    void pqKeyDefaultSignatureIsMLDSAOnly() {
        PQKey dual = dualKey();
        Sha256Hash input = Sha256Hash.wrap(SIGNING_HASH);

        SignatureBundle byDefault = dual.sign(input);
        assertNotNull(byDefault.getEntry(PQConstants.ALG_ML_DSA_87));
        assertNull(byDefault.getEntry(PQConstants.ALG_SLH_DSA_SHA2_256S),
                "the default signature is ML-DSA only");

        SignatureBundle withBackstop = dual.sign(input, true);
        assertNotNull(withBackstop.getEntry(PQConstants.ALG_ML_DSA_87));
        assertNotNull(withBackstop.getEntry(PQConstants.ALG_SLH_DSA_SHA2_256S));

        assertNull(mlOnlyKey().sign(input, true).getEntry(PQConstants.ALG_SLH_DSA_SHA2_256S),
                "an ML-DSA-only key can never produce an SLH-DSA signature");
    }

    private static Block proposerBlock(TestParams params, long height, PQKey key, boolean includeSlh) {
        Block b = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        b.setHeight(height);
        b.setProposerKeyBundle(key.getKeyBundleBytes());
        byte[] signingHash = b.computeProposerSigningHash();
        PQSignatureProvider p = provider();
        List<SignatureBundle.Entry> entries = new ArrayList<>();
        byte[] mlMsg = PQScriptUtils.domainSeparatedHash(signingHash, PQConstants.MLDSA_SIG_DOMAIN);
        entries.add(new SignatureBundle.Entry(PQConstants.ALG_ML_DSA_87,
                p.sign(PQConstants.ALG_ML_DSA_87, key.getMLDSAPrivateKey(), mlMsg)));
        if (includeSlh) {
            byte[] slhMsg = PQScriptUtils.domainSeparatedHash(signingHash, PQConstants.SLHDSA_SIG_DOMAIN);
            entries.add(new SignatureBundle.Entry(PQConstants.ALG_SLH_DSA_SHA2_256S,
                    p.sign(PQConstants.ALG_SLH_DSA_SHA2_256S, key.getSLHDSAPrivateKey(), slhMsg)));
        }
        b.setProposerSignatureBundle(new SignatureBundle(entries).serialize());
        return b;
    }
}
