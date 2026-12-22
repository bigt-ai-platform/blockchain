package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;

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
        Block exit1 = exitBlock(params, genesis, validator, 1L, 1L);
        Block exit2 = exitBlock(params, genesis, validator, 2L, 2L);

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
        Block exit = exitBlock(params, genesis, validator, 1L, 1L);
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
        Block exitOne = exitBlock(params, genesis, one, 1L, 1L);
        Block exitTwo = exitBlock(params, genesis, two, 2L, 2L);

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

    /**
     * M1 acceptance: run the REAL confirmation path (ReferenceVerdicts ->
     * confirmBlocksSorted -> PosTransitionService.applyConfirmed) over a beacon
     * naming two conflicting lifecycle wrappers for one validator. Only the
     * accepted wrapper may receive an applied transition; the vetoed conflicting
     * wrapper must never be applied.
     */
    @Test
    void confirmationNeverAppliesTheVetoedConflictingLifecycleTransition() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();
        Block parent = rewardBeacon(params, genesis, genesis.getHash(), 4L, Set.of());
        Block exit1 = exitBlock(params, parent, validator, 1L, 4L);
        Block exit2 = exitBlock(params, parent, validator, 2L, 4L);
        Block beacon = rewardBeacon(params, parent, parent.getHash(), 5L,
                Set.of(exit1.getHash(), exit2.getHash()));

        BranchTestStore store = new BranchTestStore(params);
        store.putBlock(genesis, 0L, true);
        store.putBlock(parent, 4L, true);
        store.putBlock(beacon, 5L, false);
        store.putBlock(exit1, 0L, false);
        store.putBlock(exit2, 0L, false);
        store.pos.put(ReferenceVerdicts.OUTCOME_SERVICE + "/sum|"
                        + Utils.HEX.encode(parent.getHash().getBytes()),
                ReferenceVerdicts.frameSummary("B|1\n"));
        StakeRecord deposit = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                validator.getPubKeyHash());
        deposit.setBlockHash(null);
        deposit.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(validator.getPubKey()));
        deposit.setActivatedEpoch(0L);
        store.saveStakeDeposit(deposit);
        store.maxConfirmedReward = new TXReward(genesis.getHash(), true, false,
                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0L);

        StakeService stakeService = new StakeService();
        setField(stakeService, "networkParameters", params);
        setField(stakeService, "serverConfiguration", null);

        net.bigtai.server.service.CacheBlockService cache = mock(
                net.bigtai.server.service.CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(true);
        when(cache.isTxValidated(any(Block.class))).thenReturn(true);
        when(cache.getMaxConfirmedReward(any())).thenReturn(new TXReward(genesis.getHash(),
                true, false, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0L));

        List<Sha256Hash> confirmed = new ArrayList<>();
        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class), params,
                cache, null) {
            @Override
            public long getRewardCutoffHeight(Sha256Hash prevRewardHash, BlockStoreInterface s) {
                return 0L;
            }

            @Override
            protected SolidityState checkBeaconSolidity(Block b, BlockStoreInterface s) {
                return SolidityState.getSuccessState();
            }

            @Override
            public void solidifyBlocks(RewardInfo info, BlockStoreInterface s) {
            }

            @Override
            public void solidifyBlock(Block block, SolidityState state, boolean setChainlengthSuccess,
                    BlockStoreInterface s) {
            }

            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s)
                    throws BlockStoreException {
                Block b = s.get(hash);
                if (b == null) {
                    return null;
                }
                return new BlockWrap(b, s.getBlockEvaluationsByhashs(hash), params);
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b, BlockStoreInterface s,
                    Sha256Hash branchAnchor) {
                return SolidityState.getSuccessState();
            }

            @Override
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    BlockStoreInterface s) {
                return false;
            }

            @Override
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength, boolean checksum,
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed)
                    throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    s.updateBlockEvaluationConfirmed(w.getBlockHash(), true);
                    confirmed.add(w.getBlockHash());
                }
            }
        };
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<StakeService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(stakeService);
        verifier.setStakeServiceProvider(provider);

        verifier.verifyRewardChainConfirmReferenced(beacon, store.proxy());

        String winnerKey = PosTransitionService.key(exit1);
        String loserKey = PosTransitionService.key(exit2);
        assertNotNull(store.pos.get(PosTransitionService.SERVICE + "/" + winnerKey),
                "the accepted lifecycle transition is applied through confirmation");
        assertFalse(store.pos.containsKey(PosTransitionService.SERVICE + "/" + loserKey),
                "the vetoed conflicting lifecycle transition must NEVER be applied");
        assertFalse(store.pos.containsKey(PosTransitionService.SERVICE + "/b_"
                        + Utils.HEX.encode(beacon.getHash().getBytes()) + "_"
                        + Utils.HEX.encode(exit2.getHash().getBytes())),
                "the vetoed transition is not indexed under the confirming beacon either");
        assertTrue(confirmed.contains(exit1.getHash()),
                "precondition: the accepted conflicting wrapper confirmed");
        StakeRecord row = store.getStakeDeposit(validator.getPubKey());
        assertNotNull(row);
        assertTrue(row.isExiting(),
                "the validator's lifecycle reflects the single accepted transition");
        assertEquals(1, store.pos.keySet().stream()
                        .filter(k -> k.startsWith(PosTransitionService.SERVICE + "/"
                                + "x_"))
                        .count(),
                "exactly one lifecycle transition was applied");
    }

    private static Block rewardBeacon(NetworkParameters params, Block parent,
            Sha256Hash prevRewardHash, long chainlength, Set<Sha256Hash> refs) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevRewardHash, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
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
                new ServiceBaseCheck(null, params, null, null),
                genesis.getHash(), genesis.getHash());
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

    private static Block exitBlock(NetworkParameters params, Block parent, PQKey key, long height,
            long nonce) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("pubkey", Utils.HEX.encode(key.getPubKey()));
        Sha256Hash message = Sha256Hash.of(StakeService.buildExitMessage(
                key.getPubKey(), nonce, params));
        data.put("signature", Utils.HEX.encode(key.sign(message).serialize()));
        data.put("nonce", nonce);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
