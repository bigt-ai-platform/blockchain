package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * M1 regression: two different lifecycle wrappers for the same validator in
 * ONE beacon (EXIT+STAKE, or two EXIT wrappers) must not both be accepted.
 * The old per-type reference conflict key let both apply in sequence, so the
 * per-validator generation/ledger outcome depended on in-beacon ordering.
 */
class IntraBeaconLifecycleConflictTest {

    @Test
    void twoExitWrappersForTheSameValidatorCannotBothBeAccepted() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();
        Block exit1 = exitBlock(params, genesis, validator.getPubKey(), 1L, 1L);
        Block exit2 = exitBlock(params, genesis, validator.getPubKey(), 2L, 2L);

        ReferenceVerdicts.Result first = evaluate(params, genesis, List.of(exit1, exit2));
        ReferenceVerdicts.Result otherStore = evaluate(params, genesis, List.of(exit1, exit2));

        assertEquals(1, first.accepted().size(), "exactly one lifecycle transition may be accepted");
        assertEquals(1, first.vetoed().size(), "the conflicting duplicate must be vetoed");
        assertEquals(first.accepted(), otherStore.accepted(),
                "both stores must choose the same winner");
        assertEquals(first.vetoed(), otherStore.vetoed(),
                "both stores must veto the same loser");
        assertTrue(first.accepted().contains(exit1.getHash()),
                "the deterministic lower-height wrapper wins");
        assertTrue(first.vetoed().contains(exit2.getHash()));
    }

    @Test
    void exitAndStakeForTheSameValidatorInOneBeaconConflict() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();
        Block exit = exitBlock(params, genesis, validator.getPubKey(), 1L, 1L);
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, validator,
                StakeService.MIN_STAKE, 2L);

        ReferenceVerdicts.Result first = evaluate(params, genesis, List.of(exit, stake));
        ReferenceVerdicts.Result otherStore = evaluate(params, genesis, List.of(exit, stake));

        assertEquals(1, first.accepted().size(),
                "EXIT and STAKE for the same validator in one beacon must conflict");
        assertEquals(1, first.vetoed().size());
        assertEquals(first.accepted(), otherStore.accepted());
        assertEquals(first.vetoed(), otherStore.vetoed());
    }

    @Test
    void lifecycleBlocksForDifferentValidatorsDoNotConflict() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey one = PQKey.createNew();
        PQKey two = PQKey.createNew();
        Block exitOne = exitBlock(params, genesis, one.getPubKey(), 1L, 1L);
        Block exitTwo = exitBlock(params, genesis, two.getPubKey(), 2L, 2L);

        ReferenceVerdicts.Result result = evaluate(params, genesis, List.of(exitOne, exitTwo));

        assertEquals(2, result.accepted().size(),
                "the lifecycle conflict key must be per validator");
        assertTrue(result.vetoed().isEmpty());
    }

    @Test
    void slashingWrappersShareThePerValidatorLifecycleKey() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();
        Block one = slashingBlock(params, genesis, validator, 1L);
        Block two = slashingBlock(params, genesis, validator, 2L);

        java.lang.reflect.Method keyMethod = StakeService.class.getMethod(
                "lifecycleConflictKey", Block.class, net.bigtai.store.BlockStoreInterface.class);
        String firstKey = (String) keyMethod.invoke(null, one, null);
        String secondKey = (String) keyMethod.invoke(null, two, null);

        assertTrue(firstKey != null && !firstKey.isEmpty(),
                "an attestation slashing wrapper yields a lifecycle key");
        assertEquals(firstKey, secondKey,
                "the key is the validator, not the container or its position");
        assertEquals("lifecycle:" + Utils.HEX.encode(validator.getPubKey()), firstKey);
    }

    private static ReferenceVerdicts.Result evaluate(NetworkParameters params, Block genesis,
            List<Block> blocks) throws Exception {
        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0L, true);
        for (Block block : blocks) {
            store.putBlock(block, block.getHeight(), true);
        }
        List<net.bigtai.core.Sha256Hash> refs = new ArrayList<>();
        for (Block block : blocks) {
            refs.add(block.getHash());
        }
        return ReferenceVerdicts.evaluate(4L, refs, store.proxy(),
                new ServiceBaseCheck(null, params, null, null));
    }

    private static Block slashingBlock(NetworkParameters params, Block parent, PQKey offender,
            long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        net.bigtai.core.AttestationData att = new net.bigtai.core.AttestationData();
        att.setEpoch(1L);
        att.setSlot(1L);
        att.setSourceEpoch(0L);
        att.setTargetEpoch(1L);
        att.setValidatorPubkey(offender.getPubKey());
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("attestation1", att);
        data.put("attestation2", att);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static Block exitBlock(NetworkParameters params, Block parent, byte[] pubkey, long height,
            long nonce) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(pubkey) + "\",\"nonce\":" + nonce + "}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
