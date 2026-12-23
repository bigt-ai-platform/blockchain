package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Regression for the review finding that a duplicate/no-op SLASHING container
 * deleted the evidence-keyed refund lock owned by the container that actually
 * applied. Synthetic refund/reporter outputs are scoped by the container block
 * hash, while the lock row is keyed by the shared evidence-derived mint hash;
 * cleanup must therefore only remove the lock when that row belongs to the
 * container being cleared.
 */
public class SlashingRefundLockOwnershipDbTest {

    private static final String DB_A = "bigtangle_slash_lock_owner_a";
    private static final String DB_B = "bigtangle_slash_lock_owner_b";
    private static final String DB_C = "bigtangle_slash_lock_owner_c";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private final List<PostgreSQLFullBlockStore> stores = new ArrayList<>();
    private Block genesis;
    private PQKey offender;
    private PQKey other;

    @BeforeEach
    public void setUp() throws Exception {
        params = new TestParams();
        params.setSlotsPerEpoch(8192L); // 8192-slot epoch: withdrawal delay = 1 epoch
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        genesis = UtilGeneseBlock.createGenesis(params);
        offender = PQKey.createNew();
        other = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
        net.bigtai.core.ValidatorPubkeyIndex.register(other.getPubKey());
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore s : stores) {
            try {
                s.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
    }

    @Test
    public void duplicateInTheSameConfirmingBeaconKeepsTheAppliedContainersLockAndRefund()
            throws Exception {
        PostgreSQLFullBlockStore freshWithBoth = openStore(DB_A);
        PostgreSQLFullBlockStore node = openStore(DB_B);
        PostgreSQLFullBlockStore freshWithWinnerOnly = openStore(DB_C);

        Chain chain = buildLiveChain();
        for (PostgreSQLFullBlockStore store : List.of(freshWithBoth, node, freshWithWinnerOnly)) {
            putChain(store, chain);
            seedLiveStake(store, chain);
        }

        AttestationData a1 = vote(offender, 1, chain.b1.getHash(), genesis.getHash(),
                Sha256Hash.of("lock-head-a".getBytes(StandardCharsets.UTF_8)), 101);
        AttestationData a2 = vote(offender, 1, chain.b1.getHash(), genesis.getHash(),
                Sha256Hash.of("lock-head-b".getBytes(StandardCharsets.UTF_8)), 101);
        Block c1 = slashingBlock(chain.tip, 20, a1, a2, 1_700_100_001L);
        Block c2 = slashingBlock(chain.tip, 21, a1, a2, 1_700_100_002L);
        Block winner = c1.getHash().toString().compareTo(c2.getHash().toString()) < 0 ? c1 : c2;
        Block duplicate = winner == c1 ? c2 : c1;
        assertTrue(!winner.getHash().equals(duplicate.getHash()),
                "precondition: the competing containers have distinct identities");
        for (PostgreSQLFullBlockStore store : List.of(freshWithBoth, node, freshWithWinnerOnly)) {
            putSlashing(store, winner, 5L * spe);
            putSlashing(store, duplicate, 5L * spe);
            // Both containers are in chain.tip's confirmation batch: record the
            // durable confirming-beacon provenance the live confirmation path writes.
            store.updateBlockEvaluationConfirmedBatch(
                    List.of(winner.getHash(), duplicate.getHash()),
                    List.of(5L * spe, 5L * spe),
                    List.of(chain.tip.getHash(), chain.tip.getHash()));
        }

        StakeService service = newStakeService();
        BlockWrap winnerWrap = wrap(winner);
        BlockWrap duplicateWrap = wrap(duplicate);
        // Same confirming beacon, both containers in one confirmation batch.
        PosTransitionService.applyConfirmed(service, List.of(winnerWrap, duplicateWrap),
                4L, spe, 4L, chain.tip, freshWithBoth);
        PosTransitionService.applyConfirmed(service, List.of(duplicateWrap, winnerWrap),
                4L, spe, 4L, chain.tip, node);
        // Fresh replay of the surviving winner branch (A applied, no duplicate).
        PosTransitionService.applyConfirmed(service, List.of(wrap(winner)),
                4L, spe, 4L, chain.tip, freshWithWinnerOnly);

        Sha256Hash mintHash = service.slashingMintTxHash(winner, node);
        assertEquals(mintHash, service.slashingMintTxHash(duplicate, node),
                "precondition: competing containers share the evidence-derived mint key");
        UTXO expectedRefund = freshWithWinnerOnly.getTransactionOutput(winner.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(expectedRefund, "precondition: the applying container minted a refund");
        StakeRecord expectedLock = freshWithWinnerOnly.getStakeDeposit(mintHash.getBytes());
        assertNotNull(expectedLock, "precondition: the applying container created a refund lock");
        assertEquals(winner.getHash(), expectedLock.getBlockHash(),
                "precondition: the lock belongs to the applying container");

        for (PostgreSQLFullBlockStore store : List.of(freshWithBoth, node)) {
            StakeRecord lock = store.getStakeDeposit(mintHash.getBytes());
            assertNotNull(lock,
                    "a same-beacon duplicate no-op must not delete the applying container's lock");
            assertLockMatches(expectedLock, lock,
                    "the surviving lock must match a fresh replay of the winner branch");
            UTXO refund = store.getTransactionOutput(winner.getHash(), mintHash,
                    StakeService.SLASHING_REFUND_OUTPUT_INDEX);
            assertNotNull(refund, "the applying container's refund output must survive the duplicate");
            assertEquals(0, refund.getValue().getValue().compareTo(expectedRefund.getValue().getValue()),
                    "the surviving refund output must match a fresh replay");
            assertNull(store.getTransactionOutput(duplicate.getHash(), mintHash,
                    StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                    "the duplicate container must not own a refund output");
        }
    }

    @Test
    public void reorgAwayFromAnAbandonedDuplicateKeepsTheSurvivingContainersLockAndRefund()
            throws Exception {
        PostgreSQLFullBlockStore node = openStore(DB_A);
        PostgreSQLFullBlockStore fresh = openStore(DB_B);

        Chain chain = buildLiveChain();
        for (PostgreSQLFullBlockStore store : List.of(node, fresh)) {
            putChain(store, chain);
            seedLiveStake(store, chain);
        }

        AttestationData a1 = vote(offender, 1, chain.b1.getHash(), genesis.getHash(),
                Sha256Hash.of("reorg-head-a".getBytes(StandardCharsets.UTF_8)), 111);
        AttestationData a2 = vote(offender, 1, chain.b1.getHash(), genesis.getHash(),
                Sha256Hash.of("reorg-head-b".getBytes(StandardCharsets.UTF_8)), 111);
        Block applied = slashingBlock(chain.tip, 30, a1, a2, 1_700_200_001L);
        Block abandonedDuplicate = slashingBlock(chain.tip, 31, a1, a2, 1_700_200_002L);
        assertTrue(!applied.getHash().equals(abandonedDuplicate.getHash()),
                "precondition: the surviving and abandoned containers are distinct blocks");
        for (PostgreSQLFullBlockStore store : List.of(node, fresh)) {
            putSlashing(store, applied, 5L * spe);
        }
        putSlashing(node, abandonedDuplicate, 5L * spe);

        // Surviving branch: chain.tip confirms the applied container A.
        StakeService service = newStakeService();
        PosTransitionService.applyConfirmed(service, List.of(wrap(applied)),
                4L, spe, 4L, chain.tip, node);
        PosTransitionService.applyConfirmed(service, List.of(wrap(applied)),
                4L, spe, 4L, chain.tip, fresh);

        Sha256Hash mintHash = service.slashingMintTxHash(applied, node);
        assertEquals(mintHash, service.slashingMintTxHash(abandonedDuplicate, node),
                "precondition: both containers share the synthetic mint key");
        StakeRecord survivingLock = node.getStakeDeposit(mintHash.getBytes());
        assertNotNull(survivingLock, "precondition: A created its refund lock");
        assertEquals(applied.getHash(), survivingLock.getBlockHash(),
                "precondition: the lock is owned by A");
        UTXO survivingRefund = node.getTransactionOutput(applied.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(survivingRefund, "precondition: A minted its refund");

        // Abandoned branch extends the tip and confirms duplicate B, which
        // shares the evidence key but not A's lock ownership. Confirming B and
        // then unwinding it must both preserve/restore A's lock and refund.
        Block abandonedBeacon = beacon(chain.tip, 6, 6L * spe,
                Set.of(abandonedDuplicate.getHash()), Collections.emptyList(), 31);
        putBeacon(node, abandonedBeacon, 6L * spe, chain.tip.getHash());
        PosTransitionService.applyConfirmed(service, List.of(wrap(abandonedDuplicate)),
                5L, spe, 4L, abandonedBeacon, node);
        assertNotNull(node.getStakeDeposit(mintHash.getBytes()),
                "confirming abandoned duplicate B must not delete the refund lock");
        assertNotNull(node.getTransactionOutput(applied.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "confirming abandoned duplicate B must not delete surviving A's refund");

        // Reorg back to the branch containing only A.
        PosTransitionService.applyUnconfirmed(service, null,
                List.of(wrap(abandonedBeacon)), spe, node);

        StakeRecord freshLock = fresh.getStakeDeposit(mintHash.getBytes());
        UTXO freshRefund = fresh.getTransactionOutput(applied.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(freshLock, "precondition: fresh replay holds A's lock");
        assertNotNull(freshRefund, "precondition: fresh replay holds A's refund");
        StakeRecord reorgedLock = node.getStakeDeposit(mintHash.getBytes());
        assertNotNull(reorgedLock,
                "unwinding abandoned duplicate B must not delete surviving A's lock");
        assertLockMatches(freshLock, reorgedLock,
                "the reorged lock row must match a fresh replay of the surviving branch");
        UTXO reorgedRefund = node.getTransactionOutput(applied.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(reorgedRefund,
                "unwinding abandoned duplicate B must not delete surviving A's refund");
        assertEquals(0, freshRefund.getValue().getValue().compareTo(reorgedRefund.getValue().getValue()),
                "the surviving refund output must match a fresh replay");
        assertNull(node.getTransactionOutput(abandonedDuplicate.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "the abandoned duplicate must leave no refund output");
    }

    private static void assertLockMatches(StakeRecord expected, StakeRecord actual, String message) {
        assertEquals(expected.getBlockHash(), actual.getBlockHash(), message + " (owner block)");
        assertEquals(expected.getTxHash(), actual.getTxHash(), message + " (mint tx hash)");
        assertEquals(0, expected.getAmount().compareTo(actual.getAmount()), message + " (amount)");
        assertEquals(expected.getActivatedEpoch(), actual.getActivatedEpoch(), message + " (activation)");
        assertEquals(expected.getWithdrawableEpoch(), actual.getWithdrawableEpoch(),
                message + " (withdrawable epoch)");
        assertEquals(expected.isSlashed(), actual.isSlashed(), message + " (slashed)");
        assertEquals(expected.isRefundLock(), actual.isRefundLock(), message + " (refund lock)");
    }

    // ---- fixture ---------------------------------------------------------

    private static final class Chain {
        final List<Block> blocks = new ArrayList<>();
        Block stake;
        Block b1;
        Block tip;
    }

    private Chain buildLiveChain() throws Exception {
        Chain chain = new Chain();
        chain.blocks.add(genesis);
        chain.stake = stakeBlock(genesis, offender);
        chain.blocks.add(chain.stake);
        chain.b1 = beacon(genesis, 1, spe, Set.of(chain.stake.getHash()),
                Collections.emptyList(), 11);
        chain.blocks.add(chain.b1);
        Sha256Hash boundary1 = chain.b1.getHash();
        Block b2 = beacon(chain.b1, 2, 2L * spe, Set.of(),
                votesForEpoch(1, genesis.getHash(), boundary1, 21), 12);
        chain.blocks.add(b2);
        Sha256Hash boundary2 = b2.getHash();
        Block b3 = beacon(b2, 3, 3L * spe, Set.of(),
                votesForEpoch(2, boundary1, boundary2, 22), 13);
        chain.blocks.add(b3);
        Sha256Hash boundary3 = b3.getHash();
        Block b4 = beacon(b3, 4, 4L * spe, Set.of(),
                votesForEpoch(3, boundary2, boundary3, 23), 14);
        chain.blocks.add(b4);
        Block b5 = beacon(b4, 5, 5L * spe, Set.of(), Collections.emptyList(), 15);
        chain.blocks.add(b5);
        chain.tip = b5;
        return chain;
    }

    private void putChain(PostgreSQLFullBlockStore store, Chain chain) throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 0);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        for (Block block : chain.blocks) {
            if (block == genesis) {
                continue;
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
                putBeacon(store, block, ri.getChainlength(), ri.getPrevRewardHash());
            } else {
                store.put(block);
                store.updateBlockEvaluationChainlength(block.getHash(), block.getHeight());
                store.updateBlockEvaluationConfirmed(block.getHash(), true);
                store.updateBlockEvaluationSolid(block.getHash(), 0);
            }
        }
    }

    private void putBeacon(PostgreSQLFullBlockStore store, Block block, long chainlength,
            Sha256Hash prevReward) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        store.insertReward(block.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(block.getHash(), true);
        List<Block> accepted = new ArrayList<>();
        RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
        if (ri != null && ri.getBlocks() != null) {
            for (Sha256Hash hash : ri.getBlocks()) {
                Block ref = store.get(hash);
                if (ref != null) {
                    accepted.add(ref);
                }
            }
        }
        BranchFactTestSupport.recordConfirmed(block, accepted, store);
    }

    private void putSlashing(PostgreSQLFullBlockStore store, Block block, long chainlength)
            throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
    }

    private void seedLiveStake(PostgreSQLFullBlockStore store, Chain chain) throws Exception {
        Block stake = chain.stake;
        Transaction stakeTx = stake.getTransactions().get(0);
        StakeRecord live = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                offender.getPubKeyHash());
        live.setBlockHash(stake.getHash());
        live.setTxHash(stakeTx.getHash());
        live.setActivatedEpoch(0L);
        store.saveStakeDeposit(live);
        store.saveStakeBond(new StakeBond(stake.getHash(), stakeTx.getHash(), 0,
                offender.getPubKey(), StakeService.MIN_STAKE, 0L));
        saveBondedOutput(store, stake, stakeTx, offender);
        // Keep the correlation penalty at its 1/16 floor (a lone offender among
        // enough active stake), leaving a positive refund to lock.
        for (int i = 0; i < 48; i++) {
            StakeRecord honest = new StakeRecord(
                    Sha256Hash.of(("lock-owner-honest-" + i).getBytes(StandardCharsets.UTF_8)).getBytes(),
                    StakeService.MIN_STAKE,
                    Sha256Hash.of(("lock-owner-creds-" + i).getBytes(StandardCharsets.UTF_8)).getBytes());
            honest.setActivatedEpoch(0L);
            store.saveStakeDeposit(honest);
        }
        // Legacy fixture facts: active from epoch 0 and confirmed at the first
        // beacon, so the offence in epoch 1 has a live generation on the branch.
        store.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));
        store.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, stake.getHash().toString(),
                "1".getBytes(StandardCharsets.UTF_8));
    }

    private void saveBondedOutput(PostgreSQLFullBlockStore store, Block stakeBlock,
            Transaction stakeTx, PQKey owner) throws Exception {
        Script script = ScriptBuilder.createOutputScript(
                Address.fromHash160(params, owner.getPubKeyHash()));
        UTXO utxo = new UTXO();
        utxo.setHash(stakeTx.getHash());
        utxo.setIndex(0);
        utxo.setBlockHash(stakeBlock.getHash());
        utxo.setValue(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setScript(script);
        utxo.setAddress(Address.fromHash160(params, owner.getPubKeyHash()).toBase58());
        utxo.setCoinbase(false);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        store.addUnspentTransactionOutput(List.of(utxo));
    }

    private List<AttestationData> votesForEpoch(long targetEpoch, Sha256Hash source, Sha256Hash target,
            int salt) {
        List<AttestationData> out = new ArrayList<>();
        for (PQKey key : List.of(offender, other)) {
            out.add(vote(key, targetEpoch, target, source,
                    Sha256Hash.of(("vote-" + targetEpoch + "-" + salt).getBytes(StandardCharsets.UTF_8)),
                    salt));
        }
        return out;
    }

    private AttestationData vote(PQKey key, long targetEpoch, Sha256Hash target, Sha256Hash source,
            Sha256Hash head, int salt) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1));
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setBeaconBlockHash(head);
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(Block prev, long epochIndex, long chainlength, Set<Sha256Hash> refs,
            List<AttestationData> votes, int salt) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 100_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(refs), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, epochIndex, salt, prev.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private Block stakeBlock(Block parent, PQKey key) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(1);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = key.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = key.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(key);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), key);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block slashingBlock(Block parent, long height, AttestationData a1,
            AttestationData a2, long time) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
        block.setTime(time);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private BlockWrap wrap(Block block) {
        return new BlockWrap(block, BlockEvaluation.buildInitial(block), params);
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private PostgreSQLFullBlockStore openStore(String database) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                maintenance = DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + database);
            s.execute("CREATE DATABASE " + database);
        } finally {
            maintenance.close();
        }
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + database, USER, PASSWORD));
        store.create();
        stores.add(store);
        return store;
    }
}
