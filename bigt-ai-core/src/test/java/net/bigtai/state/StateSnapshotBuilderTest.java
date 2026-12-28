package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** §4.2/A.11/A.13 FSS body, module tree, chunks and import verification. */
public class StateSnapshotBuilderTest {

    private static StateTree.Leaf leaf(String domain, int i) {
        return new StateTree.Leaf(
                StateTree.keyMaterial(domain, new StateCodec.Writer().u64(i).toBytes()),
                ("value-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static CoverageManifest manifest() {
        return CoverageManifest.baseline(Map.of("core", 1, "lookback", 1, "orders", 1));
    }

    private static StateSnapshotBuilder builder() {
        byte[] genesis = new byte[32];
        Arrays.fill(genesis, (byte) 3);
        byte[] checkpoint = new byte[32];
        Arrays.fill(checkpoint, (byte) 4);
        byte[] params = new byte[32];
        Arrays.fill(params, (byte) 5);
        return new StateSnapshotBuilder("ordermatch", 0L, genesis, checkpoint, 20_000L, 160_000L,
                2_500L, params, 2, manifest());
    }

    private static List<StateTree.Leaf> leaves(String domain, int count) {
        List<StateTree.Leaf> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(leaf(domain, i));
        }
        return out;
    }

    @Test
    public void builderProducesDeterministicBodyChunksAndManifests() {
        StateSnapshotBuilder.Result r1 = builder()
                .addModule("core", 1, leaves("outputs", 50))
                .addModule("lookback", 1, leaves("lookback:ckpt", 5))
                .addModule("orders", 1, leaves("orders", 10))
                .build();
        StateSnapshotBuilder.Result r2 = builder()
                .addModule("orders", 1, leaves("orders", 10))
                .addModule("lookback", 1, leaves("lookback:ckpt", 5))
                .addModule("core", 1, leaves("outputs", 50))
                .build();
        assertEquals(r1.body().snapshotBodyHash().length, 32);
        assertArrayEquals(r1.body().snapshotBodyHash(), r2.body().snapshotBodyHash());
        assertArrayEquals(r1.body().snapshotCommitment(), r2.body().snapshotCommitment());
        assertArrayEquals(r1.body().snapshotId(), r2.body().snapshotId());

        SnapshotBody.Body body = r1.body();
        assertEquals(CoverageManifest.SCHEMA_VERSION, body.schemaVersion());
        assertEquals(2, body.ruleVersion());
        assertEquals("ordermatch", body.chainId());
        assertEquals(20_000L, body.checkpointChainlength());
        assertEquals(160_000L, body.checkpointSlot());
        assertEquals(2_500L, body.checkpointEpoch());
        assertTrue(Arrays.equals(body.recomputedStateRoot(), body.stateRoot()));
        assertEquals(3, body.modules().size());
        assertEquals(50, body.modules().get("core").leafCount());
        assertEquals(5, body.modules().get("lookback").leafCount());
        assertEquals(1, body.modules().get("orders").version());
        assertEquals(body.stateCoverageDigest().length, 32);
        assertFalse(Arrays.equals(body.stateCoverageDigest(), new byte[32]));
        // Manifest root is non-default for a non-empty module.
        assertFalse(Arrays.equals(body.modules().get("core").chunkManifestRoot(),
                new byte[32]));
    }

    @Test
    public void bodyRoundTripsAndRejectsMalformedBytes() {
        StateSnapshotBuilder.Result r = builder()
                .addModule("core", 1, leaves("outputs", 20))
                .addModule("bespoke", 3, leaves("bespoke", 4))
                .build();
        byte[] encoded = r.body().encode();
        SnapshotBody.Body decoded = SnapshotBody.Body.decode(encoded);
        assertArrayEquals(encoded, decoded.encode());
        assertArrayEquals(r.body().stateRoot(), decoded.recomputedStateRoot());
        assertArrayEquals(r.body().snapshotBodyHash(), decoded.snapshotBodyHash());
        assertArrayEquals(r.body().snapshotId(), decoded.snapshotId());
        assertEquals(List.of("bespoke", "core"), decoded.moduleNames());
        assertEquals("module:bespoke",
                StateSnapshotBuilder.namespaceForModule("bespoke"));
        assertEquals("core", StateSnapshotBuilder.namespaceForModule("core"));

        byte[] trailing = Arrays.copyOf(encoded, encoded.length + 1);
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotBody.Body.decode(trailing));
        byte[] badVersion = encoded.clone();
        badVersion[1] = 9;
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotBody.Body.decode(badVersion));
    }

    @Test
    public void fullModuleImportRebuildsTheSameRootFromChunks() {
        StateSnapshotBuilder.Result r = builder()
                .addModule("core", 1, leaves("outputs", 5000))
                .build();
        String namespace = StateSnapshotBuilder.namespaceForModule("core");
        List<StateTree.Leaf> rebuilt = new ArrayList<>();
        for (StateTree.Chunk chunk : r.chunks().get("core")) {
            // Chunk bytes are canonical ordered leaf records.
            byte[] bytes = chunk.bytes();
            int pos = 0;
            for (int i = 0; i < chunk.leafCount(); i++) {
                int kmLen = ((bytes[pos] & 0xFF) << 24) | ((bytes[pos + 1] & 0xFF) << 16)
                        | ((bytes[pos + 2] & 0xFF) << 8) | (bytes[pos + 3] & 0xFF);
                pos += 4;
                byte[] km = Arrays.copyOfRange(bytes, pos, pos + kmLen);
                pos += kmLen;
                int vLen = ((bytes[pos] & 0xFF) << 24) | ((bytes[pos + 1] & 0xFF) << 16)
                        | ((bytes[pos + 2] & 0xFF) << 8) | (bytes[pos + 3] & 0xFF);
                pos += 4;
                byte[] value = Arrays.copyOfRange(bytes, pos, pos + vLen);
                pos += vLen;
                rebuilt.add(new StateTree.Leaf(km, value));
            }
            assertEquals(bytes.length, chunk.bytes().length);
        }
        assertEquals(5000, rebuilt.size());
        assertArrayEquals(r.body().modules().get("core").root(),
                StateTree.root(namespace, rebuilt));
        // Chunk hashes and manifest entries match the chunk bytes.
        List<StateTree.Chunk> chunks = r.chunks().get("core");
        List<StateTree.ManifestEntry> manifest = r.manifests().get("core");
        assertEquals(chunks.size(), manifest.size());
        for (int i = 0; i < chunks.size(); i++) {
            StateTree.Chunk c = chunks.get(i);
            StateTree.ManifestEntry m = manifest.get(i);
            assertEquals(i, m.index());
            assertEquals(c.leafCount(), m.leafCount());
            assertEquals(c.bytes().length, m.rawBytes());
            assertArrayEquals(StateCodec.domainHash("BIGT-CHUNK-V1", c.bytes()), m.chunkHash());
        }
        assertArrayEquals(r.body().modules().get("core").chunkManifestRoot(),
                StateTree.chunkManifestRoot("core", manifest));
    }

    @Test
    public void moduleVersionMustMatchTheCoverageManifest() {
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> builder().addModule("core", 2, leaves("outputs", 1)));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> builder().addModule("core", 1, leaves("outputs", 1))
                        .addModule("core", 1, leaves("outputs", 2)));
    }
}
