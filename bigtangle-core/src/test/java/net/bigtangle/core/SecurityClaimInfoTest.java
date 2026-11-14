package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

public class SecurityClaimInfoTest {

    private SecurityClaimInfo sample() {
        SecurityClaimInfo c = new SecurityClaimInfo();
        c.setActionId("action-1");
        c.setClaimType(SecurityClaimType.DIVIDEND.name());
        c.setAddressHash("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff");
        c.setAmount(new BigInteger("100"));
        c.setPayoutTokenId("hkd-x");
        c.setPayoutAmount(new BigInteger("100"));
        c.setProof(List.of("aa", "bb"));
        return c;
    }

    @Test
    public void roundTrip() throws Exception {
        SecurityClaimInfo a = sample();
        SecurityClaimInfo b = new SecurityClaimInfo().parse(a.toByteArray());
        assertArrayEquals(a.toByteArray(), b.toByteArray());
        assertEquals(a.getActionId(), b.getActionId());
        assertEquals(a.getClaimType(), b.getClaimType());
        assertEquals(a.getAddressHash(), b.getAddressHash());
        assertEquals(a.getAmount(), b.getAmount());
        assertEquals(a.getProof(), b.getProof());
    }

    @Test
    public void nullifierIsDeterministic() {
        SecurityClaimInfo a = sample();
        SecurityClaimInfo b = sample();
        assertEquals(a.computeNullifier(), b.computeNullifier());
        b.setAmount(new BigInteger("101"));
        assertEquals(a.computeNullifier(), b.computeNullifier());
        b.setClaimType(SecurityClaimType.COUPON.name());
        org.junit.jupiter.api.Assertions.assertNotEquals(a.computeNullifier(), b.computeNullifier());
        SecurityClaimInfo c = sample();
        c.setAddressHash("ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100");
        org.junit.jupiter.api.Assertions.assertNotEquals(a.computeNullifier(), c.computeNullifier());
        c.setActionId("action-2");
        org.junit.jupiter.api.Assertions.assertNotEquals(a.computeNullifier(), c.computeNullifier());
    }
}
