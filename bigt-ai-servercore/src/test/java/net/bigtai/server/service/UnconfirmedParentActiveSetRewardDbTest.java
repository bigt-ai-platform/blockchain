package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * 2026-12-23 latest review item 1: validation-time active-set/ancestry readers
 * must derive an unconfirmed parent's declared reference outcomes from its
 * confirmed ancestry instead of deferring until the parent is locally
 * confirmed. A node where parent P is unconfirmed and a node where P is
 * confirmed (with the matching authoritative summary) must produce the same
 * child active set and accept the child through the production connect
 * validation path. Confirmation-mode readers remain strict and defer.
 *
 * <p>Runs against scratch PostgreSQL databases; skipped when none is reachable.</p>
 */
public class UnconfirmedParentActiveSetRewardDbTest {

    private static final String DB_X = "bigtangle_unconf_active_x";
    private static final String DB_Y = "bigtangle_unconf_active_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;

    @BeforeEach
    public void setUp() throws Exception {
        resetDatabases();
        params = TestParams.get();
        openStores();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void vetoedStakeOnUnconfirmedParentCannotEnterChildActiveSetOrRewardValidation() throws Exception {
        assertParentOutcomeDoesNotLeak("L");
    }

    @Test
    public void deferredStakeOnUnconfirmedParentCannotEnterChildActiveSetOrRewardValidation() throws Exception {
        // An ORDER chain defers a STAKE whose funding source is not confirmed
        // before the parent beacon. Use the same selection rule as production
        // for this node.
        closeStores();
        params = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        };
        openStores();
        assertParentOutcomeDoesNotLeak("D");
    }

    private void assertParentOutcomeDoesNotLeak(String outcome) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey seedKey = PQKey.createNew();
        PQKey proposedKey = PQKey.createNew();
        long slotsPerEpoch = params.getSlotsPerEpoch();
        long parentChainlength = 2 * slotsPerEpoch;
        long targetChainlength = parentChainlength + 1;
        long targetSlot = parentChainlength; // epoch start: % slotsPerEpoch == 0

