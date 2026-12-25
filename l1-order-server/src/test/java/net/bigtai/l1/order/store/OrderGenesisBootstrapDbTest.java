package net.bigtai.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;

/**
 * D1/D2 (2026-12-02): a fresh ORDER chain bootstraps from the production
 * genesis-validator list — no test-only proposer.
 *
 * <p>This is the ORDER counterpart of {@code GenesisGateMatrixIT}: two REAL
 * PostgreSQL stores created by the production seeder
 * ({@code createNewStore}), the configured seed authoring the first beacon that
 * confirms a real STAKE block, a boundary snapshot, and finality derived from
 * the chain's own embedded votes. No ORDER test previously started from genesis
 * with a seed; the others use {@code RewardService.ensureTestProposer}, which
 * has no production equivalent.
 *
 * <p>The remaining cases pin the fail-fast rule and D2: a seedless fresh ORDER
 * store refuses to start, and two different lists are two different genesis
 * hashes.
 */
class OrderGenesisBootstrapDbTest {

    private static final String DB_A = "bigtangle_order_genesis_a";
    private static final String DB_B = "bigtangle_order_genesis_b";
    private static final String DB_C = "bigtangle_order_genesis_seedless";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private final NetworkParameters params = new OrderMatchL1Params();
    private final long spe = new OrderMatchL1Params().getSlotsPerEpoch();
    private PQKey seedKey;
    private OrderPostgreSQLFullBlockStore storeA;
    private OrderPostgreSQLFullBlockStore storeB;
    private String previousValidators;
    private String previousOptional;

