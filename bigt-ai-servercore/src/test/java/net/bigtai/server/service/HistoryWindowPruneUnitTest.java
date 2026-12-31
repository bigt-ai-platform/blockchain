package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.VerifiedFloorFixture;
import net.bigtai.store.SnapfloorState;

/**
 * DB-free coverage of the R20/B23 anchor guard and B16 brfact window cleanup
 * rules (missing/mismatched anchor refusal, fold/floor coverage, missing
 * headers kept, boundary rows retained, idempotent repeat).
 */
class HistoryWindowPruneUnitTest {

    private final NetworkParameters params = testParams();
    private final long slots = params.getSlotsPerEpoch();
    private final long window = SnapshotConstants.wConfirmed(slots);
    private final long checkpointCl = window + 100L;
    private final long cutoff = checkpointCl - window; // 100
    private final Sha256Hash checkpoint = hash(1);

    @Test
    void missingAndMismatchedAnchorRefuseDeletion() throws Exception {
        FakeStore fake = new FakeStore(params);
        Sha256Hash oldBlock = hash(10);
        Sha256Hash oldReward = hash(11);
        Sha256Hash boundaryBlock = hash(12);
        Sha256Hash boundaryReward = hash(13);
        fake.addBlock(oldBlock, cutoff - 1);
        fake.addReward(oldReward, cutoff - 1);
        fake.addBlock(boundaryBlock, cutoff);
        fake.addReward(boundaryReward, cutoff);

        HistoryWindowPruner.Result missing = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(missing.deferred());
        assertTrue(missing.reason().contains("missing"), missing.reason());
        assertEquals(0, missing.headerRowsPruned());
        assertEquals(0, missing.rewardRowsPruned());
        assertNotNull(fake.block(oldBlock));
        assertNotNull(fake.reward(oldReward));

        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots);
        new SnapfloorState(fake.proxy()).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, rawHash(77), anchorCl, rawHash(78)));
        HistoryWindowPruner.Result mismatched = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(mismatched.deferred());
        assertTrue(mismatched.reason().contains("mismatch"), mismatched.reason());
        assertNotNull(fake.block(oldBlock));
        assertNotNull(fake.reward(oldReward));

        new SnapfloorState(fake.proxy()).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, checkpoint.getBytes(), anchorCl, rawHash(79)));
        HistoryWindowPruner.Result ok = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertFalse(ok.deferred(), ok.reason());
        assertEquals(1, ok.headerRowsPruned());
        assertEquals(1, ok.rewardRowsPruned());
        assertNull(fake.block(oldBlock));
        assertNull(fake.reward(oldReward));
        assertNotNull(fake.block(boundaryBlock));
        assertNotNull(fake.reward(boundaryReward));
    }

    @Test
    void brfactDeletesOnlyPreWindowUnderCoveringFoldAndKeepsMissingHeaders() throws Exception {
        FakeStore fake = new FakeStore(params);
        Sha256Hash old = hash(20);
        Sha256Hash maxOld = hash(21);
        Sha256Hash boundary = hash(22);
        Sha256Hash above = hash(23);
        Sha256Hash missing = hash(24);
        Sha256Hash negative = hash(25);
        fake.addBlock(old, 10L);
        fake.addBlock(maxOld, cutoff - 1);
        fake.addBlock(boundary, cutoff);
        fake.addBlock(above, cutoff + 10);
        fake.addBlock(negative, -1L);
        fake.save("brfact", "b_" + old, new byte[] { 1 });
        fake.save("brfact", "a_" + maxOld, new byte[] { 1 });
        fake.save("brfact", "xn_" + boundary, new byte[] { 1 });
        fake.save("brfact", "ti_" + above, new byte[] { 1 });
        String txKey = "tx_" + hash(30) + "_" + old;
        String xiKey = "xi_" + hex(hash(31)) + ":9:" + maxOld;
        fake.save("brfact", txKey, new byte[] { 1 });
        fake.save("brfact", xiKey, new byte[] { 1 });
        fake.save("brfact", "b_" + missing, new byte[] { 1 });
        fake.save("brfact", "b_" + negative, new byte[] { 1 });
        fake.saveFold(checkpoint, checkpointCl);

        // No anchor yet: brfact cleanup still runs (its guard is fold/floor),
        // header/reward deletion is refused.
        HistoryWindowPruner.Result result = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(result.deferred(), "header deletion still requires the durable anchor");
        assertEquals(4, result.branchFactsPruned());
        assertEquals(0, result.headerRowsPruned());
        assertNull(fake.pos("brfact", "b_" + old));
        assertNull(fake.pos("brfact", "a_" + maxOld));
        assertNull(fake.pos("brfact", txKey));
        assertNull(fake.pos("brfact", xiKey));
        assertNotNull(fake.pos("brfact", "xn_" + boundary));
        assertNotNull(fake.pos("brfact", "ti_" + above));
        assertNotNull(fake.pos("brfact", "b_" + missing), "missing header keeps row");
        assertNotNull(fake.pos("brfact", "b_" + negative), "non-header keeps row");
        assertNotNull(fake.block(old), "headers stay until the anchor exists");

        HistoryWindowPruner.Result repeat = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(repeat.deferred());
        assertEquals(0, repeat.branchFactsPruned());
    }

    @Test
    void brfactWithoutCoveringFoldOrFloorDefersAndKeepsHeaders() throws Exception {
        FakeStore fake = new FakeStore(params);
        new SnapfloorState(fake.proxy()).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, checkpoint.getBytes(),
                SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots), rawHash(40)));
        Sha256Hash old = hash(41);
        fake.addBlock(old, cutoff - 1);
        fake.addReward(hash(42), cutoff - 1);
        fake.save("brfact", "b_" + old, new byte[] { 1 });

        HistoryWindowPruner.Result deferred = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(deferred.deferred());
        assertTrue(deferred.reason() != null && !deferred.reason().isEmpty(),
                deferred.reason());
        assertEquals(0, deferred.branchFactsPruned());
        assertEquals(0, deferred.headerRowsPruned());
        assertNotNull(fake.pos("brfact", "b_" + old));
        assertNotNull(fake.block(old));
        assertNotNull(fake.reward(hash(42)));

        // A raw terminal record without a verified current floor is not a
        // trusted coverage proof (U6): the pruner keeps deferring.
        fake.saveFloorTerminator(checkpoint, checkpointCl, slots);
        HistoryWindowPruner.Result untrusted = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(untrusted.deferred(), untrusted.reason());
        assertEquals(0, untrusted.branchFactsPruned());
        assertNotNull(fake.pos("brfact", "b_" + old));
        assertNotNull(fake.block(old));

        // A verified floor terminator at C (bound to the current verified
        // floor baseline) covers the range.
        fake.saveVerifiedFloor(params, checkpoint, checkpointCl);
        HistoryWindowPruner.Result ok = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertFalse(ok.deferred(), ok.reason());
        assertEquals(1, ok.branchFactsPruned());
        assertEquals(1, ok.headerRowsPruned());
        assertEquals(1, ok.rewardRowsPruned());
        assertNull(fake.pos("brfact", "b_" + old));
        assertNull(fake.block(old));
    }

    @Test
    void brfactWithoutFoldFailsClosedEvenIfHeadersArePresent() throws Exception {
        FakeStore fake = new FakeStore(params);
        Sha256Hash old = hash(50);
        fake.addBlock(old, 0L);
        fake.save("brfact", "b_" + old, new byte[] { 1 });
        HistoryWindowPruner.Result deferred = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(deferred.deferred());
        assertNotNull(fake.pos("brfact", "b_" + old));
        assertNotNull(fake.block(old));
    }

    @Test
    void shortenedFoldDoesNotAuthorizeBrfactCleanup() throws Exception {
        FakeStore fake = new FakeStore(params);
        new SnapfloorState(fake.proxy()).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, checkpoint.getBytes(),
                SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots), rawHash(45)));
        Sha256Hash old = hash(46);
        fake.addBlock(old, cutoff - 1);
        fake.addReward(hash(47), cutoff - 1);
        fake.save("brfact", "b_" + old, new byte[] { 1 });
        // A shortened/windowed checkpoint (even with the legacy seeded flag)
        // is not a live-consensus checkpoint and must not prove coverage.
        String shortened = "V|1\nH|" + checkpoint + "|" + checkpointCl
                + "|0|0|1\nW|" + cutoff + "|1\n";
        fake.save("ancckpt", "fold_" + hex(checkpoint),
                shortened.getBytes(StandardCharsets.UTF_8));

        HistoryWindowPruner.Result deferred = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(deferred.deferred(), "a windowed fold must never cover brfact cleanup");
        assertEquals(0, deferred.branchFactsPruned());
        assertEquals(0, deferred.headerRowsPruned());
        assertNotNull(fake.pos("brfact", "b_" + old));
        assertNotNull(fake.block(old));
        assertNotNull(fake.reward(hash(47)));
    }

    @Test
    void legacyWindowedFoldWithoutCompletenessProofDoesNotAuthorizeBrfactCleanup()
            throws Exception {
        FakeStore fake = new FakeStore(params);
        new SnapfloorState(fake.proxy()).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, checkpoint.getBytes(),
                SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots), rawHash(45)));
        Sha256Hash old = hash(46);
        fake.addBlock(old, cutoff - 1);
        fake.addReward(hash(47), cutoff - 1);
        fake.save("brfact", "b_" + old, new byte[] { 1 });
        // Legacy pre-fix shape: V|1 with no W| line and no completeness proof.
        StringBuilder legacy = new StringBuilder("V|1\nH|" + checkpoint + "|" + checkpointCl
                + "|0|0|1\n");
        for (long cl = cutoff; cl <= checkpointCl; cl++) {
            legacy.append("B|").append(hex(hash(48))).append('|').append(cl).append('|')
                    .append(cl / slots).append("|1\n");
        }
        fake.save("ancckpt", "fold_" + hex(checkpoint),
                legacy.toString().getBytes(StandardCharsets.UTF_8));

        HistoryWindowPruner.Result deferred = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(deferred.deferred(),
                "an unproven legacy fold must never cover brfact cleanup");
        assertEquals(0, deferred.branchFactsPruned());
        assertEquals(0, deferred.headerRowsPruned());
        assertNotNull(fake.pos("brfact", "b_" + old));
        assertNotNull(fake.block(old));
        assertNotNull(fake.reward(hash(47)));
    }

    @Test
    void eraNFlooredCoverageRequiresConfiguredEraAndUnknownEraDefers() throws Exception {
        FakeStore fake = new FakeStore(params);
        Sha256Hash old = hash(55);
        fake.addBlock(old, cutoff - 1);
        fake.save("brfact", "b_" + old, new byte[] { 1 });
        fake.saveVerifiedFloor(params, checkpoint, checkpointCl, 7L);

        // No locally established era: the era-7 floor is not trusted, so the
        // cleanup defers instead of throwing or deleting.
        HistoryWindowPruner.Result unknown = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertTrue(unknown.deferred(), unknown.reason());
        assertEquals(0, unknown.branchFactsPruned());
        assertNotNull(fake.pos("brfact", "b_" + old));

        // The explicit configured era accepts the verified terminator.
        HistoryWindowPruner.Result ok = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots, 7L);
        assertFalse(ok.deferred(), ok.reason());
        assertEquals(1, ok.branchFactsPruned());
        assertNull(fake.pos("brfact", "b_" + old));
        assertNull(fake.block(old));
    }

    @Test
    void parseBrfactKeyRulesMatchCollectorPrefixes() {
        Sha256Hash h = hash(60);
        assertEquals(h, HistoryWindowPruner.parseBrfactBlockHash("b_" + hex(h)));
        assertEquals(h, HistoryWindowPruner.parseBrfactBlockHash("a_" + hex(h)));
        assertEquals(h, HistoryWindowPruner.parseBrfactBlockHash("xn_" + hex(h)));
        assertEquals(h, HistoryWindowPruner.parseBrfactBlockHash("ti_" + hex(h)));
        assertEquals(h, HistoryWindowPruner.parseBrfactBlockHash("tx_" + hash(61) + "_" + hex(h)));
        assertEquals(h, HistoryWindowPruner.parseBrfactBlockHash("xi_" + hex(hash(62)) + ":5:" + hex(h)));
        assertNull(HistoryWindowPruner.parseBrfactBlockHash("b_nothex"));
        assertNull(HistoryWindowPruner.parseBrfactBlockHash("tx_no_suffix"));
        assertNull(HistoryWindowPruner.parseBrfactBlockHash("unknown_" + hex(h)));
    }

    @Test
    void noDeletionBeforeFinalityLeavesTheKeepWindow() throws Exception {
        FakeStore fake = new FakeStore(params);
        Sha256Hash old = hash(70);
        fake.addBlock(old, 1L);
        fake.addReward(hash(71), 1L);
        HistoryWindowPruner.Result result = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, window, slots);
        assertFalse(result.deferred());
        assertEquals(0, result.totalRowsPruned());
        assertNotNull(fake.block(old));
    }

    @Test
    void batchedPassesConvergeDeterministically() throws Exception {
        FakeStore fake = new FakeStore(params);
        new SnapfloorState(fake.proxy()).saveHeaderChainAnchor(new HeaderChainAnchor(
                checkpointCl, checkpoint.getBytes(),
                SnapshotConstants.expectedHeaderAnchorChainlength(checkpointCl, slots), rawHash(80)));
        fake.saveFold(checkpoint, checkpointCl);
        for (long cl = 1; cl <= 5; cl++) {
            Sha256Hash b = hash((int) (90 + cl));
            fake.addBlock(b, cl);
            fake.addReward(hash((int) (110 + cl)), cl);
            fake.save("brfact", "b_" + b, new byte[] { 1 });
        }
        fake.addBlock(hash(130), cutoff);
        fake.addReward(hash(131), cutoff);

        HistoryWindowPruner.Result first = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots, 2);
        assertTrue(first.deferred());
        assertEquals(2, first.branchFactsPruned());
        assertEquals(0, first.headerRowsPruned());
        for (int i = 0; i < 12; i++) {
            HistoryWindowPruner.Result r = HistoryWindowPruner.pruneFinalizedWindow(
                    fake.proxy(), checkpoint, checkpointCl, slots, 2);
            if (!r.deferred() && r.totalRowsPruned() == 0) {
                break;
            }
        }
        assertEquals(Set.of(cutoff), fake.blockChainlengths());
        assertEquals(Set.of(cutoff), fake.rewardChainlengths());
        for (String key : fake.keys("brfact")) {
            assertTrue(key.startsWith("b_") && key.length() == 66);
            assertEquals(hash(130), Sha256Hash.wrap(key.substring(2)));
        }
        HistoryWindowPruner.Result settled = HistoryWindowPruner.pruneFinalizedWindow(
                fake.proxy(), checkpoint, checkpointCl, slots);
        assertFalse(settled.deferred());
        assertEquals(0, settled.totalRowsPruned());
    }

    private static Sha256Hash hash(int seed) {
        return Sha256Hash.wrap(rawHash(seed));
    }

    private static NetworkParameters testParams() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SnapshotConstants.SLOTS_PER_EPOCH);
        return params;
    }

    private static byte[] rawHash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i * 7);
        }
        return out;
    }

    private static String hex(byte[] bytes) {
        return net.bigtai.core.Utils.HEX.encode(bytes);
    }

    private static String hex(Sha256Hash hash) {
        return hash.toString();
    }

    private static final class FakeStore implements InvocationHandler {
        final NetworkParameters params;
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Long> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> rewards = new HashMap<>();
        final Map<Sha256Hash, Sha256Hash> prevReward = new HashMap<>();

        FakeStore(NetworkParameters params) {
            this.params = params;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void addBlock(Sha256Hash hash, long chainlength) {
            blocks.put(hash, chainlength);
        }

        void addReward(Sha256Hash hash, long chainlength) {
            rewards.put(hash, chainlength);
        }

        Long block(Sha256Hash hash) {
            return blocks.get(hash);
        }

        Long reward(Sha256Hash hash) {
            return rewards.get(hash);
        }

        void save(String service, String key, byte[] value) {
            pos.put(service + "\0" + key, value.clone());
        }

        byte[] pos(String service, String key) {
            return pos.get(service + "\0" + key);
        }

        Set<String> keys(String service) {
            TreeSet<String> out = new TreeSet<>();
            String base = service + "\0";
            for (String k : pos.keySet()) {
                if (k.startsWith(base)) {
                    out.add(k.substring(base.length()));
                }
            }
            return out;
        }

        Set<Long> blockChainlengths() {
            return new HashSet<>(blocks.values());
        }

        Set<Long> rewardChainlengths() {
            return new HashSet<>(rewards.values());
        }

        void saveFold(Sha256Hash checkpoint, long cl) {
            String fold = "V|2\nH|" + checkpoint + "|" + cl + "|0|0|1\nG|1\n";
            save("ancckpt", "fold_" + hex(checkpoint), fold.getBytes(StandardCharsets.UTF_8));
        }

        void saveFloorTerminator(Sha256Hash checkpoint, long cl, long slots) {
            String terminator = "V|2\n"
                    + "H|" + checkpoint + "|" + cl + "|" + (cl / slots) + "|" + (cl * slots)
                    + "|" + ((cl / slots) - 1) + "|1\n"
                    + "D|" + hex(rawHash(140)) + "|" + hex(new byte[32]) + "|"
                    + hex(new byte[32]) + "|" + hex(rawHash(141)) + "\n";
            save("ancckpt", "floor_" + hex(checkpoint),
                    terminator.getBytes(StandardCharsets.UTF_8));
        }

        void saveVerifiedFloor(NetworkParameters params, Sha256Hash checkpoint, long cl)
                throws Exception {
            saveVerifiedFloor(params, checkpoint, cl, 0L);
        }

        void saveVerifiedFloor(NetworkParameters params, Sha256Hash checkpoint, long cl,
                long eraId) throws Exception {
            long slots = params.getSlotsPerEpoch();
            VerifiedFloorFixture fixture = new VerifiedFloorFixture(params, cl, cl / slots,
                    cl * slots, eraId, checkpoint,
                    net.bigtai.state.SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL).seed();
            for (Map.Entry<String, byte[]> e : fixture.pos.entrySet()) {
                int slash = e.getKey().indexOf('/');
                save(e.getKey().substring(0, slash), e.getKey().substring(slash + 1),
                        e.getValue());
            }
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getPosState":
                    return pos.get(args[0] + "\0" + args[1]);
                case "savePosState":
                    save((String) args[0], (String) args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    return pos.remove(args[0] + "\0" + args[1]);
                case "getPosStateByServicePrefix": {
                    String base = args[0] + "\0";
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(base)
                                && e.getKey().substring(base.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(base.length()), e.getValue().clone());
                        }
                    }
                    return out;
                }
                case "getPosStateKeysByServicePrefix": {
                    String base = args[0] + "\0";
                    String prefix = (String) args[1];
                    Set<String> out = new HashSet<>();
                    for (String k : pos.keySet()) {
                        if (k.startsWith(base) && k.substring(base.length()).startsWith(prefix)) {
                            out.add(k.substring(base.length()));
                        }
                    }
                    return out;
                }
                case "deletePosStateByServiceKeyRange": {
                    String base = args[0] + "\0";
                    String from = base + args[1];
                    String before = base + args[2];
                    List<String> remove = new ArrayList<>();
                    for (String k : pos.keySet()) {
                        if (k.compareTo(from) >= 0 && k.compareTo(before) < 0) {
                            remove.add(k);
                        }
                    }
                    remove.forEach(pos::remove);
                    return null;
                }
                case "getBlockEvaluationsByhashs": {
                    Long cl = blocks.get(args[0]);
                    return cl == null ? null
                            : BlockEvaluation.build((Sha256Hash) args[0], 0, cl, 0, 0, 2, true);
                }
                case "getRewardChainLength": {
                    Long cl = rewards.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "getRewardPrevBlockHash":
                    return prevReward.get(args[0]);
                case "pruneHeaderRowsBelow": {
                    long below = (Long) args[0];
                    int limit = (Integer) args[1];
                    List<Sha256Hash> remove = new ArrayList<>();
                    for (Map.Entry<Sha256Hash, Long> e : blocks.entrySet()) {
                        if (remove.size() >= limit) {
                            break;
                        }
                        if (e.getValue() >= 0 && e.getValue() < below) {
                            remove.add(e.getKey());
                        }
                    }
                    remove.forEach(blocks::remove);
                    return remove.size();
                }
                case "pruneRewardRowsBelow": {
                    long below = (Long) args[0];
                    int limit = (Integer) args[1];
                    List<Sha256Hash> remove = new ArrayList<>();
                    for (Map.Entry<Sha256Hash, Long> e : rewards.entrySet()) {
                        if (remove.size() >= limit) {
                            break;
                        }
                        if (e.getValue() >= 0 && e.getValue() < below) {
                            remove.add(e.getKey());
                        }
                    }
                    remove.forEach(rewards::remove);
                    return remove.size();
                }
                case "getParams":
                    return params;
                case "toString":
                    return "history-window-fake-store";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Set.class) {
                        return new HashSet<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
