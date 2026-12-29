package net.bigtai.layer1.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityActionType;
import net.bigtai.core.SecurityClaimInfo;
import net.bigtai.core.SecurityClaimType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;

/**
 * Snapshot/pruned-history visibility for the read-only security queries.
 * These are pure mocked-store tests: the predicate reads only durable reward
 * confirmation, block evaluations and the verified snapshot-floor membership
 * bundle.
 */
class SecurityQueryServiceTest {

    private static final long FLOOR_CL = 6000L;
    private static final long FLOOR_SLOT = 42L;
    private static final long SLOTS_PER_EPOCH = 8L;

    private static final List<StateRows.Column> USERDATA_COLUMNS = List.of(
            new StateRows.Column("blockhash", StateRows.Kind.BYTES, false),
            new StateRows.Column("dataclassname", StateRows.Kind.TEXT, false),
            new StateRows.Column("data", StateRows.Kind.BYTES, false),
            new StateRows.Column("pubKey", StateRows.Kind.TEXT, true),
            new StateRows.Column("blocktype", StateRows.Kind.I64, true));

    private static final class Fixture {
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final Map<String, byte[]> posState = new HashMap<>();

        Fixture() throws Exception {
            when(store.getRewardChainLength(any(Sha256Hash.class))).thenReturn(-1L);
            when(store.getConfirmingBeacon(any(Sha256Hash.class))).thenReturn(null);
            when(store.get(any(Sha256Hash.class))).thenReturn(null);
            when(store.getBlockEvaluationsByhashs(any(Sha256Hash.class))).thenReturn(null);
            when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
            when(store.isBlockConfirmed(any(Sha256Hash.class))).thenReturn(false);
            when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
            when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
            Answer<byte[]> posAnswer = inv -> {
                byte[] bytes = posState.get(inv.getArgument(0) + "\0" + inv.getArgument(1));
                return bytes == null ? null : bytes.clone();
            };
            when(store.getPosState(anyString(), anyString())).thenAnswer(posAnswer);
        }

        void canonicalConfirmed(Sha256Hash blockHash, long beaconChainlength) throws Exception {
            Sha256Hash beacon = hash("beacon:" + blockHash);
            when(store.getConfirmingBeacon(blockHash)).thenReturn(beacon);
            when(store.getRewardChainLength(beacon)).thenReturn(beaconChainlength);
            when(store.getRewardConfirmedAtHeight(beaconChainlength))
                    .thenReturn(new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH,
                            null, beaconChainlength));
        }

        void evaluation(Sha256Hash blockHash, long chainlength, boolean confirmed)
                throws Exception {
            when(store.getBlockEvaluationsByhashs(blockHash))
                    .thenReturn(BlockEvaluation.build(blockHash, 1L, chainlength, 0L, 0L,
                            2L, confirmed));
        }

        void pruneFloor(long floor) {
            posState.put("prune\0blocks", ByteBuffer.allocate(8).putLong(floor).array());
        }