        Block stake = stakeBlock(genesis, proposedKey, StakeService.MIN_STAKE, 1L,
                "D".equals(outcome));
        Block ancestor = null;
        Sha256Hash parentPrevReward = genesis.getHash();
        if ("L".equals(outcome)) {
            // A confirmed ancestor already vetoed this STAKE. When P is still
            // unconfirmed, validation derives P's own declared outcome against
            // that authoritative ancestry summary and vetoes it again.
            ancestor = beacon(genesis, genesis.getHash(), parentChainlength - 1, Set.of());
            parentPrevReward = ancestor.getHash();
        }
        Block parent = beacon(ancestor != null ? ancestor : genesis, parentPrevReward,
                parentChainlength, Set.of(stake.getHash()));
        Block child = epochStartBeacon(parent, seedKey, targetSlot, targetChainlength);
        String outcomeLine = outcome + "|" + stake.getHash() + "\n";

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            store.put(stake);
            if (ancestor != null) {
                store.put(ancestor);
                store.updateBlockEvaluationChainlength(ancestor.getHash(), parentChainlength - 1);
                store.updateBlockEvaluationConfirmed(ancestor.getHash(), true);
                store.updateBlockEvaluationSolid(ancestor.getHash(), 2L);
                store.insertReward(ancestor.getHash(), genesis.getHash(), parentChainlength - 1);
                store.updateRewardConfirmed(ancestor.getHash(), true);
                store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                        "sum|" + Utils.HEX.encode(ancestor.getHash().getBytes()),
                        ReferenceVerdicts.frameSummary("B|1\n" + outcomeLine));
            }
            store.put(parent);
            store.updateBlockEvaluationChainlength(parent.getHash(), parentChainlength);
            store.updateBlockEvaluationConfirmed(parent.getHash(), false);
            store.updateBlockEvaluationSolid(parent.getHash(), 0L);
            store.insertReward(parent.getHash(), parentPrevReward, parentChainlength);
            store.updateRewardConfirmed(parent.getHash(), false);
            store.put(child);
            store.updateBlockEvaluationChainlength(child.getHash(), targetChainlength);
            store.updateBlockEvaluationConfirmed(child.getHash(), false);

            // V is the genesis seed validator. N is a proposed STAKE deposit on
            // the branch; it is only active if the parent's declared stake hash
            // is treated as confirmed.
            saveSeedDeposit(store, seedKey);
            saveDeposit(store, stake, proposedKey);
        }

        // Y has the parent CONFIRMED with its authoritative summary: the STAKE
        // outcome is vetoed/deferred, so only the genesis seed is active.
        storeY.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(parent.getHash().getBytes()),
                ReferenceVerdicts.frameSummary("B|1\n" + outcomeLine));
        storeY.updateBlockEvaluationConfirmed(parent.getHash(), true);
        storeY.updateRewardConfirmed(parent.getHash(), true);

        // Confirmation-mode readers still defer while the parent summary is
        // absent: only the validation view derives the pending outcome. This is
        // the strict contract that keeps confirmation from recording a branch
        // outcome before the parent is authoritative.
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> storeX.getActiveStakeDepositsOnAncestry(parentChainlength / slotsPerEpoch,
                        parent.getHash()),
                "confirmation-mode active-set read must defer on the unconfirmed parent");

        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(
                parentChainlength / slotsPerEpoch, parent.getHash());
        assertEquals(List.of(Utils.HEX.encode(seedKey.getPubKey())), pubkeys(activeY),
                "the confirmed summary excludes the vetoed/deferred STAKE from the active set");
        assertFalse(pubkeys(activeY).contains(Utils.HEX.encode(proposedKey.getPubKey())));

        CacheBlockService cache = new CacheBlockService();
        java.lang.reflect.Field mapperField = CacheBlockService.class.getDeclaredField("jsonmapper");
        mapperField.setAccessible(true);
        mapperField.set(cache, Json.jsonmapper());
        ServiceBaseCheck checkX = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                cache, Json.jsonmapper());
        ServiceBaseCheck checkY = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                cache, Json.jsonmapper());

        // Validation-mode active-set read on the unconfirmed-parent node derives
        // the same set as the confirmed-parent node (excludes the STAKE).
        List<StakeRecord> activeX = ReferenceVerdicts.validationView(storeX, checkX)
                .getActiveStakeDepositsOnAncestry(parentChainlength / slotsPerEpoch, parent.getHash());
        assertEquals(pubkeys(activeY), pubkeys(activeX),
                "unconfirmed-parent validation must derive the same active set as the confirmed parent");

        // The shared ancestry fold must derive the same confirmed set from the
        // persisted admission branch fact when the parent is unconfirmed.
        AncestryFold foldX = AncestryFold.walk(parent.getHash(), parentChainlength,
                ReferenceVerdicts.validationView(storeX, checkX), params);
        AncestryFold foldY = AncestryFold.walk(parent.getHash(), parentChainlength,
                ReferenceVerdicts.validationView(storeY, checkY), params);
        assertEquals(foldY.confirmedBlocks(), foldX.confirmedBlocks(),
                "ancestry-fold validation must agree between unconfirmed and confirmed parent nodes");

        // Drive the case through the production connect validation path
        // (checkChainSolidity is what saveChainConnectedLocked calls) on both
        // nodes: the child must validate identically, never deferring on the
        // parent's local confirmation state.
        SolidityState stateX = checkX.checkChainSolidity(child, false, storeX);
        SolidityState stateY = checkY.checkChainSolidity(child, false, storeY);
        assertEquals(SolidityState.State.Success, stateY.getState(),
                "the epoch-start child validates on the confirmed-parent node, got " + stateY);
        assertEquals(stateY.getState(), stateX.getState(),
                "the same child must validate identically on the unconfirmed-parent node, got " + stateX);
    }

    private Block stakeBlock(Block parent, PQKey depositor, BigInteger amount, long height,
            boolean unconfirmedFunding) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        if (unconfirmedFunding) {
            tx.addInput(Sha256Hash.of("unconfirmed-stake-funding".getBytes()),
                    Sha256Hash.of("unconfirmed-stake-funding-tx".getBytes()), 0L,
                    new Script(new byte[] { 0x51 }));
        }
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(amount, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            Set<Sha256Hash> refs) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(System.currentTimeMillis() / 1000L);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        long slot = Math.max(0L, chainlength - 1L);
        SlotData sd = new SlotData(slot, slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(new ArrayList<>()));
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        block.invalidateTransactionHashes();
        return block;
    }

    private Block epochStartBeacon(Block parent, PQKey proposer, long slot, long chainlength)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(parent.getHeight() + 1);
        block.setLastMiningRewardBlock(chainlength);
        block.setTime(System.currentTimeMillis() / 1000L);

        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        block.addTransaction(rewardTx);

        SlotData sd = new SlotData(slot, slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(new ArrayList<>()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        sd.setProposerSignature(new byte[0]);
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        sd.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(proposer.getPubKey(), sd.getSlot()));
        sd.setProposerSignature(proposer.sign(BeaconCommitment.compute(block, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }

    private void saveSeedDeposit(PostgreSQLFullBlockStore store, PQKey key) throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, key.getPubKeyHash());
        r.setBlockHash(null);
        r.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(key.getPubKey()));
        r.setActivatedEpoch(0);
        store.saveStakeDeposit(r);
    }

    private void saveDeposit(PostgreSQLFullBlockStore store, Block stakeBlock, PQKey key)
            throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, key.getPubKeyHash());
        r.setBlockHash(stakeBlock.getHash());
        r.setTxHash(stakeBlock.getTransactions().get(0).getHash());
        r.setActivatedEpoch(0);
        store.saveStakeDeposit(r);
    }

    private static List<String> pubkeys(List<StakeRecord> records) {
        List<String> keys = new ArrayList<>();
        for (StakeRecord r : records) {
            keys.add(Utils.HEX.encode(r.getPubkey()));
        }
        keys.sort(String::compareTo);
        return keys;
    }

    private void resetDatabases() throws Exception {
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
    }

    private void openStores() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);
    }

    private void closeStores() throws Exception {
        if (storeX != null) {
            storeX.close();
            storeX = null;
        }
        if (storeY != null) {
            storeY.close();
            storeY = null;
        }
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
}
