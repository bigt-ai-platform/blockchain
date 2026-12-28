package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;

/** Pins the §4.2 SMT, leaf records, proofs, chunking and state-root rules. */
public class StateTreeTest {

    private static StateTree.Leaf leaf(String domain, int i, String value) {
        byte[] key = new StateCodec.Writer().u64(i).toBytes();
        return new StateTree.Leaf(StateTree.keyMaterial(domain, key),
                value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void emptyTreeUsesThePinnedEmptyRoot() {
        byte[] expected = StateCodec.domainHash("BIGT-SMT-EMPTY-V1");
        assertArrayEquals(expected, StateTree.root("core", List.of()));
        assertArrayEquals(expected, StateTree.EMPTY_ROOT);
        assertFalse(Arrays.equals(expected, StateTree.ZERO_32));
    }

    @Test
    public void rootIsIndependentOfInsertionOrder() {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            leaves.add(leaf("blocks", i, "value-" + i));
        }
        byte[] ordered = StateTree.root("core", leaves);
        List<StateTree.Leaf> shuffled = new ArrayList<>(leaves);
        Collections.shuffle(shuffled, new Random(42));
        assertArrayEquals(ordered, StateTree.root("core", shuffled));
        assertEquals(32, ordered.length);
    }

    @Test
    public void independentInsertionOrdersOnTwoStoresAgree() {
        byte[] a = null;
        byte[] b = null;
        for (int run = 0; run < 10; run++) {
            List<StateTree.Leaf> leaves = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                leaves.add(leaf("txreward", i, "reward-" + i));
            }
            List<StateTree.Leaf> shuffled = new ArrayList<>(leaves);
            Collections.shuffle(shuffled, new Random(run));
            byte[] ra = StateTree.root("core", leaves);
            byte[] rb = StateTree.root("core", shuffled);
            assertArrayEquals(ra, rb);
            if (a == null) {
                a = ra;
                b = rb;
            } else {
                assertArrayEquals(a, ra);
                assertArrayEquals(b, rb);
            }
        }
    }

    @Test
    public void presenceProofVerifiesAndTamperingFails() {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            leaves.add(leaf("outputs", i, "utxo-" + i));
        }
        StateTree.Leaf target = leaves.get(5);
        byte[] kh = target.keyHash("core");
        StateTree.RootAndProof rp = StateTree.rootAndProof("core", leaves, kh);
        assertArrayEquals(StateTree.root("core", leaves), rp.root());
        assertEquals(StateTree.DEPTH, rp.siblings().length);
        assertTrue(StateTree.verifyPresence("core", rp.root(), target, rp.siblings()));

        byte[][] tampered = deepCopy(rp.siblings());
        tampered[100][0] ^= 0x01;
        assertFalse(StateTree.verifyPresence("core", rp.root(), target, tampered));

        StateTree.Leaf wrongValue = new StateTree.Leaf(target.keyMaterial(),
                "utxo-6".getBytes(StandardCharsets.UTF_8));
        assertFalse(StateTree.verifyPresence("core", rp.root(), wrongValue, rp.siblings()));