    @BeforeEach
    void setUp() throws Exception {
        seedKey = PQKey.createNew();
        previousValidators = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        previousOptional = System.getProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY);
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(seedKey.getPubKey()) + ":" + StakeService.MIN_STAKE);
        // Assert the production rule here, not the Maven test opt-out.
        System.setProperty(GenesisValidatorSeeds.OPTIONAL_PROPERTY, "false");
        storeA = openStore(DB_A);
        storeB = openStore(DB_B);
    }

    @AfterEach
    void tearDown() throws Exception {
        close(storeA);
        close(storeB);
        restore(GenesisValidatorSeeds.PROPERTY, previousValidators);
        restore(GenesisValidatorSeeds.OPTIONAL_PROPERTY, previousOptional);
    }

    @Test
    void twoStoresBootstrapFromTheSeededIdentityAndReachFinality() throws Exception {
        // ── the production seeder wrote the configured identity ───────────
        assertEquals(1, storeA.getAllStakeDeposits().size());
        assertEquals(1, storeB.getAllStakeDeposits().size());
        assertEquals(Utils.HEX.encode(seedKey.getPubKey()),
                Utils.HEX.encode(storeA.getAllStakeDeposits().get(0).getPubkey()),
                "the seeded row is the configured production identity");
        String digestA = new String(storeA.getPosState(GenesisValidatorSeeds.STATE_SERVICE,
                GenesisValidatorSeeds.DIGEST_KEY), java.nio.charset.StandardCharsets.UTF_8);
        String digestB = new String(storeB.getPosState(GenesisValidatorSeeds.STATE_SERVICE,
                GenesisValidatorSeeds.DIGEST_KEY), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(digestA.isEmpty());
        assertEquals(digestA, digestB, "both nodes commit the same bootstrap digest");

        Block genesis = UtilGeneseBlock.createGenesis(params);
        assertEquals(genesis.getHash(), UtilGeneseBlock.createGenesis(params).getHash(),
                "genesis is deterministic for the same configuration");

        // ── a real STAKE block referenced by the first beacon ─────────────
        Block stake = stakeBlock(genesis);
        Block first = beacon(genesis, 0, 1, List.of(stake.getHash()), List.of());
        for (OrderPostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            store.put(stake);
            store.put(first);
            store.insertReward(first.getHash(), genesis.getHash(), 1);
            store.updateRewardConfirmed(first.getHash(), true);
            materializeSummary(first, store);
        }

        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        assertTrue(check.verifyProposerSignature(first, storeA),
                "the first beacon signed by the genesis seed must verify on node A");
        assertTrue(check.verifyProposerSignature(first, storeB),
                "the first beacon signed by the genesis seed must verify on node B");

        // ── the beacon confirms the STAKE through the live vehicle ────────
        StakeService stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        for (OrderPostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            List<BlockWrap> wraps = new ArrayList<>();
            wraps.add(new BlockWrap(stake, store.getBlockEvaluationsByhashs(stake.getHash()), params));
            PosTransitionService.applyConfirmed(stakeService, wraps, 0, spe, -1L, first, store);
            assertEquals(1, store.getAllStakeDeposits().size(),
                    "the seed row is replaced by its confirmed STAKE, not duplicated");
        }

        // ── boundary snapshot: the election set is a chain fact ────────────
        SlotService.snapshotValidatorsForEpoch(0, genesis.getHash(), storeA, spe);
        SlotService.snapshotValidatorsForEpoch(0, genesis.getHash(), storeB, spe);
        assertNotNull(storeA.getPosState("posvalidators",
                SlotService.boundarySnapshotKey(0, genesis.getHash())),
                "the confirmed STAKE must produce an election snapshot on node A");
        assertNotNull(storeB.getPosState("posvalidators",
                SlotService.boundarySnapshotKey(0, genesis.getHash())),
                "the confirmed STAKE must produce an election snapshot on node B");

        // ── finality from the chain's own embedded votes ───────────────────
        // Chainlength tracks the slot so each epoch has a derivable boundary
        // (epoch e's boundary is the first block with chainlength >= e*slots).
        // The votes ride in a LATER beacon: an attestation cannot target the
        // hash of the block that contains it.
        Block b1 = beacon(first, 1 * spe, 1 * spe, List.of(), List.of());
        Block b2 = beacon(b1, 2 * spe, 2 * spe, List.of(), List.of());
        Block b3 = beacon(b2, 3 * spe, 3 * spe, List.of(), List.of());
        for (OrderPostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            for (Block b : List.of(b1, b2, b3)) {
                store.put(b);
                materializeSummary(b, store);
            }
        }
        // ORDER is a bridge light-client chain, so each vote must carry a valid
        // bridge checkpoint sidecar for its target boundary to count.
        List<AttestationData> votes = List.of(
                sidecarVote(1, b1, genesis.getHash(), storeA),
                sidecarVote(2, b2, b1.getHash(), storeA),
                sidecarVote(3, b3, b2.getHash(), storeA));
        Block carrier = beacon(b3, 4 * spe, 4 * spe, List.of(), votes);
        for (OrderPostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            store.put(carrier);
            materializeSummary(carrier, store);
        }
        long finalizedA = CasperService.finalizedEpochOnAncestry(carrier, storeA, spe, 3, 4);
        long finalizedB = CasperService.finalizedEpochOnAncestry(carrier, storeB, spe, 3, 4);
        assertTrue(finalizedA >= 1, "node A must finalize epoch >= 1, got " + finalizedA);
        assertEquals(finalizedA, finalizedB, "both nodes derive the same finalized epoch");
    }

    @Test
    void aSeedlessFreshOrderStoreRefusesToStart() throws Exception {
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        dropDatabase(DB_C);
        try (Connection conn = conn(DB_C)) {
            OrderPostgreSQLFullBlockStore store = new OrderPostgreSQLFullBlockStore(params, conn);
            BlockStoreException e = assertThrows(BlockStoreException.class, store::create,
                    "a fresh ORDER store without a genesis-validator list must not start");
            assertTrue(e.getMessage() != null && e.getMessage().contains("no genesis validators"),
                    e.getMessage());
        }
    }

    @Test
    void differentValidatorListsAreDifferentGenesisHashes() {
        Block a = UtilGeneseBlock.createGenesis(params);
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(PQKey.createNew().getPubKey()) + ":" + StakeService.MIN_STAKE);
        Block b = UtilGeneseBlock.createGenesis(params);
        assertFalse(a.getHash().equals(b.getHash()),
                "the validator list is part of the genesis hash (D2)");
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private static void materializeSummary(Block beacon, BlockStoreInterface store) throws Exception {
        RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
        StringBuilder sb = new StringBuilder("B|1\n");
        if (ri != null && ri.getBlocks() != null) {
            for (Sha256Hash ref : new java.util.TreeSet<>(ri.getBlocks())) {
                sb.append("A|").append(ref).append('\n');
            }
        }
        store.savePosState(net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(beacon.getHash().getBytes()),
                net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(sb.toString()));
    }

    private OrderPostgreSQLFullBlockStore openStore(String name) throws Exception {
        dropDatabase(name);
        OrderPostgreSQLFullBlockStore store = new OrderPostgreSQLFullBlockStore(params, conn(name));
        store.create();
        return store;
    }

    private static Connection conn(String name) throws SQLException {
        try {
            return DriverManager.getConnection("jdbc:postgresql://" + HOST + ":" + PORT + "/" + name,
                    USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("no PostgreSQL at " + HOST + ":" + PORT + ": " + e.getMessage());
            throw e;
        }
    }

    private static void dropDatabase(String name) throws SQLException {
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(
                    "jdbc:postgresql://" + HOST + ":" + PORT + "/postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("no PostgreSQL at " + HOST + ":" + PORT + ": " + e.getMessage());
            return;
        }
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + name + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + name);
            s.execute("CREATE DATABASE " + name);
        } finally {
            maintenance.close();
        }
    }

    private static void close(BlockStoreInterface store) {
        if (store instanceof AutoCloseable) {
            try {
                ((AutoCloseable) store).close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private static void restore(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private Block beacon(Block parent, long slot, long chainlength, List<Sha256Hash> refs,
            List<AttestationData> votes) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>(refs));
        ri.setValidatorSetHash(Sha256Hash.of("order-bootstrap-validator-set".getBytes()));
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);

        for (AttestationData v : votes) {
            net.bigtai.core.ValidatorPubkeyIndex.register(v.getValidatorPubkey());
        }
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        sd.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(seedKey.getPubKey(), slot));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        b.addTransaction(slotTx);

        sd.setProposerSignature(new byte[0]);
        Sha256Hash commitment = BeaconCommitment.compute(b, sd);
        sd.setProposerSignature(seedKey.sign(commitment).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        b.invalidateTransactionHashes();
        return b;
    }

    private Block stakeBlock(Block parent) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = seedKey.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = seedKey.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(seedKey);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), seedKey);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData vote(long epoch, Sha256Hash target, Sha256Hash source) {
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(seedKey.getPubKey(), epoch, spe));
        a.setEpoch(epoch);
        a.setSourceEpoch(epoch - 1);
        a.setTargetEpoch(epoch);
        a.setBeaconBlockHash(target);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(seedKey.getPubKey());
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        a.setSignature(seedKey.sign(a.signingHash(params)).serialize());
        return a;
    }

    private AttestationData sidecarVote(long epoch, Block target, Sha256Hash source,
            OrderPostgreSQLFullBlockStore store) throws Exception {
        AttestationData a = vote(epoch, target.getHash(), source);
        RewardInfo ri = new RewardInfo().parseChecked(
                target.getTransactions().get(0).getData());
        long boundary = BridgeLightClientCommitments.checkpointChainlength(epoch, spe);
        Sha256Hash root = BridgeLightClientCommitments.confirmedRootForBoundary(
                store, target.getHash(), boundary);
        assertNotNull(root, "fixture precondition: target boundary root is derivable");
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(),
                epoch - 1, source, epoch, target.getHash(), ri.getValidatorSetHash(), root);
        a.setBridgeCheckpointSignature(seedKey.sign(digest).serialize());
        // The sidecar is inside the attestation message hash, so the vote
        // signature must be produced after the sidecar is attached.
        a.setSignature(seedKey.sign(a.signingHash(params)).serialize());
        return a;
    }
}
