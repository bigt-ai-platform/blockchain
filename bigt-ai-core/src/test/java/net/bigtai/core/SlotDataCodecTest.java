package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import net.bigtai.params.MainNetParams;
import net.bigtai.params.TestParams;
import net.bigtai.utils.Json;

public class SlotDataCodecTest {

    private static final Random RND = new Random(42);

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        RND.nextBytes(b);
        return b;
    }

    private static Sha256Hash hash() {
        return Sha256Hash.wrap(bytes(32));
    }

    private static AttestationData attestation(byte[] validatorPubkey) {
        AttestationData a = new AttestationData();
        a.setSlot(21_656_544L);
        a.setEpoch(2_707_068L);
        a.setSourceEpoch(2_707_066L);
        a.setTargetEpoch(2_707_067L);
        a.setBeaconBlockHash(hash());
        a.setSourceCheckpoint(hash());
        a.setTargetCheckpoint(hash());
        a.setValidatorPubkey(validatorPubkey);
        a.setSignature(bytes(96));
        a.setRandaoCommitment(bytes(32));
        a.setRandaoReveal(bytes(32));
        return a;
    }

    private static SlotData slotData(List<AttestationData> atts) {
        SlotData sd = new SlotData(21_656_544L, 2_707_068L, 1, hash());
        sd.setDagStateRoot(hash());
        sd.setAttestationRoot(hash());
        sd.setSnapshotCommitment(hash());
        sd.setFeePool(7);
        sd.setProposerSignature(bytes(4627));
        sd.setAttestations(atts);
        return sd;
    }

    @Test
    public void roundTripKeepsEverySignedHash() throws IOException {
        byte[] v1 = bytes(2592);
        byte[] v2 = bytes(2592);
        ValidatorPubkeyIndex.register(v1);
        ValidatorPubkeyIndex.register(v2);
        SlotData sd = slotData(List.of(attestation(v1), attestation(v2), attestation(v1)));

        SlotData back = SlotDataCodec.decodeCompact(SlotDataCodec.encodeCompact(sd));

        assertEquals(sd.getMessageHash(), back.getMessageHash());
        assertEquals(sd.getSnapshotCommitment(), back.getSnapshotCommitment());
        assertArrayEquals(sd.getProposerSignature(), back.getProposerSignature());
        assertEquals(sd.getFeePool(), back.getFeePool());
        assertEquals(3, back.getAttestations().size());
        for (int i = 0; i < 3; i++) {
            AttestationData a = sd.getAttestations().get(i);
            AttestationData b = back.getAttestations().get(i);
            assertEquals(a.getMessageHash(), b.getMessageHash());
            assertArrayEquals(a.getValidatorPubkey(), b.getValidatorPubkey());
            assertArrayEquals(a.getSignature(), b.getSignature());
            assertArrayEquals(a.getRandaoCommitment(), b.getRandaoCommitment());
            assertArrayEquals(a.getRandaoReveal(), b.getRandaoReveal());
        }
    }

    @Test
    public void nullFieldsRoundTrip() throws IOException {
        SlotData sd = new SlotData(5, 0, 0, null);
        SlotData back = SlotDataCodec.decodeCompact(SlotDataCodec.encodeCompact(sd));
        assertEquals(sd.getMessageHash(), back.getMessageHash());
        assertNull(back.getAttestations());
        assertNull(back.getParentHash());
    }

    @Test
    public void anUnindexedAttesterDefersInsteadOfRejecting() throws IOException {
        // VAL-N4: a local index miss is missing state; a peer with the key
        // accepts the block, so the decoder must signal a deferral.
        ValidatorPubkeyIndex.clear();
        byte[] encoded = SlotDataCodec.encodeCompact(slotData(List.of(attestation(bytes(2593)))));
        assertThrows(PubkeyLookupException.class, () -> SlotDataCodec.decodeCompact(encoded));
    }

    @Test
    public void slotOfReadsTheSlotWithoutResolvingAttesterKeys() throws IOException {
        ValidatorPubkeyIndex.clear();
        SlotData sd = slotData(List.of(attestation(bytes(2593))));
        sd.setProposerReveal(bytes(32));
        byte[] encoded = SlotDataCodec.encodeCompact(sd);
        assertThrows(PubkeyLookupException.class, () -> SlotDataCodec.decodeCompact(encoded));
        assertEquals(21_656_544L, SlotDataCodec.slotOf(encoded),
                "reading the slot must not depend on a node-local pubkey index");
        assertArrayEquals(sd.getProposerReveal(), SlotDataCodec.proposerReveal(encoded),
                "structural readers must skip the snapshotCommitment field and keep alignment");
    }

    @Test
    public void snapshotCommitmentRoundTripsAndChangesTheMessageHash() throws IOException {
        SlotData sd = new SlotData(5, 0, 0, null);
        sd.setAttestationRoot(Sha256Hash.ZERO_HASH);
        Sha256Hash commitment = Sha256Hash.of("boundary-commitment".getBytes());
        sd.setSnapshotCommitment(commitment);
        SlotData back = SlotDataCodec.decodeCompact(SlotDataCodec.encodeCompact(sd));
        assertEquals(commitment, back.getSnapshotCommitment());
        assertTrue(back.hasNonZeroSnapshotCommitment());

        SlotData zero = new SlotData(5, 0, 0, null);
        zero.setAttestationRoot(Sha256Hash.ZERO_HASH);
        assertNotEquals(zero.getMessageHash(), sd.getMessageHash(),
                "snapshotCommitment must enter SlotData.getMessageHash()");
    }

    @Test
    public void version5FramesAreRejected() throws IOException {
        byte[] encoded = SlotDataCodec.encodeCompact(slotData(List.of()));
        byte[] v5 = encoded.clone();
        v5[0] = 5;
        assertThrows(IOException.class, () -> SlotDataCodec.decodeCompact(v5));
        assertThrows(IOException.class, () -> SlotDataCodec.proposerReveal(v5));
        assertThrows(IOException.class, () -> SlotDataCodec.slotOf(v5));
        assertThrows(IOException.class, () -> SlotDataCodec.requireCanonicalCompact(v5));
    }

    @Test
    public void commitmentEntersBeaconCommitmentViaCopyAndCodec() throws IOException {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo(genesis.getHash(), new HashSet<>(), 1L);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        beacon.addTransaction(rewardTx);

        SlotData sd = new SlotData(1L, 0L, 0L, genesis.getHash());
        sd.setAttestationRoot(Sha256Hash.ZERO_HASH);
        Sha256Hash commitment = Sha256Hash.of("boundary-commitment".getBytes());
        sd.setSnapshotCommitment(commitment);
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));

        SlotData copy = sd.copyWithoutProposerSignature();
        assertEquals(commitment, copy.getSnapshotCommitment(),
                "copyWithoutProposerSignature must preserve snapshotCommitment");
        Sha256Hash committed = BeaconCommitment.compute(beacon, sd);
        Sha256Hash uncommitted = BeaconCommitment.compute(beacon, zeroCommitmentCopy(sd));
        assertNotEquals(committed, uncommitted,
                "snapshotCommitment must change the beacon commitment");
        assertNotEquals(
                SlotDataCodec.toTransaction(params, copy).getHash(),
                SlotDataCodec.toTransaction(params, zeroCommitmentCopy(sd)).getHash(),
                "the commitment must be carried by the canonical compact transaction");
    }

    private static SlotData zeroCommitmentCopy(SlotData sd) {
        SlotData zero = sd.copyWithoutProposerSignature();
        zero.setSnapshotCommitment(Sha256Hash.ZERO_HASH);
        return zero;
    }

    @Test
    public void canonicalizePreservesSnapshotCommitment() throws IOException {
        TestParams params = new TestParams();
        SlotData committed = slotData(List.of());
        byte[] committedBytes = SlotDataCodec.encodeCompact(committed);
        SlotData zero = committed.copyWithoutProposerSignature();
        zero.setSnapshotCommitment(Sha256Hash.ZERO_HASH);
        zero.setProposerSignature(committed.getProposerSignature());
        byte[] zeroBytes = SlotDataCodec.encodeCompact(zero);

        SlotDataCodec.requireCanonicalCompact(committedBytes);
        Sha256Hash committedIdentity =
                SlotDataCodec.transactionHashWithZeroProposerSignature(params, committedBytes);
        Sha256Hash zeroIdentity =
                SlotDataCodec.transactionHashWithZeroProposerSignature(params, zeroBytes);
        assertTrue(committedIdentity != null && zeroIdentity != null);
        assertNotEquals(committedIdentity, zeroIdentity,
                "canonicalizeWithZeroProposerSignature must copy snapshotCommitment into zeroed output");
    }

    @Test
    public void trailingBytesAreRejected() throws IOException {
        byte[] encoded = SlotDataCodec.encodeCompact(new SlotData(5, 0, 0, null));
        byte[] padded = java.util.Arrays.copyOf(encoded, encoded.length + 1);
        assertThrows(IOException.class, () -> SlotDataCodec.decodeCompact(padded));
    }

    @Test
    public void compactIsMuchSmallerThanJson() throws IOException {
        byte[] v1 = bytes(2592);
        ValidatorPubkeyIndex.register(v1);
        SlotData sd = slotData(List.of(attestation(v1), attestation(v1), attestation(v1)));
        int json = Json.jsonmapper().writeValueAsBytes(sd).length;
        int compact = SlotDataCodec.encodeCompact(sd).length;
        assertTrue(compact * 3 < json, "compact " + compact + " vs json " + json);
    }

    @Test
    public void bridgeCheckpointSidecarSignatureSurvivesCompactEncoding() throws IOException {
        TestParams params = new TestParams();
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        long epoch = 1L;
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch,
                params.getSlotsPerEpoch()));
        a.setEpoch(epoch);
        a.setSourceEpoch(0L);
        a.setTargetEpoch(1L);
        a.setBeaconBlockHash(hash());
        a.setSourceCheckpoint(hash());
        a.setTargetCheckpoint(hash());
        a.setValidatorPubkey(key.getPubKey());
        a.setRandaoCommitment(bytes(32));
        a.setRandaoReveal(bytes(32));
        a.setBridgeCheckpointSignature(bytes(4627));
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        assertTrue(a.authentic(params), "the signed fixture must be authentic");

        byte[] encoded = SlotDataCodec.encodeCompact(slotData(List.of(a)));
        // Exercises the structural parsers (proposer reveal + canonicality).
        SlotDataCodec.requireCanonicalCompact(encoded);
        SlotDataCodec.proposerReveal(encoded);

        SlotData back = SlotDataCodec.decodeCompact(encoded);
        AttestationData decoded = back.getAttestations().get(0);
        assertEquals(a.getMessageHash(), decoded.getMessageHash(),
                "the compact encoding must not change the signed message hash");
        assertArrayEquals(a.getBridgeCheckpointSignature(),
                decoded.getBridgeCheckpointSignature());
        assertTrue(decoded.authentic(params),
                "a decoded vote with a bridge sidecar must still verify");
    }

    @Test
    public void onlyCompactClassIsSlotData() throws IOException {
        SlotData sd = new SlotData(5, 0, 0, null);
        Transaction tx = SlotDataCodec.toTransaction(new MainNetParams(), sd);
        assertEquals(SlotDataCodec.CLASS_COMPACT, tx.getDataClassName());
        assertEquals(5, SlotDataCodec.decode(tx).getSlot());
        assertFalse(SlotDataCodec.isSlotData("SlotData"));
        tx.setDataClassName("SlotData");
        assertNull(SlotDataCodec.decode(tx));
    }
}
