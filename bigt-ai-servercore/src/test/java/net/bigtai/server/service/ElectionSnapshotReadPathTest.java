package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * K6 (2026-11-29 review): the snapshot writer keys
 * {@code validators_<beaconSlotEpoch - 1>_<beacon>}, while the old reader resolved
 * the boundary at {@code slotEpoch - 2}. The two never named the same beacon, so
 * the boundary row was unreachable and the proposer/verifier silently fell back
 * to the shared legacy row. This test pins the shared key convention and the
 * reorg rule: deleting a losing sibling's row must leave the winner's row and
 * the shared row in place.
 */
class ElectionSnapshotReadPathTest {

    private NetworkParameters params;
    private long spe;

    @BeforeEach
    void setUp() {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    void writerAndReaderResolveTheSameBoundaryBeacon() throws Exception {
        FakeStore store = new FakeStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block writer = beacon(genesis, 3 * spe, 3 * spe, 1);
        Block sibling = beacon(genesis, 3 * spe + 1, 3 * spe, 2);
        Block child = beacon(writer, 4 * spe, 4 * spe, 3);
        store.put(genesis);
        store.put(writer);
        store.put(sibling);
        store.put(child);

        // The writer of epoch 3 freezes the snapshot consumed by epoch 5's slots.
        long snapshotEpoch = 2;
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, writer.getHash(), store.proxy(), spe, 2L);
        assertNotNull(store.pos.get("posvalidators/validators_" + snapshotEpoch));
        assertNotNull(store.pos.get("posvalidators/"
                + SlotService.boundarySnapshotKey(snapshotEpoch, writer.getHash())));

        // Reader convention: a slot in epoch 4 resolves the epoch-3 writer.
        long readerSlot = 4 * spe;
        Sha256Hash boundary = RandaoService.boundaryHashForSnapshot(child, readerSlot, spe, store.proxy());
        assertEquals(writer.getHash(), boundary,
                "boundaryHashForSnapshot must resolve the beacon that wrote validators_2");

        // Make the legacy row disagree. The boundary-keyed read must still win.
        store.pos.put("posvalidators/validators_" + snapshotEpoch,
                "02:99::".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        List<StakeRecord> selected = SlotService.getValidatorSnapshot(snapshotEpoch, boundary, store.proxy(), spe);
        assertNotNull(selected);
        assertEquals(1, selected.size());
        assertEquals("01", Utils.HEX.encode(selected.get(0).getPubkey()));

        // Two boundary siblings: a losing unwind removes only its own row.
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, sibling.getHash(), store.proxy(), spe, 2L);
        assertNotNull(store.pos.get("posvalidators/"
                + SlotService.boundarySnapshotKey(snapshotEpoch, sibling.getHash())));
        SlotService.deleteValidatorSnapshot(snapshotEpoch, sibling.getHash(), 2L, store.proxy());
        assertNull(store.pos.get("posvalidators/"
                + SlotService.boundarySnapshotKey(snapshotEpoch, sibling.getHash())),
                "the losing branch's row is removed");
        assertNotNull(store.pos.get("posvalidators/"
                + SlotService.boundarySnapshotKey(snapshotEpoch, writer.getHash())),
                "the winning branch's row survives");
        assertNotNull(store.pos.get("posvalidators/validators_" + snapshotEpoch),
                "the shared legacy row survives a sibling unwind");
    }

    @Test
    void derivedBoundarySnapshotCarriesSeatLeaseState() throws Exception {
        FakeStore store = new FakeStore(params);
        store.active.clear();
        store.active.add(active((byte) 5));
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, 3 * spe, 3 * spe, 71);
        store.put(genesis);
        store.put(boundary);

