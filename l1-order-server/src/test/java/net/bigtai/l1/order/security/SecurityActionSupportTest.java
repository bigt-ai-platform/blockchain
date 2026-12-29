package net.bigtai.l1.order.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.concurrent.atomic.AtomicReference;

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
import net.bigtai.server.service.base.ServiceBaseConfirmation;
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
 * Canonical visibility for security action/claim lookups used by consensus
 * pre-confirm rules: canonical branch/queued/verified-floor membership,
 * exclusion of local-flag/side-branch rows, same-pass duplicate prevention,
 * and fail-closed deferred/pruned errors.
 */
class SecurityActionSupportTest {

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
    void confirmedActionAndClaimAreIncluded() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash actionBlock = hash("confirmed-action");
        f.canonicalConfirmed(actionBlock, 10L);
        SecurityActionInfo action = actionInfo("tok", 1L);
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, action.toByteArray(), "issuer");
        String actionId = action.computeActionId();

        Sha256Hash claimBlock = hash("confirmed-claim");
        f.canonicalConfirmed(claimBlock, 11L);
        SecurityClaimInfo claim = claimInfo(actionId);
        UserData claimRow = userData(claimBlock, BlockType.BLOCKTYPE_SECURITY_CLAIM,
                SecurityActionSupport.CLAIM_DATA_CLASS, claim.toByteArray(), "holder");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        SecurityActionSupport.StoredAction stored =
                SecurityActionSupport.confirmedAction(f.store, actionId);
        assertNotNull(stored);
        assertEquals(actionId, stored.info.computeActionId());
        SecurityActionSupport.StoredAction latest =
                SecurityActionSupport.latestConfirmedAction(f.store, "tok");
        assertNotNull(latest);
        assertEquals(1L, latest.info.getSequence());
        assertTrue(SecurityActionSupport.isNullifierUsed(f.store, claim.computeNullifier()));
    }

    @Test
    void localUnconfirmedFlagIsNotTrusted() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash actionBlock = hash("local-flag-action");
        when(f.store.isBlockConfirmed(actionBlock)).thenReturn(true);
        SecurityActionInfo action = actionInfo("tok", 2L);
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, action.toByteArray(), "issuer");
        String actionId = action.computeActionId();
        SecurityClaimInfo claim = claimInfo(actionId);
        UserData claimRow = userData(hash("local-flag-claim"), BlockType.BLOCKTYPE_SECURITY_CLAIM,
                SecurityActionSupport.CLAIM_DATA_CLASS, claim.toByteArray(), "holder");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        assertNull(SecurityActionSupport.confirmedAction(f.store, actionId));
        assertNull(SecurityActionSupport.latestConfirmedAction(f.store, "tok"));
        assertFalse(SecurityActionSupport.isNullifierUsed(f.store, claim.computeNullifier()));
    }

    @Test
    void sideBranchAndAboveFloorUnconfirmedRowsAreExcluded() throws Exception {
        Fixture f = new Fixture();
        SecurityActionInfo canonicalAction = actionInfo("tok", 3L);
        UserData canonicalRow = userData(hash("floor-canonical"),
                BlockType.BLOCKTYPE_SECURITY_ACTION, SecurityActionSupport.ACTION_DATA_CLASS,
                canonicalAction.toByteArray(), "issuer");
        installFloor(f, canonicalRow);

        SecurityActionInfo sideAction = actionInfo("tok", 4L);
        UserData sideRow = userData(hash("side-branch-block"),
                BlockType.BLOCKTYPE_SECURITY_ACTION, SecurityActionSupport.ACTION_DATA_CLASS,
                sideAction.toByteArray(), "issuer");

        SecurityActionInfo aboveAction = actionInfo("tok", 5L);
        Sha256Hash aboveBlock = hash("above-floor-unconfirmed");
        UserData aboveRow = userData(aboveBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, aboveAction.toByteArray(), "issuer");
        f.evaluation(aboveBlock, FLOOR_CL + 10L, false);
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, canonicalRow, sideRow, aboveRow);

        SecurityActionSupport.StoredAction latest =
                SecurityActionSupport.latestConfirmedAction(f.store, "tok");
        assertNotNull(latest);
        assertEquals(3L, latest.info.getSequence());
        assertNotNull(SecurityActionSupport.confirmedAction(f.store,
                canonicalAction.computeActionId()));
        assertNull(SecurityActionSupport.confirmedAction(f.store,
                sideAction.computeActionId()));
        assertNull(SecurityActionSupport.confirmedAction(f.store,
                aboveAction.computeActionId()));
    }

    @Test
    void prunedOrAbsentHeaderAtVerifiedFloorIsIncludedByMembershipProof() throws Exception {
        Fixture f = new Fixture();
        SecurityActionInfo action = actionInfo("tok", 6L);
        String actionId = action.computeActionId();
        Sha256Hash actionBlock = hash("absent-header-action");
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, action.toByteArray(), "issuer");
        SecurityClaimInfo claim = claimInfo(actionId);
        Sha256Hash claimBlock = hash("pruned-header-claim");
        UserData claimRow = userData(claimBlock, BlockType.BLOCKTYPE_SECURITY_CLAIM,
                SecurityActionSupport.CLAIM_DATA_CLASS, claim.toByteArray(), "holder");
        installFloor(f, actionRow, claimRow);
        // Claim header is still present below the floor with pruned bytes; the
        // action header is absent. Membership is the only proof for both.
        f.evaluation(claimBlock, FLOOR_CL - 500L, false);
        when(f.store.isBlockPruned(claimBlock)).thenReturn(true);
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        SecurityActionSupport.StoredAction stored =
                SecurityActionSupport.confirmedAction(f.store, actionId);
        assertNotNull(stored);
        assertEquals(actionBlock, stored.blockHash);
        SecurityActionSupport.StoredAction latest =
                SecurityActionSupport.latestConfirmedAction(f.store, "tok");
        assertNotNull(latest);
        assertEquals(6L, latest.info.getSequence());
        assertTrue(SecurityActionSupport.isNullifierUsed(f.store, claim.computeNullifier()));
    }

    @Test
    void queuedCurrentPassRowIsIncludedAndPreventsDuplicates() throws Exception {
        Fixture f = new Fixture();
        SecurityActionInfo action = actionInfo("tok", 1L);
        String actionId = action.computeActionId();
        Sha256Hash actionBlock = hash("queued-action");
        UserData actionRow = userData(actionBlock, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, action.toByteArray(), "issuer");
        SecurityClaimInfo claim = claimInfo(actionId);
        Sha256Hash claimBlock = hash("queued-claim");
        UserData claimRow = userData(claimBlock, BlockType.BLOCKTYPE_SECURITY_CLAIM,
                SecurityActionSupport.CLAIM_DATA_CLASS, claim.toByteArray(), "holder");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, actionRow);
        f.rows(BlockType.BLOCKTYPE_SECURITY_CLAIM, claimRow);

        // The pass queue is thread-local: use a throwaway thread so the queued
        // rows never leak into another test.
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<SecurityActionSupport.StoredAction> stored = new AtomicReference<>();
        AtomicReference<SecurityActionSupport.StoredAction> latest = new AtomicReference<>();
        AtomicReference<Boolean> nullifierUsed = new AtomicReference<>();
        Thread pass = new Thread(() -> {
            try {
                ServiceBaseConfirmation.queueBlockEvaluation(actionBlock, 20L, true, f.store);
                ServiceBaseConfirmation.queueBlockEvaluation(claimBlock, 21L, true, f.store);
                stored.set(SecurityActionSupport.confirmedAction(f.store, actionId));
                latest.set(SecurityActionSupport.latestConfirmedAction(f.store, "tok"));
                nullifierUsed.set(SecurityActionSupport.isNullifierUsed(f.store,
                        claim.computeNullifier()));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        pass.start();
        pass.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        assertNotNull(stored.get(), "queued action row must be visible in this pass");
        assertNotNull(latest.get(), "queued action row must advance the sequence check");
        assertEquals(1L, latest.get().info.getSequence());
        assertTrue(nullifierUsed.get(), "queued claim row must consume its nullifier in this pass");
    }

    @Test
    void unreadableFloorProofDefersInsteadOfDroppingRows() throws Exception {
        SecurityActionInfo action = actionInfo("tok", 7L);
        Sha256Hash block = hash("floor-unreadable");
        UserData row = userData(block, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, action.toByteArray(), "issuer");
        String actionId = action.computeActionId();

        // Missing membership header.
        Fixture missingMembership = new Fixture();
        installFloor(missingMembership, row);
        missingMembership.posState.remove("snapfloor\0membership");
        missingMembership.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        assertThrows(TransientCheckException.class,
                () -> SecurityActionSupport.confirmedAction(missingMembership.store, actionId));

        // Missing floor terminator.
        Fixture missingTerminator = new Fixture();
        installFloor(missingTerminator, row);
        missingTerminator.posState.remove("ancckpt\0floor_"
                + Utils.HEX.encode(fixed32(201)));
        missingTerminator.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        assertThrows(TransientCheckException.class,
                () -> SecurityActionSupport.latestConfirmedAction(missingTerminator.store, "tok"));

        // Unreadable snapfloor record.
        Fixture unreadable = new Fixture();
        installFloor(unreadable, row);
        unreadable.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);
        when(unreadable.store.getPosState("snapfloor", "floor"))
                .thenThrow(new BlockStoreException("database unavailable"));
        assertThrows(TransientCheckException.class,
                () -> SecurityActionSupport.confirmedAction(unreadable.store, actionId));
    }

    @Test
    void belowRetainedFloorWithoutProofReportsCanonicalPrunedHistory() throws Exception {
        Fixture f = new Fixture();
        f.pruneFloor(100L);
        Sha256Hash block = hash("below-prune-floor");
        f.evaluation(block, 50L, false);
        SecurityActionInfo action = actionInfo("tok", 8L);
        UserData row = userData(block, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS, action.toByteArray(), "issuer");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, row);

        PrunedHistoryException error = assertThrows(PrunedHistoryException.class,
                () -> SecurityActionSupport.confirmedAction(f.store, action.computeActionId()));
        assertEquals("pruned history: security " + block + " is below retained floor 100",
                error.getMessage());
    }

    @Test
    void malformedRowsRemainIgnored() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash block = hash("malformed-confirmed");
        f.canonicalConfirmed(block, 12L);
        UserData malformed = userData(block, BlockType.BLOCKTYPE_SECURITY_ACTION,
                SecurityActionSupport.ACTION_DATA_CLASS,
                "not-a-security-action".getBytes(StandardCharsets.UTF_8), "issuer");
        f.rows(BlockType.BLOCKTYPE_SECURITY_ACTION, malformed);

        assertNull(SecurityActionSupport.confirmedAction(f.store, "any"));
        assertNull(SecurityActionSupport.latestConfirmedAction(f.store, "tok"));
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

    private static SecurityClaimInfo claimInfo(String actionId) {
        SecurityClaimInfo claim = new SecurityClaimInfo();
        claim.setActionId(actionId);
        claim.setClaimType(SecurityClaimType.DIVIDEND.name());
        claim.setAddressHash("addr");
        claim.setAmount(BigInteger.ONE);
        claim.setPayoutTokenId("payout-token");
        claim.setPayoutAmount(BigInteger.ONE);
        claim.computeNullifier();
        return claim;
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
}
