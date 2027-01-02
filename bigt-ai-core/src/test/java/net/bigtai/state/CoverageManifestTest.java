package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Pins the A.13 canonical coverage manifest and its golden vectors. */
public class CoverageManifestTest {

    private static final String FIXTURE_A_HASH =
            "2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045";
    private static final String FIXTURE_B_HASH =
            "4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc";
    private static final String FIXTURE_C_HASH =
            "997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c";

    private static CoverageEntry table(String name) {
        for (CoverageEntries.Base b : CoverageEntries.baseEntries()) {
            if (b.kind() == 1 && b.name().equals(name)) {
                return new CoverageEntry(b.kind(), b.name(), b.classCode(), b.namespace(),
                        b.module(), b.domainTag(), b.windowPolicy(), b.keyEncoding(),
                        b.valueEncoding(), b.atCPredicate(), b.keyColumns(), b.includedColumns(),
                        b.excludedColumns(), b.prefixes());
            }
        }
        throw new IllegalArgumentException("no table entry " + name);
    }

    private static CoverageEntry service(String name) {
        for (CoverageEntries.Base b : CoverageEntries.baseEntries()) {
            if (b.kind() == 2 && b.name().equals(name)) {
                return new CoverageEntry(b.kind(), b.name(), b.classCode(), b.namespace(),
                        b.module(), b.domainTag(), b.windowPolicy(), b.keyEncoding(),
                        b.valueEncoding(), b.atCPredicate(), b.keyColumns(), b.includedColumns(),
                        b.excludedColumns(), b.prefixes());
            }
        }
        throw new IllegalArgumentException("no service entry " + name);
    }

    private static CoverageEntry synthetic(String name) {
        for (CoverageEntries.Base b : CoverageEntries.baseEntries()) {
            if (b.kind() == 3 && b.name().equals(name)) {
                return new CoverageEntry(b.kind(), b.name(), b.classCode(), b.namespace(),
                        b.module(), b.domainTag(), b.windowPolicy(), b.keyEncoding(),
                        b.valueEncoding(), b.atCPredicate(), b.keyColumns(), b.includedColumns(),
                        b.excludedColumns(), b.prefixes());
            }
        }
        throw new IllegalArgumentException("no synthetic entry " + name);
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    @Test
    public void fixtureAIs432Bytes() {
        CoverageManifest m = CoverageManifest.of(Map.of("core", 1, "lookback", 1),
                List.of(table("blocks"), synthetic("lookback:hdrchain")));
        assertEquals(0x00010001, m.schemaVersion());
        assertEquals(432, m.canonicalBytes().length);
        assertEquals(FIXTURE_A_HASH, m.stateCoverageDigestHex());
    }

    @Test
    public void fixtureBIs645BytesWithRowHashAndPosStateContainer() {
        CoverageManifest m = CoverageManifest.of(Map.of("core", 1),
                List.of(table("matching"), table("pos_state"), service("fee")));
        CoverageEntry matching = table("matching");
        assertEquals(matching.includedColumns(), matching.keyColumns());
        assertEquals(List.of("service", "key"), table("pos_state").keyColumns());
        assertEquals(List.of("value"), table("pos_state").includedColumns());
        assertEquals(List.of("id", "service_key_md5"), table("pos_state").excludedColumns());
        assertEquals(645, m.canonicalBytes().length);
        assertEquals(FIXTURE_B_HASH, m.stateCoverageDigestHex());
    }

    @Test
    public void fixtureCIs1260BytesWithMixedServiceAndPrefixes() {
        List<CoverageEntry> entries = new ArrayList<>();
        entries.add(service("pos"));
        for (CoverageEntry e : CoverageEntries.prefixEntries()) {
            if (e.name().startsWith("pos/")) {
                entries.add(e);
            }
        }
        CoverageManifest m = CoverageManifest.of(Map.of("core", 1), entries);
        assertEquals(6, m.entries().size());
        assertEquals(List.of("bridgeburn_", "issuedlock_", "issuedlockinfo_", "slotsight_",
                "usedslot_"), service("pos").prefixes());
        for (CoverageEntry e : m.entries()) {
            if (e.kind() == 4) {
                assertTrue(e.classCode() != CoverageEntry.CLASS_MIXED);
                assertTrue(e.windowPolicy() != CoverageEntry.WINDOW_MIXED);
            }
        }
        assertEquals(1260, m.canonicalBytes().length);
        assertEquals(FIXTURE_C_HASH, m.stateCoverageDigestHex());
    }

    @Test
    public void baselineManifestCoversEveryA8EntryAndPrefix() {
        CoverageManifest m = CoverageManifest.baseline(Map.of("core", 1, "lookback", 1));
        long tables = m.entries().stream().filter(e -> e.kind() == 1).count();
        long services = m.entries().stream().filter(e -> e.kind() == 2).count();
        long synthetics = m.entries().stream().filter(e -> e.kind() == 3).count();
        long prefixes = m.entries().stream().filter(e -> e.kind() == 4).count();
        assertEquals(51, tables, "51 tables (47 baseline + 2 snapshot staging tables"
                + " + social_group_ops + social_group_projection)");
        assertEquals(38, services, "38 services (35 baseline + snapfloor + bridge_certificate"
                + " + bridge_light_client)");
        assertEquals(8, synthetics, "8 synthetic entries (including R17 lookback:floorterm)");
        assertEquals(86, prefixes);
        for (CoverageEntry e : m.entries()) {
            assertFalse(e.namespace().isBlank(), e.name());
            assertFalse(e.module().isBlank(), e.name());
            assertFalse(e.domainTag().isBlank(), e.name());
        }
        byte[] bytes = m.canonicalBytes();
        CoverageManifest decoded = CoverageManifest.decode(bytes);
        assertEquals(m.stateCoverageDigestHex(), decoded.stateCoverageDigestHex());
        assertEquals(bytes.length, decoded.canonicalBytes().length);
    }

    @Test
    public void fixtureFieldsMatchTheirA2A8Sources() {
        CoverageEntry blocks = table("blocks");
        assertEquals(List.of("hash"), blocks.keyColumns());
        assertEquals(List.of("height", "prevblockhash", "prevbranchblockhash", "blocktype",
                "chainlength", "confirmingbeacon", "slot"), blocks.includedColumns());
        assertEquals(List.of("block", "chainlengthlastupdate", "confirmed", "solid", "inserttime"),
                blocks.excludedColumns());
        assertEquals("A.6/A.4/R27", blocks.atCPredicate());
        assertEquals(CoverageEntry.WINDOW_R15, blocks.windowPolicy());

        CoverageEntry matching = table("matching");
        assertEquals(List.of("txhash", "tokenid", "basetokenid", "price", "executedQuantity",
                "inserttime", "blockhash", "chainlength"), matching.includedColumns());
        assertEquals(List.of("id"), matching.excludedColumns());

        CoverageEntry fee = service("fee");
        assertEquals(List.of("key"), fee.keyColumns());
        assertEquals(List.of(), fee.includedColumns());
        assertEquals(CoverageEntry.WINDOW_FULL_STATE, fee.windowPolicy());
        assertEquals("A.1/A.3 (A.7 singleton rules)", fee.valueEncoding());

        CoverageEntry pos = service("pos");
        assertEquals(CoverageEntry.CLASS_MIXED, pos.classCode());
        assertEquals(CoverageEntry.WINDOW_MIXED, pos.windowPolicy());
        assertEquals("A.3/A.7 (Include prefixes); A.3 (Node-local prefix)", pos.keyEncoding());
        assertEquals("A.7 (Include prefixes); A.3 (Node-local prefix)", pos.atCPredicate());
    }

    @Test
    public void tamperedOrInconsistentManifestFailsClosed() {
        // Wrong prefix classification must produce a different digest.
        List<CoverageEntry> entries = new ArrayList<>();
        entries.add(service("pos"));
        for (CoverageEntry e : CoverageEntries.prefixEntries()) {
            if (e.name().startsWith("pos/")) {
                entries.add(e);
            }
        }
        CoverageManifest good = CoverageManifest.of(Map.of("core", 1), entries);
        List<CoverageEntry> bad = new ArrayList<>();
        for (CoverageEntry e : entries) {
            if (e.name().equals("pos/slotsight_")) {
                bad.add(new CoverageEntry(e.kind(), e.name(), CoverageEntry.CLASS_INCLUDE,
                        e.namespace(), e.module(), e.domainTag(), CoverageEntry.WINDOW_FULL_STATE,
                        e.keyEncoding(), e.valueEncoding(), e.atCPredicate(), e.keyColumns(),
                        e.includedColumns(), e.excludedColumns(), e.prefixes()));
            } else {
                bad.add(e);
            }
        }
        CoverageManifest changed = CoverageManifest.of(Map.of("core", 1), bad);
        assertFalse(java.util.Arrays.equals(good.stateCoverageDigest(), changed.stateCoverageDigest()));

        // Missing prefix child fails closed.
        List<CoverageEntry> missingChild = new ArrayList<>();
        for (CoverageEntry e : entries) {
            if (!e.name().equals("pos/slotsight_")) {
                missingChild.add(e);
            }
        }
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> CoverageManifest.of(Map.of("core", 1), missingChild));

        // Duplicate entry fails closed.
        List<CoverageEntry> dup = new ArrayList<>(entries);
        dup.add(service("pos"));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> CoverageManifest.of(Map.of("core", 1), dup));

