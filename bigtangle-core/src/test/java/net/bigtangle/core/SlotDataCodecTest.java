package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import net.bigtangle.params.MainNetParams;
import net.bigtangle.utils.Json;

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
        a.setBlsPubkey(bytes(48));
        a.setSignature(bytes(96));
        return a;
    }

    private static SlotData slotData(List<AttestationData> atts) {
        SlotData sd = new SlotData(21_656_544L, 2_707_068L, 1, hash());
        sd.setRandaoReveal(bytes(96));
        sd.setDagStateRoot(hash());
        sd.setAttestationRoot(hash());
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
        assertArrayEquals(sd.getProposerSignature(), back.getProposerSignature());
        assertEquals(sd.getFeePool(), back.getFeePool());
        assertEquals(3, back.getAttestations().size());
        for (int i = 0; i < 3; i++) {
            AttestationData a = sd.getAttestations().get(i);
            AttestationData b = back.getAttestations().get(i);
            assertEquals(a.getMessageHash(), b.getMessageHash());
            assertArrayEquals(a.getValidatorPubkey(), b.getValidatorPubkey());
            assertArrayEquals(a.getSignature(), b.getSignature());
        }
    }

    @Test
    public void nullFieldsRoundTrip() throws IOException {
        SlotData sd = new SlotData(5, 0, 0, null);
        SlotData back = SlotDataCodec.decodeCompact(SlotDataCodec.encodeCompact(sd));
        assertEquals(sd.getMessageHash(), back.getMessageHash());
        assertNull(back.getAttestations());
        assertNull(back.getRandaoReveal());
        assertNull(back.getParentHash());
    }

    @Test
    public void unknownAttesterIsRejected() throws IOException {
        byte[] encoded = SlotDataCodec.encodeCompact(slotData(List.of(attestation(bytes(2592)))));
        assertThrows(IOException.class, () -> SlotDataCodec.decodeCompact(encoded));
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
    public void classFollowsActivationHeight() {
        MainNetParams p = new MainNetParams() {
            @Override
            public long compactSlotDataHeight() {
                return 100;
            }
        };
        assertEquals(SlotDataCodec.CLASS_JSON, SlotDataCodec.classFor(p, 99));
        assertEquals(SlotDataCodec.CLASS_COMPACT, SlotDataCodec.classFor(p, 100));
    }

    @Test
    public void acceptsLegacyJsonBelowCompatibilityFloor() {
        MainNetParams p = new MainNetParams() {
            @Override
            public long compactSlotDataHeight() {
                return 0;
            }
        };
        assertEquals(180_000L, p.legacySlotDataAcceptedBelowHeight());
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_JSON, p, 160_343));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_COMPACT, p, 160_343));
        assertFalse(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_JSON, p, 180_000));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_COMPACT, p, 180_000));
        assertFalse(SlotDataCodec.acceptsClass("NotSlotData", p, 160_343));
    }

    @Test
    public void socialLikeActivationRaisesCompatibilityFloor() {
        MainNetParams p = new MainNetParams() {
            @Override
            public long compactSlotDataHeight() {
                return 205_000;
            }
        };
        assertEquals(205_000L, p.legacySlotDataAcceptedBelowHeight());
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_JSON, p, 204_999));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_COMPACT, p, 204_999));
        assertFalse(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_JSON, p, 205_000));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_COMPACT, p, 205_000));
    }
}
