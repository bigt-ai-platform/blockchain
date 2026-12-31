package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * 2026-12-26 review finding 2: a single-record bridge-sidecar SLASHING proof is
 * adjudicated at the SLASHING block's own chain position. When its parent sits
 * before epoch E finalizes, standalone admission, sweep/confirmation with a
 * later beacon parent, and application must all refuse it. A silent
 * no-outcome apply is not allowed.
 */
class BridgeSidecarSlashAnchorParityTest {

    @Test
    void ownPositionAnchorIsUsedByAdmissionConfirmationAndApply() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(2L);
        params.setBridgeLightClientEnabled(true);
        long slots = params.getSlotsPerEpoch();
        BranchTestStore store = new BranchTestStore(params);
        BlockStoreInterface storeProxy = store.proxy();

        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Block b1 = beacon(params, genesis, 1L);
        store.putBlock(b1, 1L, true);
        Block b2 = beacon(params, b1, 2L); // epoch 1 canonical boundary
        store.putBlock(b2, 2L, true);
        Block b3 = beacon(params, b2, 3L);
        store.putBlock(b3, 3L, true);
        Block b4 = beacon(params, b3, 4L); // epoch 2 boundary, has finality proof
        store.putBlock(b4, 4L, true);
        Block confirming = beacon(params, b4, 5L);
        store.putBlock(confirming, 5L, true);

        // The confirming beacon's reward parent (b4) proves epoch 1 finalized;
        // the SLASHING block's own parent (b1) is before any finalized epoch.
        store.pos.put("ancckpt/fold_" + Utils.HEX.encode(b4.getHash().getBytes()),
                ("V|2\nH|" + b4.getHash() + "|4|0|1|1\nG|1\n").getBytes(StandardCharsets.UTF_8));
        assertNull(CasperService.finalizedAnchorOnAncestry(b1, storeProxy, slots),
                "precondition: the SLASHING block's own position has no finalized epoch");
        CasperService.ChainFinalityAnchor confirmingAnchor =
                CasperService.finalizedAnchorOnAncestry(b4, storeProxy, slots);
        assertNotNull(confirmingAnchor,
                "precondition: the confirming beacon's parent has finalized epoch 1");
        assertTrue(confirmingAnchor.epoch() >= 1L);

        PQKey validator = PQKey.createNewMLDSA();
        StakeRecord deposit = new StakeRecord(validator.getPubKey(),
                StakeService.MIN_STAKE, validator.getPubKeyHash());
        deposit.setActivatedEpoch(0L);
        store.saveStakeDeposit(deposit);

        // A single record naming the canonical boundary with a wrong root is
        // slashable at the confirming anchor but not at the block's own parent.
        Sha256Hash wrongRoot = Sha256Hash.of("wrong-claimed-root".getBytes());
        BridgeSigningRecord record = record(validator, params, 1L, b2.getHash(), wrongRoot);

        Block slashing = slashingBlock(params, b1, record);
        assertNotNull(slashing.getHash());

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, Json.jsonmapper());
        Method checkSlashing = ServiceBaseCheck.class.getDeclaredMethod("checkSlashingSolidity",
                Block.class, boolean.class, BlockStoreInterface.class);
        checkSlashing.setAccessible(true);

        // Standalone admission (no reference anchor).
        InvocationTargetException standalone = assertThrows(InvocationTargetException.class,
                () -> checkSlashing.invoke(check, slashing, true, storeProxy));
        assertTrue(standalone.getCause() instanceof BlockInvalidException,
                "standalone validation must reject evidence that is not finalized at the block's position");

        // Confirmation / sweep validation with a later confirming-beacon anchor
        // must reach the SAME verdict (the caller anchor cannot change it).
        ServiceBaseCheck confirmingCheck = new ServiceBaseCheck(mock(ServerConfiguration.class),
                params, null, Json.jsonmapper());
        confirmingCheck.withReferenceSlashAnchor(b4.getHash());
        InvocationTargetException confirmed = assertThrows(InvocationTargetException.class,
                () -> checkSlashing.invoke(confirmingCheck, slashing, true, storeProxy));
        assertTrue(confirmed.getCause() instanceof BlockInvalidException,
                "confirmation must reach the same invalid verdict as standalone validation");

        // Application must fail loudly instead of silently returning with no
        // outcome when the evidence does not re-validate at the own position.
        StakeService stakeService = new StakeService();
        Field np = StakeService.class.getDeclaredField("networkParameters");
        np.setAccessible(true);
        np.set(stakeService, params);
        assertThrows(TransientCheckException.class,
                () -> stakeService.applySlashingBlockDeferred(slashing, storeProxy, 4L,
                        confirming.getHash()),
                "a validation/apply mismatch must throw a transient abort, never a silent no-op");
    }

    private static void assertNull(Object value, String message) {
        org.junit.jupiter.api.Assertions.assertNull(value, message);
    }

    private static BridgeSigningRecord record(PQKey key, TestParams params, long epoch,
            Sha256Hash checkpoint, Sha256Hash root) {
        Sha256Hash set = Sha256Hash.of("sidecar-set".getBytes());
        Sha256Hash prevCheckpoint = Sha256Hash.of("prev-checkpoint".getBytes());
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(),
                epoch - 1, prevCheckpoint, epoch, checkpoint, set, root);
        BridgeSigningRecord record = new BridgeSigningRecord();
        record.setChainId(params.getChainId());
        record.setPreviousEpoch(epoch - 1);
        record.setPreviousCheckpoint(prevCheckpoint.toString());
        record.setEpoch(epoch);
        record.setCheckpoint(checkpoint.toString());
        record.setValidatorSetHash(set.toString());
        record.setConfirmedBlocksRoot(root.toString());
        record.setSignerPubkey(Utils.HEX.encode(key.getPubKey()));
        record.setSignature(Utils.HEX.encode(key.sign(digest).serialize()));
        assertTrue(record.structurallyValid());
        return record;
    }

    private static Block beacon(TestParams params, Block parent, long chainlength) {
        Block b = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), chainlength, 0);
        RewardInfo info = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(info.toByteArray());
        b.addTransaction(reward);
        b.invalidateTransactionHashes();
        return b;
    }

    private static Block slashingBlock(TestParams params, Block parent,
            BridgeSigningRecord record) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(parent.getHeight() + 1);
        Map<String, Object> data = new HashMap<>();
        data.put("bridgeSigning1", record);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
