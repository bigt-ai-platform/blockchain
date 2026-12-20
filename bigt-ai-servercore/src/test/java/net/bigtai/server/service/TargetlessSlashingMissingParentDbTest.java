package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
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

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Targetless SLASHING evidence takes its offence epoch from the container's
 * parent beacon. When that parent body is absent/pruned, the position is
 * missing chain state: reference confirmation and direct apply must defer
 * rather than veto the reference or record a terminal no-op.
 */
public class TargetlessSlashingMissingParentDbTest {

    private static final String DB_X = "bigtangle_targetless_slash_parent_x";
    private static final String DB_Y = "bigtangle_targetless_slash_parent_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final long WALL_CLOCK_EPOCH = 2_000_000L;

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private PQKey offender;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = new TestParams();
        params.setSlotsPerEpoch(32L);
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        genesis = UtilGeneseBlock.createGenesis(params);
        offender = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void missingParentDefersReferenceConfirmationInsteadOfVetoing() throws Exception {
        Chain chain = buildChainOnBothStores();
        blankBlockBody(storeX, chain.parent);
        assertNull(storeX.get(chain.parent.getHash()),
                "precondition: node X has no SLASHING parent body");

        // Node Y (full parent body) accepts the targetless reference.
        confirmOn(storeY, chain.confirming);
        byte[] summaryY = storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + hex(chain.confirming.getHash()));
        assertNotNull(summaryY, "precondition: Y recorded the confirming beacon summary");
        String summaryYText = new String(summaryY, StandardCharsets.UTF_8);
        assertTrue(summaryYText.contains("A|" + chain.slashing.getHash() + "\n"),
                "precondition: Y accepted the targetless SLASHING reference");
        assertFalse(summaryYText.contains("L|" + chain.slashing.getHash() + "\n"));