        // Unknown entry missing namespace fails closed.
        List<CoverageEntry> noNs = new ArrayList<>(entries);
        noNs.set(0, new CoverageEntry(2, "pos", 5, "", "bridge", "pos_state:pos", 3,
                service("pos").keyEncoding(), service("pos").valueEncoding(),
                service("pos").atCPredicate(), List.of("key"), List.of(), List.of(),
                service("pos").prefixes()));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> CoverageManifest.of(Map.of("core", 1), noNs));

        // Trailing bytes / tampered digest fail closed.
        byte[] bytes = good.canonicalBytes();
        byte[] trailing = java.util.Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> CoverageManifest.decode(trailing));
        byte[] tampered = bytes.clone();
        tampered[tampered.length - 1] ^= 0x01;
        try {
            CoverageManifest decoded = CoverageManifest.decode(tampered);
            assertFalse(good.stateCoverageDigestHex().equals(decoded.stateCoverageDigestHex()));
        } catch (StateCodec.MalformedEncodingException expected) {
            // A tampered length/field must fail closed as well.
        }
    }

    @Test
    public void sameWidthKeysAreDomainSeparated() {
        "blocks".getBytes(StandardCharsets.UTF_8);
        byte[] key = new byte[32];
        byte[] blocksKey = StateTree.keyHash("core", "blocks", key);
        byte[] txrewardKey = StateTree.keyHash("core", "txreward", key);
        assertFalse(java.util.Arrays.equals(blocksKey, txrewardKey));
        assertFalse(goodHex(blocksKey).equals(goodHex(txrewardKey)));
    }

    private static String goodHex(byte[] b) {
        return hex(b);
    }
}
