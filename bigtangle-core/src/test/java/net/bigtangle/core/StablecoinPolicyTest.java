package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class StablecoinPolicyTest {

    private static byte[] hashOf(String value) {
        return Sha256Hash.hashTwice(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void serializationRoundTrip() {
        List<byte[]> entries = new ArrayList<>();
        entries.add(hashOf("b"));
        entries.add(hashOf("a"));

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid("token-1");
        policy.setPolicyversion(2);
        policy.setPreviousPolicyHash(Sha256Hash.of(new byte[] { 1, 2, 3 }));
        policy.setPaused(true);
        policy.setModeEnum(StablecoinPolicyMode.ALLOWLIST);
        policy.setEntries(entries);
        policy.setListRoot(StablecoinPolicy.computeListRoot(entries));
        policy.setLegalRefHash("legal-ref");

        StablecoinPolicy parsed = new StablecoinPolicy().parseChecked(policy.toByteArray());
        assertEquals(policy.getTokenid(), parsed.getTokenid());
        assertEquals(policy.getPolicyversion(), parsed.getPolicyversion());
        assertEquals(policy.getPreviousPolicyHash(), parsed.getPreviousPolicyHash());
        assertEquals(policy.isPaused(), parsed.isPaused());
        assertEquals(policy.getModeEnum(), parsed.getModeEnum());
        assertEquals(policy.getListRoot(), parsed.getListRoot());
        assertEquals(policy.getLegalRefHash(), parsed.getLegalRefHash());
        assertEquals(2, parsed.getEntries().size());
        assertArrayEquals(entries.get(0), parsed.getEntries().get(0));
        assertArrayEquals(entries.get(1), parsed.getEntries().get(1));
    }

    @Test
    void allowlistDeniesEmptyAndUnknown() {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setModeEnum(StablecoinPolicyMode.ALLOWLIST);
        policy.setEntries(List.of(hashOf("a")));
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));

        assertTrue(policy.isValidList());
        assertTrue(policy.isEligible(hashOf("a")));
        assertFalse(policy.isEligible(hashOf("b")));

        StablecoinPolicy empty = new StablecoinPolicy();
        empty.setModeEnum(StablecoinPolicyMode.ALLOWLIST);
        empty.setEntries(List.of());
        empty.setListRoot(StablecoinPolicy.computeListRoot(empty.getEntries()));
        assertTrue(empty.isValidList());
        assertFalse(empty.isEligible(hashOf("a")));
    }

    @Test
    void denylistAllowsEmpty() {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of(hashOf("blocked")));
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));

        assertTrue(policy.isEligible(hashOf("allowed")));
        assertFalse(policy.isEligible(hashOf("blocked")));
    }

    @Test
    void listMustBeSortedUniqueAndCommitToRoot() {
        byte[] a = hashOf("a");
        byte[] b = hashOf("b");
        List<byte[]> sorted = new ArrayList<>(List.of(a, b));
        sorted.sort(java.util.Arrays::compareUnsigned);

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setEntries(sorted);
        policy.setListRoot(StablecoinPolicy.computeListRoot(sorted));
        assertTrue(policy.isValidList());

        List<byte[]> unsorted = new ArrayList<>(sorted);
        java.util.Collections.reverse(unsorted);
        StablecoinPolicy bad = new StablecoinPolicy();
        bad.setEntries(unsorted);
        bad.setListRoot(StablecoinPolicy.computeListRoot(sorted));
        assertFalse(bad.isValidList());

        StablecoinPolicy duplicate = new StablecoinPolicy();
        duplicate.setEntries(List.of(a, a));
        duplicate.setListRoot(StablecoinPolicy.computeListRoot(List.of(a, a)));
        assertFalse(duplicate.isValidList());
    }
}