        // No frozen row: the read path derives seats instead of returning the
        // raw eligible list, so the bootstrap lease is present and identical to
        // the writer's snapshot.
        List<StakeRecord> derived = SlotService.getBoundaryValidatorSnapshot(2L, boundary.getHash(),
                store.proxy(), spe);
        assertEquals(1, derived.size());
        assertEquals("05", Utils.HEX.encode(derived.get(0).getPubkey()));
        assertEquals(3L, derived.get(0).getLeaseEndEpoch(),
                "bootstrap seat lease must be epoch + 1 for the first ranked validator");
    }

    @Test
    void seatValidatorsForChainEpochUsesFrozenRowAcrossSlotLag() throws Exception {
        FakeStore store = new FakeStore(params);
        store.active.clear();
        store.active.add(active((byte) 2));
        Block genesis = UtilGeneseBlock.createGenesis(params);
        // Stalled chain: the slot clock is at epoch 6 while the chain is only
        // at epoch 2. The writer keys by slot epoch (5) and freezes the chain
        // epoch-2 active set.
        Block writer = beacon(genesis, 6 * spe, 2 * spe, 71);
        Block child = beacon(writer, 9 * spe, 4 * spe, 72);
        store.put(genesis);
        store.put(writer);
        store.put(child);
        SlotService.snapshotValidatorsForEpoch(5L, writer.getHash(), store.proxy(), spe, 2L);

        // A later local stake row must not override the frozen chain-epoch set.
        store.active.clear();
        store.active.add(active((byte) 9));

        List<StakeRecord> atWriter = SlotService.seatValidatorsForEpoch(2L,
                writer.getHash(), store.proxy(), spe);
        assertEquals(1, atWriter.size());
        assertEquals("02", Utils.HEX.encode(atWriter.get(0).getPubkey()));

        // Looking back from a descendant resolves the writer by chainlength,
        // not by the descendant's slot epoch.
        List<StakeRecord> fromChild = SlotService.seatValidatorsForEpoch(2L,
                child.getHash(), store.proxy(), spe);
        assertEquals(1, fromChild.size());
        assertEquals("02", Utils.HEX.encode(fromChild.get(0).getPubkey()));
    }

    @Test
    void ghostBranchStakeReadsTheFrozenSeatSnapshot() throws Exception {
        FakeStore store = new FakeStore(params);
        store.active.clear();
        store.active.add(active((byte) 2));
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, 2 * spe, 2 * spe, 81);
        store.put(genesis);
        store.put(beacon);
        SlotService.snapshotValidatorsForEpoch(1L, beacon.getHash(), store.proxy(), spe, 2L);

        // Later active rows (and a local exit) must not replace the branch's
        // frozen seat set in fork-choice weighing.
        store.active.clear();
        StakeRecord later = active((byte) 9);
        later.setExiting(true);
        store.active.add(later);

        GhostService ghost = new GhostService();
        java.lang.reflect.Field field = GhostService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(ghost, params);
        GhostService.BranchStake stake = ghost.branchStake(store.proxy(), beacon.getHash());
        assertEquals(0, stake.total.compareTo(net.bigtai.core.StakeWeights.MIN_STAKE));
        assertTrue(stake.weights.containsKey("02"),
                "fork choice must weigh the frozen seat validator");
        assertFalse(stake.weights.containsKey("09"),
                "a later/unseated local row must not enter branch weights");
    }

    /**
     * Second review, K6 residual: node A confirms a LOSING boundary first, then
     * reorgs onto the WINNING boundary. Its shared row still holds the losing
     * set (a G2 unwind deliberately keeps it). The old writer copied that shared
     * row into the winner's boundary key, so A and a node that never saw the
     * loser disagreed on the same key. The writer must derive the boundary set
     * from chain state and overwrite the row.
     */
    @Test
    void winningBoundaryIsDerivedFromChainNotTheStaleSharedRow() throws Exception {
        FakeStore nodeA = new FakeStore(params);
        FakeStore nodeB = new FakeStore(params);
        nodeA.active.clear();
        nodeA.active.add(active((byte) 1));
        nodeB.active.clear();
        nodeB.active.add(active((byte) 2));

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block losing = beacon(genesis, 3 * spe, 3 * spe, 11);
        Block winner = beacon(genesis, 3 * spe + 1, 3 * spe, 12);
        nodeA.put(genesis);
        nodeA.put(losing);
        nodeA.put(winner);
        nodeB.put(genesis);
        nodeB.put(winner);

        long snapshotEpoch = 2L;
        // A confirms the losing boundary; B confirms the winner.
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, losing.getHash(), nodeA.proxy(), spe, 2L);
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, winner.getHash(), nodeB.proxy(), spe, 2L);

        // A reorgs: only the loser's keyed row is removed, the shared row stays
        // stale, and A's applied stake table becomes the winner's.
        SlotService.deleteValidatorSnapshot(snapshotEpoch, losing.getHash(), 2L, nodeA.proxy());
        nodeA.active.clear();
        nodeA.active.add(active((byte) 2));

        // A confirms the winner. The writer must NOT copy A's stale shared row.
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, winner.getHash(), nodeA.proxy(), spe, 2L);

        String key = "posvalidators/" + SlotService.boundarySnapshotKey(snapshotEpoch, winner.getHash());
        byte[] aRow = nodeA.pos.get(key);
        byte[] bRow = nodeB.pos.get(key);
        assertNotNull(aRow, "the winner's boundary row must exist on the reorged node");
        assertNotNull(bRow, "the winner's boundary row must exist on the node that never saw the loser");
        assertEquals(new String(bRow, java.nio.charset.StandardCharsets.UTF_8),
                new String(aRow, java.nio.charset.StandardCharsets.UTF_8),
                "both nodes must freeze the same set for the winning boundary key");
        assertTrue(new String(aRow, java.nio.charset.StandardCharsets.UTF_8).startsWith("02:"),
                "the losing branch's set must not be copied into the winner's key");
        // Second-review K6 residual: the shared row is what slashing evidence
        // reads when the ancestry walk fails, so it must be refreshed from the
        // winning branch rather than left holding the loser's set.
        byte[] sharedA = nodeA.pos.get("posvalidators/validators_" + snapshotEpoch);
        byte[] sharedB = nodeB.pos.get("posvalidators/validators_" + snapshotEpoch);
        assertNotNull(sharedA, "the winner's writer must refresh the shared row");
        assertEquals(new String(sharedB, java.nio.charset.StandardCharsets.UTF_8),
                new String(sharedA, java.nio.charset.StandardCharsets.UTF_8),
                "the shared evidence row must agree across the two branch histories");
        assertEquals(new String(aRow, java.nio.charset.StandardCharsets.UTF_8),
                new String(sharedA, java.nio.charset.StandardCharsets.UTF_8),
                "the shared row must describe the winning boundary, not the losing one");
    }

    /**
     * Second-review K6 residual: slashing evidence must authenticate against the
     * same boundary row the election uses. Two nodes with the same winning
     * boundary but different stale shared rows must derive the SAME proposer.
     */
    @Test
    void evidenceProposerUsesTheBoundaryRowNotTheStaleSharedRow() throws Exception {
        FakeStore nodeA = new FakeStore(params);
        FakeStore nodeB = new FakeStore(params);
        nodeA.active.clear();
        nodeA.active.add(active((byte) 2));
        nodeB.active.clear();
        nodeB.active.add(active((byte) 2));

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block winner = beacon(genesis, 3 * spe, 3 * spe, 41);
        Block container = beacon(winner, 4 * spe, 4 * spe, 42);
        for (FakeStore node : new FakeStore[] { nodeA, nodeB }) {
            node.put(genesis);
            node.put(winner);
            node.put(container);
        }
        long snapshotEpoch = 2L;
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, winner.getHash(), nodeA.proxy(), spe, 2L);
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, winner.getHash(), nodeB.proxy(), spe, 2L);

        // Stale shared rows that disagree with each other AND with the winner.
        nodeA.pos.put("posvalidators/validators_" + snapshotEpoch,
                "01:10::".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        nodeB.pos.put("posvalidators/validators_" + snapshotEpoch,
                "03:10::".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        byte[] a = StakeService.expectedProposerPubkeyForEvidence(container, 4 * spe, nodeA.proxy(), spe);
        byte[] b = StakeService.expectedProposerPubkeyForEvidence(container, 4 * spe, nodeB.proxy(), spe);
        assertNotNull(a);
        assertEquals("02", Utils.HEX.encode(a),
                "the winning boundary's validator must authenticate the evidence");
        assertEquals(Utils.HEX.encode(a), Utils.HEX.encode(b),
                "the verdict must not depend on a stale shared row");
    }

    /**
     * C4 (2026-12-09 review): evidence is carried by a SLASHING container, which
     * has no SlotData. boundaryHashForSnapshot(container) therefore treated the
     * container itself as the boundary, chainDomainBoundary failed, and the
     * evidence fell back to the shared validators_&lt;E-2&gt; row — a row a reorg
     * unwind deliberately leaves stale. The snapshot must be resolved from the
     * container's chain parent.
     */
    @Test
    void evidenceFromASlashingContainerUsesItsParentsBoundaryRow() throws Exception {
        FakeStore node = new FakeStore(params);
        node.active.clear();
        node.active.add(active((byte) 2));

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block winner = beacon(genesis, 3 * spe, 3 * spe, 61);
        Block container = Block.createBlock(params, winner, winner);
        container.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        node.put(genesis);
        node.put(winner);
        node.put(container);

        long snapshotEpoch = 2L;
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, winner.getHash(), node.proxy(), spe, 2L);
        // The shared row is stale and names a different validator.
        node.pos.put("posvalidators/validators_" + snapshotEpoch,
                "01:10::".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        byte[] elected = StakeService.expectedProposerPubkeyForEvidence(container, 4 * spe, node.proxy(), spe);
        assertNotNull(elected);
        assertEquals("02", Utils.HEX.encode(elected),
                "the container's parent boundary row must authenticate the evidence, not the stale shared row");
    }

    private Block beacon(Block parent, long slot, long chainlength, int discriminator) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, discriminator, parent.getHash());
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static StakeRecord active(byte marker) {
        StakeRecord record = new StakeRecord(new byte[] { marker },
                net.bigtai.core.StakeWeights.MIN_STAKE, null);
        record.setActivatedEpoch(0L);
        return record;
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<StakeRecord> active = new ArrayList<>();
        final NetworkParameters params;

        FakeStore(NetworkParameters params) {
            this.params = params;
            StakeRecord r = active((byte) 1);
            active.add(r);
        }

        void put(Block b) {
            blocks.put(b.getHash(), b);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(active);
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "get":
                    return blocks.get(arguments[0]);
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