        // Node X must DEFER instead of permanently vetoing the reference.
        assertThrows(TransientCheckException.class, () -> confirmOn(storeX, chain.confirming),
                "missing SLASHING container parent must defer reference confirmation");
        assertFalse(storeX.getBlockEvaluationsByhashs(chain.confirming.getHash()).isConfirmed());
        assertFalse(storeX.getBlockEvaluationsByhashs(chain.slashing.getHash()).isConfirmed());
        assertNull(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                        "sum|" + hex(chain.confirming.getHash())),
                "a deferred confirmation must not leave a vetoed/partial summary");

        // Validation-mode fold must also defer, not treat the slash as a no-op.
        net.bigtai.server.service.base.ServiceBaseCheck checkX =
                new net.bigtai.server.service.base.ServiceBaseCheck(
                        mock(ServerConfiguration.class), params, null,
                        net.bigtai.utils.Json.jsonmapper());
        assertThrows(TransientCheckException.class,
                () -> ReferenceVerdicts.validationView(storeX, checkX)
                        .getActiveStakeDepositsOnAncestry(2L, chain.confirming.getHash()),
                "validation fold must defer on the missing SLASHING parent");

        // Once the parent body is available again, retrying converges with Y.
        restoreBlockBody(storeX, storeY, chain.parent);
        confirmOn(storeX, chain.confirming);
        assertTrue(storeX.getBlockEvaluationsByhashs(chain.confirming.getHash()).isConfirmed());
        assertEquals(summaryYText,
                new String(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                        "sum|" + hex(chain.confirming.getHash())), StandardCharsets.UTF_8),
                "restored node must record the same accepted reference summary as Y");
    }

    @Test
    public void validationFoldReachesSlashEventAppliedAndDefersOnMissingParent() throws Exception {
        Chain chain = buildChainOnBothStores();
        blankBlockBody(storeX, chain.parent);
        BranchFactTestSupport.materializeSummary(chain.confirming, storeX);

        net.bigtai.server.service.base.ServiceBaseCheck checkX =
                new net.bigtai.server.service.base.ServiceBaseCheck(
                        mock(ServerConfiguration.class), params, null,
                        net.bigtai.utils.Json.jsonmapper());
        BlockStoreInterface view = ReferenceVerdicts.validationView(storeX, checkX);
        Set<Sha256Hash> accepted = ReferenceVerdicts.acceptedReferencesOnBranchForValidation(
                view, chain.confirming.getHash(), Set.of(chain.slashing.getHash()));
        assertTrue(accepted.contains(chain.slashing.getHash()),
                "precondition: the unconfirmed beacon has an accepted branch summary");
        assertNull(StakeService.slashAppliedOnBranch(chain.confirming.getHash(),
                        chain.slashing.getHash(), storeX),
                "precondition: no authoritative slash outcome is recorded yet");

        TransientCheckException deferred = assertThrows(TransientCheckException.class,
                () -> view.getActiveStakeDepositsOnAncestry(2L, chain.confirming.getHash()),
                "the validation fold must reach slashEventApplied and defer on the missing parent");
        assertTrue(String.valueOf(deferred.getMessage()).contains("parent is missing or pruned"),
                "deferral must come from the missing SLASHING container parent: "
                        + deferred.getMessage());
    }

    @Test
    public void missingParentDefersApplyInsteadOfRecordingANoOp() throws Exception {
        Chain chain = buildChainOnBothStores();
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            BranchFactTestSupport.materializeSummary(chain.confirming, store);
        }
        blankBlockBody(storeX, chain.parent);
        assertNull(storeX.get(chain.parent.getHash()),
                "precondition: node X has no SLASHING parent body");

        BlockWrap wrap = new BlockWrap(chain.slashing,
                BlockEvaluation.buildInitial(chain.slashing), params);

        // Node Y applies and slashes the live generation.
        PosTransitionService.applyConfirmed(newStakeService(), List.of(wrap),
                chain.confirmingChainlength / spe, spe, -1L, chain.confirming, storeY);
        assertTrue(storeY.getStakeDeposit(offender.getPubKey()).isSlashed(),
                "precondition: Y slashed the validator");
        assertEquals(Boolean.TRUE,
                StakeService.slashAppliedOnBranch(chain.confirming.getHash(),
                        chain.slashing.getHash(), storeY),
                "precondition: Y recorded an applied outcome");

        // Node X must DEFER and leave no terminal no-op outcome or slash row.
        storeX.beginDatabaseBatchWrite();
        try {
            assertThrows(TransientCheckException.class,
                    () -> PosTransitionService.applyConfirmed(newStakeService(), List.of(wrap),
                            chain.confirmingChainlength / spe, spe, -1L, chain.confirming, storeX),
                    "missing SLASHING container parent must defer apply");
        } finally {
            try {
                storeX.abortDatabaseBatchWrite();
            } finally {
                storeX.defaultDatabaseBatchWrite();
            }
        }
        assertNull(StakeService.slashAppliedOnBranch(chain.confirming.getHash(),
                        chain.slashing.getHash(), storeX),
                "a missing parent must not record a terminal no-op outcome");
        assertFalse(storeX.getStakeDeposit(offender.getPubKey()).isSlashed(),
                "a missing parent must not slash or consume the bond");
        assertFalse(storeX.getPosStateByService("posslash").containsKey(
                        net.bigtai.core.Utils.HEX.encode(offender.getPubKey())),
                "a missing parent must not write a slash ledger row");

        // Restoring the parent and retrying applies the same slash as Y.
        restoreBlockBody(storeX, storeY, chain.parent);
        PosTransitionService.applyConfirmed(newStakeService(), List.of(wrap),
                chain.confirmingChainlength / spe, spe, -1L, chain.confirming, storeX);
        assertTrue(storeX.getStakeDeposit(offender.getPubKey()).isSlashed(),
                "retry after restoring the parent must slash the validator");
        assertEquals(Boolean.TRUE,
                StakeService.slashAppliedOnBranch(chain.confirming.getHash(),
                        chain.slashing.getHash(), storeX));
    }

    private static final class Chain {
        Block parent;
        Block slashing;
        Block confirming;
        long confirmingChainlength;
    }

    private Chain buildChainOnBothStores() throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            bootstrapStore(store);
        }

        Block stake = stakeBlock(genesis, offender);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            putPlainBlock(store, stake, 1L, false, 0L);
        }

        Block b1 = beacon(genesis, 1L, spe, Set.of(stake.getHash()), Collections.emptyList(), 11);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            putBeacon(store, b1, spe, true);
            BranchFactTestSupport.recordConfirmed(b1, List.of(stake), store);
            StakeRecord live = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                    offender.getPubKeyHash());
            live.setBlockHash(stake.getHash());
            live.setActivatedEpoch(0L);
            store.saveStakeDeposit(live);
            store.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString(),
                    "0".getBytes(StandardCharsets.UTF_8));
        }

        long parentChainlength = 2L * spe;
        Block parent = beacon(b1, 2L, parentChainlength, Set.of(), Collections.emptyList(), 12);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            putBeacon(store, parent, parentChainlength, true);
            BranchFactTestSupport.recordConfirmed(parent, List.of(), store);
        }

        AttestationData a1 = targetlessVote(offender, WALL_CLOCK_EPOCH, genesis.getHash(),
                b1.getHash(), "head-a", 101);
        AttestationData a2 = targetlessVote(offender, WALL_CLOCK_EPOCH, genesis.getHash(),
                b1.getHash(), "head-b", 101);
        Block slashing = slashingBlock(parent, 20L, a1, a2);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            putPlainBlock(store, slashing, 20L, false, 0L);
        }

        long confirmingChainlength = parentChainlength + 1L;
        Block confirming = beacon(parent, 2L, confirmingChainlength,
                Set.of(slashing.getHash()), Collections.emptyList(), 13);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            putBeacon(store, confirming, confirmingChainlength, false);
        }

        assertTrue(StakeService.slashingAppliesOnBranch(slashing, parent.getHash(), storeY),
                "precondition: targetless evidence applies on the full parent store");
        assertTrue(StakeService.slashingWouldApplyOnBranch(slashing, confirming.getHash(), storeY),
                "precondition: targetless evidence is not a deterministic no-op");

        Chain chain = new Chain();
        chain.parent = parent;
        chain.slashing = slashing;
        chain.confirming = confirming;
        chain.confirmingChainlength = confirmingChainlength;
        return chain;
    }

    private void bootstrapStore(PostgreSQLFullBlockStore store) throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
    }

    private void putPlainBlock(PostgreSQLFullBlockStore store, Block block, long chainlength,
            boolean confirmed, long solid) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        store.updateBlockEvaluationSolid(block.getHash(), solid);
    }

    private void putBeacon(PostgreSQLFullBlockStore store, Block block, long chainlength,
            boolean confirmed) throws Exception {
        putPlainBlock(store, block, chainlength, confirmed, confirmed ? 2L : 0L);
        RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
        store.insertReward(block.getHash(), ri.getPrevRewardHash(), chainlength);
        store.updateRewardConfirmed(block.getHash(), confirmed);
    }

    private void blankBlockBody(PostgreSQLFullBlockStore store, Block block) throws Exception {
        try (PreparedStatement blank = store.getConnection().prepareStatement(
                "UPDATE blocks SET block = '' WHERE hash = ?")) {
            blank.setBytes(1, block.getHash().getBytes());
            assertEquals(1, blank.executeUpdate(), "precondition: parent row updated");
        }
    }

    private void restoreBlockBody(PostgreSQLFullBlockStore target, PostgreSQLFullBlockStore source,
            Block block) throws Exception {
        byte[] raw;
        try (PreparedStatement select = source.getConnection().prepareStatement(
                "SELECT block FROM blocks WHERE hash = ?")) {
            select.setBytes(1, block.getHash().getBytes());
            try (ResultSet rs = select.executeQuery()) {
                assertTrue(rs.next(), "precondition: source parent row exists");
                raw = rs.getBytes(1);
            }
        }
        try (PreparedStatement update = target.getConnection().prepareStatement(
                "UPDATE blocks SET block = ? WHERE hash = ?")) {
            update.setBytes(1, raw);
            update.setBytes(2, block.getHash().getBytes());
            assertEquals(1, update.executeUpdate(), "parent body restored");
        }
        assertNotNull(target.get(block.getHash()), "restored parent must be readable");
    }

    private void confirmOn(BlockStoreInterface store, Block beacon) throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(false);
        when(cache.isTxValidated(any(Block.class))).thenReturn(false);
        PostgreSQLFullBlockStore backing = (PostgreSQLFullBlockStore) store;
        when(cache.getMaxConfirmedReward(any())).thenReturn(backing.getMaxConfirmedReward());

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
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s) throws BlockStoreException {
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
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    s.updateBlockEvaluationConfirmed(w.getBlockHash(), true);
                }
            }
        };
        verifier.verifyRewardChainConfirmReferenced(beacon, store);
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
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

    private Block slashingBlock(Block parent, long height, AttestationData a1, AttestationData a2)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(height);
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

    private Block beacon(Block prev, long epochIndex, long chainlength, Set<Sha256Hash> refs,
            List<AttestationData> votes, int salt) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(refs), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        b.invalidateTransactionHashes();
        return b;
    }

    private AttestationData targetlessVote(PQKey key, long slotEpoch, Sha256Hash source,
            Sha256Hash target, String head, int salt) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), slotEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(1L);
        // targetEpoch intentionally stays -1 (targetless evidence fallback).
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private PostgreSQLFullBlockStore newStore(String url) throws Exception {
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(url, USER, PASSWORD));
        store.create();
        return store;
    }

    private Connection openOrSkip(String base) {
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

    private static String hex(Sha256Hash hash) {
        return net.bigtai.core.Utils.HEX.encode(hash.getBytes());
    }
}
