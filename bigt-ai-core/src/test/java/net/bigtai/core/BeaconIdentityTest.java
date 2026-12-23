package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.ProtocolException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.TestParams;
import net.bigtai.params.NetworkParameters;

/** Review 2026-12-23 item 3: one canonical beacon identity, never two. */
class BeaconIdentityTest {

    private Block beacon(TestParams params, Block parent) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), 1L);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(1L, 0L, 0L, parent.getHash());
        sd.setAttestations(new java.util.ArrayList<>());
        sd.setAttestationRoot(Sha256Hash.ZERO_HASH);
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static void setVersion(Block block, long version) throws Exception {
        java.lang.reflect.Field f = Block.class.getDeclaredField("version");
        f.setAccessible(true);
        f.setLong(block, version);
        block.invalidateTransactionHashes();
    }

    @Test
    void identityIsStableAcrossSigningAndReload() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = beacon(params, genesis);
        Sha256Hash before = b.getHash();

        SlotData sd = SlotDataCodec.of(b);
        // Arbitrary signature bytes: identity zeroes the SlotData signature.
        sd.setProposerSignature(new byte[] { 1, 2, 3, 4, 5 });
        Transaction slotTx = null;
        for (Transaction tx : b.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                slotTx = tx;
                break;
            }
        }
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        b.invalidateTransactionHashes();
        assertEquals(before, b.getHash(), "re-signing the same semantic beacon keeps one ID");

        Block reloaded = params.getDefaultSerializer().makeBlock(b.unsafeBitcoinSerialize());
        assertEquals(before, reloaded.getHash(), "stored/reloaded beacon preserves its ID");
    }

    @Test
    void reloadPreservesIdentityWithoutTheAttesterKeyIndexed() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = beacon(params, genesis);
        SlotData sd = SlotDataCodec.of(b);
        AttestationData att = new AttestationData();
        att.setSlot(1L);
        att.setEpoch(0L);
        att.setSourceEpoch(0L);
        att.setTargetEpoch(0L);
        att.setValidatorPubkey(Sha256Hash.of("unindexed-attester".getBytes()).getBytes());
        sd.setAttestations(new java.util.ArrayList<>(java.util.List.of(att)));
        sd.setAttestationRoot(Sha256Hash.of("root".getBytes()));
        Transaction slotTx = null;
        for (Transaction tx : b.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                slotTx = tx;
                break;
            }
        }
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        b.invalidateTransactionHashes();
        Sha256Hash id = b.getHash();
        Block reloaded = params.getDefaultSerializer().makeBlock(b.unsafeBitcoinSerialize());
        assertEquals(id, reloaded.getHash(),
                "identity must not depend on resolving attester keys during reload");
    }

    @Test
    void nonMinimalHeaderEncodingIsRejectedBeforeAdmission() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = beacon(params, genesis);
        byte[] raw = b.unsafeBitcoinSerialize();
        // Header: version4 + three hashes96 + time8 + reward8 = 116, then the
        // block-type length VarInt (16). Re-encode it non-minimally as fd 10 00.
        int typeLenOffset = 4 + 32 * 3 + 8 + 8;
        byte[] variant = new byte[raw.length + 2];
        System.arraycopy(raw, 0, variant, 0, typeLenOffset);
        variant[typeLenOffset] = (byte) 0xfd;
        variant[typeLenOffset + 1] = 0x10;
        variant[typeLenOffset + 2] = 0x00;
        System.arraycopy(raw, typeLenOffset + 1, variant, typeLenOffset + 3,
                raw.length - typeLenOffset - 1);
        assertThrows(ProtocolException.class,
                () -> params.getDefaultSerializer().makeBlock(variant));
    }

    @Test
    void trailingBodyBytesAreRejectedBeforeAdmission() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = beacon(params, genesis);
        byte[] raw = b.unsafeBitcoinSerialize();
        byte[] padded = java.util.Arrays.copyOf(raw, raw.length + 1);
        padded[raw.length] = 0;
        assertThrows(ProtocolException.class,
                () -> params.getDefaultSerializer().makeBlock(padded),
                "a block with trailing body framing bytes must not parse as the original block");
        byte[] paddedMore = java.util.Arrays.copyOf(raw, raw.length + 3);
        paddedMore[raw.length] = 1;
        paddedMore[raw.length + 1] = 2;
        paddedMore[raw.length + 2] = 3;
        assertThrows(ProtocolException.class,
                () -> params.getDefaultSerializer().makeBlock(paddedMore));
    }

    @Test
    void aNonCanonicalSlotDataTransactionCarrierIsRejectedBeforeIdentity() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = beacon(params, genesis);
        Sha256Hash canonicalId = b.getHash();

        Transaction slotTx = null;
        for (Transaction tx : b.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                slotTx = tx;
                break;
            }
        }
        // Alter a carrier field that is outside the SlotData payload: the
        // canonical rebuilt transaction ignores it, so without a carrier check
        // this variant would share the canonical beacon identity.
        slotTx.setLockTime(123_456_789L);
        slotTx.resetHash();
        b.invalidateTransactionHashes();

        final Transaction slotCarrier = slotTx;
        assertNull(BeaconCommitment.computeIdentity(b),
                "a non-canonical SlotData carrier has no beacon identity");
        assertThrows(IllegalStateException.class, b::getHash,
                "a non-canonical carrier must not alias the canonical beacon hash");
        byte[] raw = b.unsafeBitcoinSerialize();
        assertThrows(ProtocolException.class,
                () -> params.getDefaultSerializer().makeBlock(raw),
                "parse must reject the non-canonical SlotData carrier before assigning an identity");
        slotCarrier.setLockTime(0L);
        slotCarrier.resetHash();
        b.invalidateTransactionHashes();
        assertEquals(canonicalId, b.getHash(),
                "restoring the canonical carrier restores the single canonical identity");
    }

    @Test
    void unusedHeaderProposerFieldsDoNotCreateABeaconIdentityVariant() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = beacon(params, genesis);
        setVersion(b, NetworkParameters.BLOCK_VERSION_GENESIS + 1);
        Sha256Hash before = b.getHash();

        // A version-2 beacon with the legacy header bundle fields absent still
        // verifies: the beacon's authority is its SlotData commitment.
        assertDoesNotThrow(b::verifyHeader,
                "a beacon must not require unused legacy header proposer bundles");

        // Carrying arbitrary bundle bytes must not change the consensus
        // identity, and the header verifier must reject the beacon over them.
        b.setProposerKeyBundle(new byte[] { 1, 2, 3 });
        b.setProposerSignatureBundle(new byte[] { 4, 5, 6 });
        b.invalidateTransactionHashes();
        assertEquals(before, b.getHash(),
                "unused header proposer bundles must not create a second beacon identity");
        assertThrows(VerificationException.class, b::verifyHeader,
                "a beacon carrying unused header proposer bundles must be rejected");
    }
}