        void rows(BlockType type, UserData... rows) throws Exception {
            when(store.getUserDataListByBlocktype(type.ordinal())).thenReturn(List.of(rows));
        }
    }

    @Test
    void confirmedRowIsIncludedAndActionQueriesAgree() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash actionBlock = hash("confirmed-action");
        f.canonicalConfirmed(actionBlock, 10L);
        SecurityActionInfo action = actionInfo("tok", 1L);
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, action.toByteArray(), "issuer");
        String actionId = action.computeActionId();

        Sha256Hash claimBlock = hash("confirmed-claim");
        f.canonicalConfirmed(claimBlock, 11L);
        UserData claimRow = userData(claimBlock, BlockType.BLOCKTYPE_SECURITY_CLAIM,
                SecurityClaimInfo.DATA_CLASS_NAME, claimBytes(actionId), "holder");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        SecurityQueryService service = new SecurityQueryService();
        List<Map<String, Object>> actions = service.actions(f.store, null);
        assertEquals(1, actions.size());
        assertEquals(actionId, actions.get(0).get("actionid"));
        Map<String, Object> one = service.action(f.store, actionId);
        assertNotNull(one);
        assertEquals(actionId, one.get("actionid"));
        List<Map<String, Object>> claims = service.claims(f.store, actionId);
        assertEquals(1, claims.size());
        assertEquals(actionId, claims.get(0).get("actionid"));
    }

    @Test
    void unconfirmedRowIsExcludedEvenWhenLocalFlagIsSet() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash actionBlock = hash("local-flag-action");
        // A stale node-local blocks.confirmed flag must never make a row visible.
        when(f.store.isBlockConfirmed(actionBlock)).thenReturn(true);
        SecurityActionInfo action = actionInfo("tok", 2L);
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, action.toByteArray(), "issuer");
        String actionId = action.computeActionId();
        UserData claimRow = userData(hash("local-flag-claim"),
                BlockType.BLOCKTYPE_SECURITY_CLAIM, SecurityClaimInfo.DATA_CLASS_NAME,
                claimBytes(actionId), "holder");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        SecurityQueryService service = new SecurityQueryService();
        assertTrue(service.actions(f.store, null).isEmpty());
        assertNull(service.action(f.store, actionId));
        assertTrue(service.claims(f.store, actionId).isEmpty());
    }

    @Test
    void sideBranchAndAboveFloorUnconfirmedRowsAreExcluded() throws Exception {
        Fixture f = new Fixture();
        SecurityActionInfo canonical = actionInfo("tok", 3L);
        UserData canonicalRow = userData(hash("floor-canonical"), BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, canonical.toByteArray(), "issuer");
        installFloor(f, canonicalRow);

        // Below-floor side-branch row: owning block is not on the canonical
        // floor membership image and not canonically confirmed.
        SecurityActionInfo side = actionInfo("tok", 4L);
        UserData sideRow = userData(hash("side-branch-block"),
                BlockType.BLOCKTYPE_SECURITY_ACTION, SecurityActionInfo.DATA_CLASS_NAME,
                side.toByteArray(), "issuer");
        // Above-floor unconfirmed row: evaluation proves it is above the floor.
        SecurityActionInfo above = actionInfo("tok", 5L);
        Sha256Hash aboveBlock = hash("above-floor-unconfirmed");
        UserData aboveRow = userData(aboveBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, above.toByteArray(), "issuer");
        f.evaluation(aboveBlock, FLOOR_CL + 10L, false);
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, canonicalRow, sideRow, aboveRow);

        SecurityQueryService service = new SecurityQueryService();
        List<Map<String, Object>> actions = service.actions(f.store, null);
        assertEquals(1, actions.size());
        assertEquals(canonical.computeActionId(), actions.get(0).get("actionid"));
    }

    @Test
    void prunedOrAbsentHeaderRowAtVerifiedFloorUsesMembershipAndParity() throws Exception {
        Fixture f = new Fixture();
        SecurityActionInfo action = actionInfo("tok", 6L);
        String actionId = action.computeActionId();
        Sha256Hash actionBlock = hash("absent-header-action");
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, action.toByteArray(), "issuer");
        Sha256Hash claimBlock = hash("pruned-header-claim");
        UserData claimRow = userData(claimBlock, BlockType.BLOCKTYPE_SECURITY_CLAIM,
                SecurityClaimInfo.DATA_CLASS_NAME, claimBytes(actionId), "holder");
        installFloor(f, actionRow, claimRow);
        // Owner header absent for the action; for the claim the block row is
        // still present below the floor and its bytes are pruned.
        f.evaluation(claimBlock, FLOOR_CL - 500L, false);
        when(f.store.isBlockPruned(claimBlock)).thenReturn(true);
        // The local flag is deliberately false: membership is the proof.
        when(f.store.isBlockConfirmed(any(Sha256Hash.class))).thenReturn(false);
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        SecurityQueryService service = new SecurityQueryService();
        assertEquals(1, service.actions(f.store, null).size());
        assertEquals(actionId, service.action(f.store, actionId).get("actionid"));
        List<Map<String, Object>> claims = service.claims(f.store, actionId);
        assertEquals(1, claims.size());
        assertEquals(actionId, claims.get(0).get("actionid"));
    }

    @Test
    void missingOrMismatchedFloorMembershipDefersInsteadOfDropping() throws Exception {
        SecurityActionInfo action = actionInfo("tok", 7L);
        Sha256Hash block = hash("floor-unreadable");
        UserData row = userData(block, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, action.toByteArray(), "issuer");
        SecurityQueryService service = new SecurityQueryService();

        // Floor record present but membership header missing.
        Fixture missingMembership = new Fixture();
        installFloor(missingMembership, row);
        missingMembership.posState.remove("snapfloor\0membership");
        missingMembership.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        assertThrows(TransientCheckException.class,
                () -> service.actions(missingMembership.store, null));

        // Floor membership image missing.
        Fixture missingImage = new Fixture();
        installFloor(missingImage, row);
        missingImage.posState.remove("snapfloor\0mtree_payment");
        missingImage.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        assertThrows(TransientCheckException.class,
                () -> service.actions(missingImage.store, null));

        // Stored value disagrees with the verified floor membership valueHash.
        Fixture valueMismatch = new Fixture();
        installFloor(valueMismatch, row);
        tamperImageValue(valueMismatch);
        valueMismatch.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        assertThrows(TransientCheckException.class,
                () -> service.actions(valueMismatch.store, null));

        // Store read failure while loading floor metadata defers.
        Fixture readFailure = new Fixture();
        installFloor(readFailure, row);
        readFailure.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        when(readFailure.store.getPosState("snapfloor", "membership"))
                .thenThrow(new BlockStoreException("database unavailable"));
        assertThrows(TransientCheckException.class,
                () -> service.actions(readFailure.store, null));
    }

    @Test
    void belowPrunedFloorWithoutVerifiedSnapshotFloorReportsPrunedHistory() throws Exception {
        Fixture f = new Fixture();
        f.pruneFloor(100L);
        Sha256Hash block = hash("below-prune-floor");
        f.evaluation(block, 50L, false);
        SecurityActionInfo action = actionInfo("tok", 8L);
        UserData row = userData(block, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, action.toByteArray(), "issuer");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);

        SecurityQueryService service = new SecurityQueryService();
        PrunedHistoryException error = assertThrows(PrunedHistoryException.class,
                () -> service.actions(f.store, null));
        assertEquals("pruned history: security " + block + " is below retained floor 100",
                error.getMessage());
    }

    @Test
    void malformedRowIsIgnoredSafely() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash block = hash("malformed-confirmed");
        f.canonicalConfirmed(block, 12L);
        UserData malformed = userData(block, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionInfo.DATA_CLASS_NAME, "not-a-security-action".getBytes(
                        StandardCharsets.UTF_8), "issuer");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, malformed);

        SecurityQueryService service = new SecurityQueryService();
        assertTrue(service.actions(f.store, null).isEmpty());
    }

    private static SecurityActionInfo actionInfo(String tokenId, long sequence) {
        SecurityActionInfo action = new SecurityActionInfo();
        action.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        action.setAssetClass("EQUITY");
        action.setTokenId(tokenId);
        action.setSequence(sequence);
        action.setRecordChainlength(10L);
        action.setExChainlength(9L);
        action.setPayChainlength(11L);
        action.setTermsHash("terms");
        action.setLegalDocHash("legal");
        action.setEntitlementRoot("root");
        action.setEntitlementTotal(BigInteger.TEN);
        action.setPayoutTokenId("payout-token");
        action.setPayoutPool(BigInteger.TEN);
        action.setAmountPerUnit(BigInteger.ONE);
        return action;
    }

    private static byte[] claimBytes(String actionId) {
        SecurityClaimInfo claim = new SecurityClaimInfo();
        claim.setActionId(actionId);
        claim.setClaimType(SecurityClaimType.DIVIDEND.name());
        claim.setAddressHash("addr");
        claim.setAmount(BigInteger.ONE);
        claim.setPayoutTokenId("payout-token");
        claim.setPayoutAmount(BigInteger.ONE);
        return claim.toByteArray();
    }

    private static UserData userData(Sha256Hash blockHash, BlockType type, String dataClass,
            byte[] data, String pubKey) {
        UserData row = new UserData();
        row.setBlockhash(blockHash);
        row.setBlocktype(type.ordinal());
        row.setDataclassname(dataClass);
        row.setData(data);
        row.setPubKey(pubKey);
        return row;
    }

    private static Sha256Hash hash(String seed) {
        return Sha256Hash.of(seed.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] fixed32(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed + i);
        }
        return out;
    }

    /** Canonical ROW_HASH leaf for a userdata row, per A.1/A.6. */
    private static StateTree.Leaf canonicalLeaf(UserData row) {
        List<Object> values = new ArrayList<>();
        values.add(row.getBlockhash().getBytes());
        values.add(row.getDataclassname());
        values.add(row.getData());
        values.add(row.getPubKey());
        values.add(Long.valueOf(row.getBlocktype()));
        return StateRows.rowHashLeaf("userdata", USERDATA_COLUMNS, values);
    }

    /** Installs a verified local floor + membership/image + terminator for rows. */
    private static void installFloor(Fixture f, UserData... floorRows) {
        String namespace = net.bigtai.state.StateSnapshotBuilder.namespaceForModule("payment");
        List<StateTree.Leaf> leaves = new ArrayList<>();
        for (UserData row : floorRows) {
            leaves.add(canonicalLeaf(row));
        }
        leaves.sort((a, b) -> Arrays.compareUnsigned(
                StateTree.keyHash(namespace, a.keyMaterial()),
                StateTree.keyHash(namespace, b.keyMaterial())));
        byte[] moduleRoot = StateTree.root(namespace, leaves);
        List<FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>();
        List<byte[]> keyHashes = new ArrayList<>();
        for (StateTree.Leaf leaf : leaves) {
            imageLeaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial(),
                    StateTree.valueHash(leaf.valueBytes())));
            keyHashes.add(StateTree.keyHash(namespace, leaf.keyMaterial()));
        }
        FloorMembershipImage image = new FloorMembershipImage(moduleRoot, imageLeaves);
        byte[] keySetDigest = SnapshotRecords.keySetDigest("payment", imageLeaves.size(),
                keyHashes);
        FloorMembership.MembershipModule membershipModule =
                new FloorMembership.MembershipModule("payment", moduleRoot,
                        imageLeaves.size(), FloorMembershipImage.encodedSize(image.leaves),
                        keySetDigest);
        SnapshotFloor.ModuleEntry floorModule = new SnapshotFloor.ModuleEntry("payment", 1L,
                moduleRoot, new byte[32], imageLeaves.size(), 0L);
        byte[] stateRoot = SnapshotRecords.stateRoot(List.of(floorModule));
        byte[] coverageDigest = fixed32(200);
        byte[] checkpointHash = fixed32(201);
        SnapshotFloor floor = new SnapshotFloor(SnapshotConstants.SCHEMA_VERSION_BASELINE, 1L,
                fixed32(202), 0L, "test-chain", fixed32(203), checkpointHash, FLOOR_CL,
                FLOOR_SLOT, FLOOR_CL / SLOTS_PER_EPOCH, stateRoot, new byte[32], new byte[32],
                coverageDigest, List.of(floorModule),
                SnapshotConstants.expectedHeaderAnchorChainlength(FLOOR_CL), fixed32(204),
                SnapshotFloor.FLOOR_SOURCE_LOCAL, SnapshotFloor.FLAG_VERIFIED);
        FloorMembership membership = new FloorMembership(stateRoot, coverageDigest, FLOOR_CL,
                List.of(membershipModule));
        f.posState.put("snapfloor\0floor", floor.encode());
        f.posState.put("snapfloor\0membership", membership.encode());
        f.posState.put("snapfloor\0mtree_payment", image.encode());
        FloorTerminator terminator = new FloorTerminator(
                new FloorTerminator.Header(checkpointHash, FLOOR_CL,
                        FLOOR_CL / SLOTS_PER_EPOCH, FLOOR_SLOT,
                        FLOOR_CL / SLOTS_PER_EPOCH - 1L, true),
                List.of(), List.of(), List.of(),
                new FloorTerminator.DigestRow(stateRoot, new byte[32], new byte[32],
                        coverageDigest));
        f.posState.put("ancckpt\0floor_" + Utils.HEX.encode(checkpointHash),
                terminator.toBytes());
    }

    /** Re-encodes the membership image with a different value hash for the first leaf. */
    private static void tamperImageValue(Fixture f) {
        String namespace = net.bigtai.state.StateSnapshotBuilder.namespaceForModule("payment");
        byte[] raw = f.posState.get("snapfloor\0mtree_payment");
        FloorMembershipImage image = FloorMembershipImage.decode(raw);
        List<FloorMembershipImage.ImageLeaf> tampered = new ArrayList<>();
        boolean first = true;
        for (FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (first) {
                byte[] other = new byte[32];
                other[0] = (byte) 0x7f;
                tampered.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial, other));
                first = false;
            } else {
                tampered.add(leaf);
            }
        }
        FloorMembershipImage changed = new FloorMembershipImage(image.moduleRoot, image.leafCount,
                tampered);
        // Keep ordering canonical under the module namespace.
        f.posState.put("snapfloor\0mtree_payment", changed.encode(namespace));
    }
}
