package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ConsensusFixMetrics;

/**
 * R5 (2026-12-25 review): bridge sidecar slashing evidence follows the normal
 * block acceptance lifecycle: an applying container removes the validator from
 * the active set, a duplicate container is consumed once, a reorg restores the
 * validator, and the evidence can be resubmitted on the winning branch.
 */
class BridgeSidecarLifecycleTest {

    private static BridgeSigningRecord record(PQKey key, String chainId, long previousEpoch,
            Sha256Hash previousCheckpoint, long epoch, Sha256Hash checkpoint,
            Sha256Hash validatorSetHash, Sha256Hash root) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, previousEpoch,
                previousCheckpoint, epoch, checkpoint, validatorSetHash, root);
        BridgeSigningRecord record = new BridgeSigningRecord();
        record.setChainId(chainId);
        record.setPreviousEpoch(previousEpoch);
        record.setPreviousCheckpoint(previousCheckpoint.toString());
        record.setEpoch(epoch);
        record.setCheckpoint(checkpoint.toString());
        record.setValidatorSetHash(validatorSetHash.toString());
        record.setConfirmedBlocksRoot(root.toString());
        record.setSignerPubkey(Utils.HEX.encode(key.getPubKey()));
        record.setSignature(Utils.HEX.encode(key.sign(digest).serialize()));
        return record;
    }

    private static Block slashingBlock(NetworkParameters params, Block parent,
            BridgeSigningRecord first, BridgeSigningRecord second) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(Map.of(
                "bridgeSigning1", first, "bridgeSigning2", second)));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static void saveActivation(BranchTestStore store, Sha256Hash stakeHash,
            Sha256Hash confirmingBeacon, long activationEpoch) throws Exception {
        store.proxy().savePosState(StakeService.STAKE_ACTIVATION_SERVICE,
                stakeHash + ":" + confirmingBeacon,
                Long.toString(activationEpoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static boolean containsPubkey(List<StakeRecord> records, byte[] pubkey) {
        return records.stream().anyMatch(row -> row != null
                && Arrays.equals(row.getPubkey(), pubkey));
    }

    @Test
    void bridgeEvidenceAppliesOnceRemovesValidatorAndReorgRestoresIt() throws Exception {
        NetworkParameters params = new TestParams();
        // F5 (2026-12-26 review): bridge-sidecar slashing applies only on a
        // light-client chain.
        params.setBridgeLightClientEnabled(true);
        long slots = params.getSlotsPerEpoch();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        PQKey validator = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, validator,
                StakeService.MIN_STAKE, 1);
        store.putBlock(stake, 1L, true);
        long firstChainlength = 4L * slots;
        Block firstBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                firstChainlength, List.of(stake.getHash()));
        store.putBlock(firstBeacon, firstChainlength, true);
        BranchFactTestSupport.recordConfirmed(firstBeacon, List.of(stake), store.proxy());
        // The fixture applies the activation immediately; without the durable
        // branch activation fact the fold replays the seed lookahead waite (epoch 9),
        // after the evidence epoch.
        saveActivation(store, stake.getHash(), firstBeacon.getHash(), 0L);
        StakeRecord live = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                validator.getPubKeyHash());
        live.setBlockHash(stake.getHash());
        live.setActivatedEpoch(0);
        store.saveStakeDeposit(live);
        assertTrue(containsPubkey(store.proxy().getActiveStakeDepositsOnAncestry(0,
                firstBeacon.getHash()), validator.getPubKey()));

        Sha256Hash prev = Sha256Hash.of("bridge-prev".getBytes());
        Sha256Hash set = Sha256Hash.of("bridge-set".getBytes());
        Sha256Hash root = Sha256Hash.of("bridge-root".getBytes());
        // The stake is confirmed at the first beacon (epoch 4) and activates at
        // epoch 5, so the offence target epoch is the confirming epoch 5.
        BridgeSigningRecord a = record(validator, params.getChainId(), 4, prev, 5,
                Sha256Hash.of("bridge-cp-a".getBytes()), set, root);
        BridgeSigningRecord b = record(validator, params.getChainId(), 4, prev, 5,
                Sha256Hash.of("bridge-cp-b".getBytes()), set, root);
        Block slashing = slashingBlock(params, firstBeacon, a, b);
        store.putBlock(slashing, firstChainlength, true);
        long laterChainlength = 5L * slots;
        Block laterBeacon = BranchFactTestSupport.beacon(params, firstBeacon,
                firstBeacon.getHash(), laterChainlength, List.of(slashing.getHash()));
        store.putBlock(laterBeacon, laterChainlength, true);
        BranchFactTestSupport.recordConfirmed(laterBeacon, List.of(slashing), store.proxy());

        StakeService service = new StakeService();
        Field field = StakeService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(service, params);
        long burnPosition = laterChainlength - 1;
        service.applySlashingBlockDeferred(slashing, store.proxy(), burnPosition,
                laterBeacon.getHash());
        service.applySlashingConfirmed(slashing, burnPosition / slots, store.proxy(),
                laterBeacon.getHash(), burnPosition);
        StakeRecord afterApply = store.getStakeDeposit(validator.getPubKey());
        assertNotNull(afterApply);
        assertTrue(afterApply.isSlashed(),
                "R5: the bridge sidecar slashing block must slash its signer");
        assertFalse(containsPubkey(store.proxy().getActiveStakeDepositsOnAncestry(0,
                laterBeacon.getHash()), validator.getPubKey()),
                "R5: a slashed validator is removed from the active set");

        // A duplicate container for the same bridge evidence is consumed once.
        Block duplicate = slashingBlock(params, firstBeacon, b, a);
        store.putBlock(duplicate, laterChainlength - 1, true);
        long beforeDuplicate = ConsensusFixMetrics.duplicateSlashSkipped();
        service.applySlashingBlockDeferred(duplicate, store.proxy(), laterChainlength - 2,
                laterBeacon.getHash());
        service.applySlashingConfirmed(duplicate, burnPosition / slots, store.proxy(),
                laterBeacon.getHash(), laterChainlength - 2);
        assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed());
        assertTrue(ConsensusFixMetrics.duplicateSlashSkipped() > beforeDuplicate,
                "R5: resubmitting the same bridge offence on the same branch is a consumed no-op");

        // Reorg away from the branch carrying the slashing block.
        Block survivingBeacon = BranchFactTestSupport.beacon(params, firstBeacon,
                firstBeacon.getHash(), laterChainlength, List.of());
        store.putBlock(survivingBeacon, laterChainlength, true);
        BranchFactTestSupport.recordConfirmed(survivingBeacon, List.of(), store.proxy());
        store.maxConfirmedReward = new TXReward(survivingBeacon.getHash(), true, false,
                firstBeacon.getHash(), Sha256Hash.ZERO_HASH, laterChainlength);
        store.proxy().updateBlockEvaluationConfirmed(laterBeacon.getHash(), false);
        store.proxy().updateBlockEvaluationConfirmed(slashing.getHash(), false);
        store.proxy().updateBlockEvaluationConfirmed(duplicate.getHash(), false);
        service.revertSlashingBlock(slashing, store.proxy());
        StakeRecord afterRevert = store.getStakeDeposit(validator.getPubKey());
        assertNotNull(afterRevert);
        assertFalse(afterRevert.isSlashed(),
                "R5: reverting the slashing block must restore the validator");
        assertTrue(containsPubkey(store.proxy().getActiveStakeDepositsOnAncestry(0,
                survivingBeacon.getHash()), validator.getPubKey()),
                "R5: the restored validator is active again on the surviving branch");

        // Resubmission on the winning branch applies the evidence again once.
        long resubmitChainlength = 6L * slots;
        Block resubmitBeacon = BranchFactTestSupport.beacon(params, firstBeacon,
                firstBeacon.getHash(), resubmitChainlength, List.of(slashing.getHash()));
        store.putBlock(resubmitBeacon, resubmitChainlength, true);
        BranchFactTestSupport.recordConfirmed(resubmitBeacon, List.of(slashing), store.proxy());
        store.maxConfirmedReward = new TXReward(resubmitBeacon.getHash(), true, false,
                firstBeacon.getHash(), Sha256Hash.ZERO_HASH, resubmitChainlength);
        store.proxy().updateBlockEvaluationConfirmed(slashing.getHash(), true);
        long resubmitPosition = resubmitChainlength - 1;
        service.applySlashingBlockDeferred(slashing, store.proxy(), resubmitPosition,
                resubmitBeacon.getHash());
        service.applySlashingConfirmed(slashing, resubmitPosition / slots, store.proxy(),
                resubmitBeacon.getHash(), resubmitPosition);
        assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed(),
                "R5: resubmitted bridge evidence must slash the restored validator again");
        assertFalse(containsPubkey(store.proxy().getActiveStakeDepositsOnAncestry(0,
                resubmitBeacon.getHash()), validator.getPubKey()));
    }

}