        // A different domain tag is a different key and cannot use this proof.
        StateTree.Leaf wrongDomain = new StateTree.Leaf(
                StateTree.keyMaterial("txreward", new StateCodec.Writer().u64(5).toBytes()),
                target.valueBytes());
        assertFalse(StateTree.verifyPresence("core", rp.root(), wrongDomain, rp.siblings()));
    }

    @Test
    public void absenceProofVerifiesForMissingKey() {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            leaves.add(leaf("orders", i, "order-" + i));
        }
        byte[] root = StateTree.root("core", leaves);
        // Build a synthetic absence path: only works on an empty tree with the
        // real proof siblings. For an empty tree all siblings are ZERO_32.
        assertEquals(StateTree.EMPTY_ROOT.length, root.length);
        byte[] missingHash = StateTree.keyHash("core", "orders", new byte[] {9});
        byte[][] zero = new byte[StateTree.DEPTH][];
        for (int i = 0; i < StateTree.DEPTH; i++) {
            zero[i] = new byte[32];
        }
        assertTrue(StateTree.verifyAbsence(StateTree.root("core", List.of()), missingHash, zero));
        assertFalse(StateTree.verifyAbsence(root, missingHash, zero));
        // A genuine absence proof for a non-empty tree verifies; a tampered
        // sibling or a path that reaches an existing leaf does not.
        byte[][] absence = StateTree.proof("core", leaves, missingHash);
        assertTrue(StateTree.verifyAbsence(root, missingHash, absence));
        byte[][] tampered = absence.clone();
        tampered[0] = StateTree.nodeHash(tampered[0], StateTree.ZERO_32);
        assertFalse(StateTree.verifyAbsence(root, missingHash, tampered));
        byte[] presentHash = leaves.get(0).keyHash("core");
        assertFalse(StateTree.verifyAbsence(root, presentHash,
                StateTree.proof("core", leaves, presentHash)));
    }

    @Test
    public void duplicateKeyHashFailsClosed() {
        StateTree.Leaf l1 = leaf("blocks", 1, "a");
        StateTree.Leaf l2 = leaf("blocks", 1, "b");
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateTree.root("core", List.of(l1, l2)));
    }

    @Test
    public void domainAndNamespaceSeparateSameWidthKeys() {
        byte[] key = new byte[8];
        Arrays.fill(key, (byte) 7);
        byte[] byBlocks = StateTree.keyHash("core", "blocks", key);
        byte[] byTxreward = StateTree.keyHash("core", "txreward", key);
        byte[] byToken = StateTree.keyHash("token", "blocks", key);
        assertFalse(Arrays.equals(byBlocks, byTxreward));
        assertFalse(Arrays.equals(byBlocks, byToken));
        // A domain tag is inside keyMaterial: blocks.hash vs txreward.blockhash
        // cannot collide for the same 32-byte key.
        assertFalse(Arrays.equals(
                StateTree.keyMaterial("blocks", key),
                StateTree.keyMaterial("txreward", key)));
    }

    @Test
    public void leafRecordRoundTripsAndEnforcesCaps() {
        byte[] km = StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(3).toBytes());
        byte[] value = new byte[] {1, 2, 3};
        byte[] record = StateTree.encodeLeafRecord(km, value);
        StateTree.LeafRecord decoded = StateTree.decodeLeafRecord(record);
        assertArrayEquals(km, decoded.keyMaterial());
        assertArrayEquals(value, decoded.valueBytes());

        byte[] trailing = Arrays.copyOf(record, record.length + 1);
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateTree.decodeLeafRecord(trailing));

        byte[] tooLongKey = new byte[StateTree.MAX_KEY_MATERIAL_BYTES + 1];
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateTree.encodeLeafRecord(tooLongKey, new byte[0]));
        byte[] tooBigValue = new byte[StateTree.MAX_CANONICAL_LEAF_BYTES];
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> StateTree.encodeLeafRecord(km, tooBigValue));
    }

    @Test
    public void chunkingIsDeterministicAndBoundsSizes() {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < 9000; i++) {
            leaves.add(leaf("outputs", i, "x".repeat(300)));
        }
        List<StateTree.Chunk> chunks = StateTree.chunk("core", leaves);
        assertTrue(chunks.size() > 1);
        int totalLeaves = 0;
        for (StateTree.Chunk c : chunks) {
            assertTrue(c.bytes().length <= StateTree.CHUNK_MAX_BYTES, "chunk too large " + c.bytes().length);
            assertTrue(c.leafCount() <= StateTree.CHUNK_MAX_LEAVES);
            assertArrayEquals(StateCodec.domainHash("BIGT-CHUNK-V1", c.bytes()), c.chunkHash());
            totalLeaves += c.leafCount();
        }
        assertEquals(leaves.size(), totalLeaves);

        List<StateTree.Chunk> again = StateTree.chunk("core", leaves);
        assertEquals(chunks.size(), again.size());
        for (int i = 0; i < chunks.size(); i++) {
            assertArrayEquals(chunks.get(i).chunkHash(), again.get(i).chunkHash());
        }

        // A single oversize leaf (above 1 MiB, below 24 MiB) is placed alone.
        List<StateTree.Leaf> mixed = new ArrayList<>();
        mixed.add(leaf("outputs", 1, "small"));
        mixed.add(leaf("userdata", 2, "y".repeat(StateTree.CHUNK_MAX_BYTES + 10)));
        mixed.add(leaf("outputs", 3, "small"));
        List<StateTree.Chunk> withOversize = StateTree.chunk("core", mixed);
        boolean sawSingleOversize = false;
        for (StateTree.Chunk c : withOversize) {
            if (c.bytes().length > StateTree.CHUNK_MAX_BYTES) {
                assertEquals(1, c.leafCount());
                sawSingleOversize = true;
            }
        }
        assertTrue(sawSingleOversize);
    }

    @Test
    public void chunkManifestRootAndStateRootAreDeterministic() {
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            leaves.add(leaf("outputs", i, "v" + i));
        }
        List<StateTree.Chunk> chunks = StateTree.chunk("core", leaves);
        List<StateTree.ManifestEntry> entries = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            StateTree.Chunk c = chunks.get(i);
            entries.add(new StateTree.ManifestEntry(i, c.firstKeyHash(), c.lastKeyHash(),
                    c.leafCount(), c.bytes().length, c.chunkHash()));
        }
        byte[] mr = StateTree.chunkManifestRoot("core", entries);
        byte[] mr2 = StateTree.chunkManifestRoot("core", entries);
        assertArrayEquals(mr, mr2);
        assertEquals(108, entries.get(0).encode().length);

        byte[] moduleCore = StateTree.root("core", leaves);
        byte[] state = StateTree.stateRoot(Map.of("core", moduleCore, "lookback",
                StateTree.EMPTY_ROOT));
        byte[] state2 = StateTree.stateRoot(new java.util.LinkedHashMap<>(Map.of(
                "lookback", StateTree.EMPTY_ROOT, "core", moduleCore)));
        assertArrayEquals(state, state2);
    }

    private static byte[][] deepCopy(byte[][] in) {
        byte[][] out = new byte[in.length][];
        for (int i = 0; i < in.length; i++) {
            out[i] = in[i].clone();
        }
        return out;
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);
    }
}
