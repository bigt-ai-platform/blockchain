package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Confirming old slashing evidence after the validator is live again is a
 * deterministic no-op. Its branch lifecycle fact must not end or slash the
 * later generation in the fold.
 */
class NoopSlashLifecycleFactTest {

    @Test
    void aNoopSlashOutcomeIsRecordedInTheBranchFactAndDoesNotSlashTheGeneration() throws Exception {
        NetworkParameters params = new TestParams();
        long spe = params.getSlotsPerEpoch();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        PQKey key = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                StakeService.MIN_STAKE, 1);
        store.putBlock(stake, 1L, true);
        long firstChainlength = 4L * spe;
        Block firstBeacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                firstChainlength, List.of(stake.getHash()));
        store.putBlock(firstBeacon, firstChainlength, true);
        BranchFactTestSupport.recordConfirmed(firstBeacon, List.of(stake), store.proxy());

        StakeRecord live = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        live.setBlockHash(stake.getHash());
        live.setActivatedEpoch(0);
        store.saveStakeDeposit(live);

        AttestationData a1 = vote(params, key, 1L,
                Sha256Hash.of("head-a".getBytes(StandardCharsets.UTF_8)));
        AttestationData a2 = vote(params, key, 1L,
                Sha256Hash.of("head-b".getBytes(StandardCharsets.UTF_8)));
        Block slashing = Block.createBlock(params, firstBeacon, firstBeacon);
        slashing.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        slashing.setHeight(2);
        Transaction stx = new Transaction(params);
        stx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        stx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                Map.of("attestation1", a1, "attestation2", a2)));
        slashing.addTransaction(stx);
        slashing.invalidateTransactionHashes();
        store.putBlock(slashing, firstChainlength, true);

        long laterChainlength = 5L * spe;
        Block laterBeacon = BranchFactTestSupport.beacon(params, firstBeacon, firstBeacon.getHash(),
                laterChainlength, List.of(slashing.getHash()));
        store.putBlock(laterBeacon, laterChainlength, true);
        BranchFactTestSupport.recordConfirmed(laterBeacon, List.of(slashing), store.proxy());

        // Before the branch outcome exists the fact's L event is provisionally
        // applied; recording the deterministic no-op must clear it.
        AncestryFold before = AncestryFold.walk(laterBeacon.getHash(), laterChainlength,
                store.proxy(), params);
        assertTrue(before.slashedPositions(store.proxy()).containsKey(BranchTestStore.hex(key.getPubKey())),
                "precondition: the L fact event is present before its outcome is decided");

        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        long burnPosition = laterChainlength - 1;
        service.applySlashingBlockDeferred(slashing, store.proxy(), burnPosition,
                laterBeacon.getHash());

        assertEquals(Boolean.FALSE,
                StakeService.slashAppliedOnBranch(laterBeacon.getHash(), slashing.getHash(),
                        store.proxy()),
                "the branch outcome must be a recorded no-op");
        service.applySlashingConfirmed(slashing, burnPosition / spe, store.proxy(),
                laterBeacon.getHash(), burnPosition);
        StakeRecord afterLocal = store.getStakeDeposit(key.getPubKey());
        assertFalse(afterLocal.isSlashed(), "a no-op confirmation leaves the live row unslashed");

        AncestryFold after = AncestryFold.walk(laterBeacon.getHash(), laterChainlength,
                store.proxy(), params);
        assertFalse(after.slashedPositions(store.proxy()).containsKey(BranchTestStore.hex(key.getPubKey())),
                "the branch fold must not mark the live generation slashed");
        for (AncestryFold.BranchGeneration g : after.generations(store.proxy())) {
            if (BranchTestStore.hex(key.getPubKey()).equals(g.pubkeyHex())) {
                assertEquals(-1L, g.slashPosition(), "the generation must not be ended by a no-op slash");
            }
        }
    }

    private static AttestationData vote(NetworkParameters params, PQKey key, long epoch,
            Sha256Hash head) {
        long spe = params.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), epoch, spe);
        a.setSlot(slot);
        a.setEpoch(epoch);
        a.setSourceEpoch(Math.max(0L, epoch - 1));
        a.setTargetEpoch(epoch);
        a.setBeaconBlockHash(head);
        a.setValidatorPubkey(key.getPubKey());
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }
}
