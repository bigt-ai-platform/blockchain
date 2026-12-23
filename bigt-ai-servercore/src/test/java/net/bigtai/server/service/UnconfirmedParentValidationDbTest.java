package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * A competing branch after a partition carries several unconfirmed beacons.
 * An honest child beacon of an unconfirmed parent that declared references
 * (the normal case once transactions are confirmed on the branch) must still
 * pass connect validation so fork choice can compare the branch. Confirmation
 * stays strict and re-evaluates once the parent summary is authoritative.
 */
public class UnconfirmedParentValidationDbTest {

    private static final String DB = "bigtangle_unconf_parent_validation";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            maintenance.close();
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void childOfUnconfirmedParentWithDeclaredReferencePassesConnectValidation() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block referenced = referenceBlock(genesis, 1_600_000_101L);
        Block parent = beacon(genesis, genesis.getHash(), 1L, Set.of(referenced.getHash()));
        Block child = beacon(parent, parent.getHash(), 2L, Set.of(referenced.getHash()));

        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.put(referenced);
        store.updateBlockEvaluationChainlength(referenced.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(referenced.getHash(), false);
        store.updateBlockEvaluationSolid(referenced.getHash(), 0L);
        store.put(parent);
        store.updateBlockEvaluationChainlength(parent.getHash(), 1L);
        store.updateBlockEvaluationConfirmed(parent.getHash(), false);
        store.updateBlockEvaluationSolid(parent.getHash(), 0L);
        store.insertReward(parent.getHash(), genesis.getHash(), 1L);
        store.updateRewardConfirmed(parent.getHash(), false);
        store.put(child);
        store.updateBlockEvaluationChainlength(child.getHash(), 2L);
        store.updateBlockEvaluationConfirmed(child.getHash(), false);

        // Strict branch readers still defer: the parent has not materialized
        // its outcomes, so confirmation of this child must wait for it.
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.recordedOnBranch(store, parent.getHash()));
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.evaluate(2L, java.util.List.of(referenced.getHash()),
                        store, null, parent.getHash(), parent.getHash()));

        // Connect validation derives the unconfirmed parent's own declared
        // reference outcome at its chainlength from its confirmed ancestry, so
        // the child sees the same branch position as a node where the parent is
        // already confirmed.
        ReferenceVerdicts.BranchRecorded validationRecorded =
                ReferenceVerdicts.recordedOnBranchForValidation(store, parent.getHash());
        assertEquals(Set.of(referenced.getHash()), validationRecorded.accepted(),
                "the unconfirmed parent's accepted reference must be derived, not skipped");
        assertTrue(validationRecorded.vetoed().isEmpty());
        assertTrue(validationRecorded.deferred().isEmpty());
        ReferenceVerdicts.Result verdict = SettlementReferences.resolveForValidation(
                Set.of(referenced.getHash()), params.orderSettlementChain(), 2L, parent.getHash(),
                store, null, null).verdict();
        assertEquals(Set.of(referenced.getHash()), verdict.accepted(),
                "the validation verdict evaluates the child's own declared reference");

        StoreRegistry check = new StoreRegistry(params);
        SolidityState state = check.service.checkRewardReferencedBlocks(child, store);
        assertEquals(SolidityState.State.Success, state.getState(),
                "a child of an unconfirmed parent with declared references must pass connect validation");
    }

    @Test
    public void fullRewardSolidityAcceptsChildOnUnconfirmedParentWithoutPendingStake() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        net.bigtai.core.PQKey seedKey = net.bigtai.core.PQKey.createNew();
        Block referenced = referenceBlock(genesis, 1_600_000_102L);
        long slotsPerEpoch = params.getSlotsPerEpoch();
        long parentChainlength = 2L * slotsPerEpoch;
        long targetChainlength = parentChainlength + 1L;
        Block parent = beacon(genesis, genesis.getHash(), parentChainlength,
                Set.of(referenced.getHash()));
        parent.setHeight(2L);
        parent.invalidateTransactionHashes();
        Block child = epochStartBeacon(parent, seedKey, parentChainlength + 1L, targetChainlength);

        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.put(referenced);
        store.updateBlockEvaluationChainlength(referenced.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(referenced.getHash(), false);
        store.updateBlockEvaluationSolid(referenced.getHash(), 0L);
        store.put(parent);
        store.updateBlockEvaluationChainlength(parent.getHash(), parentChainlength);
        store.updateBlockEvaluationConfirmed(parent.getHash(), false);
        store.updateBlockEvaluationSolid(parent.getHash(), 0L);
        store.insertReward(parent.getHash(), genesis.getHash(), parentChainlength);
        store.updateRewardConfirmed(parent.getHash(), false);
        store.put(child);
        store.updateBlockEvaluationChainlength(child.getHash(), targetChainlength);
        store.updateBlockEvaluationConfirmed(child.getHash(), false);
        store.updateBlockEvaluationSolid(child.getHash(), 0L);
        net.bigtai.core.StakeRecord seed = new net.bigtai.core.StakeRecord(
                seedKey.getPubKey(), StakeService.MIN_STAKE, seedKey.getPubKeyHash());
        seed.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(seedKey.getPubKey()));
        seed.setActivatedEpoch(0L);
        store.saveStakeDeposit(seed);

        StoreRegistry check = new StoreRegistry(params);
        SolidityState state = check.service.checkFullRewardSolidity(child, null, null,
                child.getHeight(), false, store);
        assertEquals(SolidityState.State.Success, state.getState(),
                "full validation of a child extending an unconfirmed parent must not defer on the "
                        + "parent's pending references, got " + state);
    }

    private Block epochStartBeacon(Block parent, net.bigtai.core.PQKey proposer, long slot,
            long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(parent.getHeight() + 1L);
        block.setTime(System.currentTimeMillis() / 1000L);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        block.addTransaction(rewardTx);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot,
                slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        sd.setAttestations(new java.util.ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(new java.util.ArrayList<>()));
        Transaction slotTx = net.bigtai.core.SlotDataCodec.toTransaction(params, sd);
        slotTx.setData(net.bigtai.core.SlotDataCodec.encodeCompact(sd));
        block.addTransaction(slotTx);
        block.invalidateTransactionHashes();
        sd.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(proposer.getPubKey(), sd.getSlot()));
        sd.setProposerSignature(proposer.sign(
                net.bigtai.core.BeaconCommitment.compute(block, sd)).serialize());
        slotTx.setData(net.bigtai.core.SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }

    private Block referenceBlock(Block genesis, long timeSeconds) throws Exception {
        Block block = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), timeSeconds, 0);
        block.setTime(timeSeconds);
        block.setHeight(1L);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength, Set<Sha256Hash> refs)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(System.currentTimeMillis() / 1000L);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        long slot = Math.max(0L, chainlength - 1L);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot,
                slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        sd.setAttestations(new java.util.ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(new java.util.ArrayList<>()));
        block.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(params, sd));
        block.invalidateTransactionHashes();
        return block;
    }

    private final class StoreRegistry {
        final ServiceBaseCheck service;

        StoreRegistry(NetworkParameters params) throws Exception {
            CacheBlockService cache = new CacheBlockService();
            java.lang.reflect.Field mapperField = CacheBlockService.class.getDeclaredField("jsonmapper");
            mapperField.setAccessible(true);
            mapperField.set(cache, Json.jsonmapper());
            service = new ServiceBaseCheck(mock(ServerConfiguration.class), params, cache,
                    Json.jsonmapper());
        }
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }
}
