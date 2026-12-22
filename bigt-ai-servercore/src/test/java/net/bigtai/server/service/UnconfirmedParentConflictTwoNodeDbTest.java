package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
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
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * 2026-12-23 latest review item 2: real-PostgreSQL two-node regression through
 * the production save/connect and confirmation paths. Node Y has parent P
 * confirmed; node X has P unconfirmed on a competing sibling branch. The child
 * C names a conflicting fee-paying reference R2 while P accepted R1. Both nodes
 * must derive the same parent outcome and reject C, and a later production
 * reorg on Y must unwind P and drop its branch summary.
 */
public class UnconfirmedParentConflictTwoNodeDbTest {

    private static final String DB_X = "bigtangle_unconf_conflict_x";
    private static final String DB_Y = "bigtangle_unconf_conflict_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final class ConflictKeyHandler implements BlockTypeHandler {
        @Override
        public String referenceConflictKey(Block block) {
            if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0) == null
                    || block.getTransactions().get(0).getData() == null) {
                return null;
            }
            return "conflict:" + new String(block.getTransactions().get(0).getData(),
                    java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public SolidityState checkFull(SolidityContext ctx) {
            return SolidityState.getSuccessState();
        }

        @Override
        public SolidityState checkFormal(SolidityContext ctx) {
            return SolidityState.getSuccessState();
        }
    }

    static {
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_GOVERNANCE, ConflictKeyHandler::new);
    }

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private String urlX;
    private String urlY;
    private PQKey seedKey;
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
        params = TestParams.get();
        urlX = base + DB_X;
        urlY = base + DB_Y;
        storeX = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(urlX, USER, PASSWORD));
        storeY = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(urlY, USER, PASSWORD));
        storeX.create();
        storeY.create();
        seedKey = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(seedKey.getPubKey());
        CasperService.useAttestationPolicy(params);
        genesis = UtilGeneseBlock.createGenesis(params);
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
    public void confirmedAndUnconfirmedParentViewsRejectConflictingFeePayingChildAndUnwind() throws Exception {
        long spe = params.getSlotsPerEpoch();
        long nowSeconds = System.currentTimeMillis() / 1000L;

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            bootstrapStore(store);
            seedStake(store);
        }

        // Fee-paying conflicting reference blocks: both spend a genesis UTXO
        // and burn 100 BIG, and both carry the same conflict key.
        Block r1 = feePayingConflictBlock(genesis, "same-anchor", "r1", nowSeconds - 4);
        Block r2 = feePayingConflictBlock(genesis, "same-anchor", "r2", nowSeconds - 4);
        assertFalse(r1.getHash().equals(r2.getHash()));
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installReference(store, r1, "r1");
            installReference(store, r2, "r2");
        }

        // Confirmed base beacon B0 at chainlength 63, slot 62.
        Block base = signedBeacon(genesis, seedKey, 62L, 63L, 63L, Set.of(), List.of(),
                nowSeconds - 3, List.of());
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            installConfirmedBase(store, base);
        }

        // Parent P at chainlength 64, slot 63, accepts R1 and carries the epoch
        // 0 attestation needed by the epoch-start child fee split.
        AttestationData vote = epochZeroVote(genesis, base);
        Block parent = signedBeacon(base, seedKey, 63L, 64L, 64L, Set.of(r1.getHash()),
                List.of(vote), nowSeconds - 2, List.of());

        // Node Y: P is confirmed through the production save/connect and
        // confirmation path.
        BlockStoreService nodeY = newNode(urlY);
        deliver(nodeY, storeY, parent);
        assertTrue(storeY.getRewardConfirmed(parent.getHash()),
                "precondition: parent P is confirmed on node Y");

        // Build the epoch-start child C that pays R2's non-zero fee, using the
        // same plan the proposer/verifier derive.
        BigInteger r2Fee = SlotService.computeFeeSurplus(r2, storeY, params);
        assertTrue(r2Fee.signum() > 0, "precondition: R2 has a non-zero fee surplus");
        long rewardEpoch = SlotService.rewardVoterEpoch(64L, 64L, spe, true);
        List<StakeRecord> splitValidators = SlotService.selectionValidators(rewardEpoch, 64L,
                parent, storeY, spe);
        Set<String> splitVoters = CasperService.votersForEpoch(rewardEpoch, parent.getHash(),
                storeY, spe);
        Map<String, BigInteger> plan = EpochRewardService.planEpochRewards(r2Fee, splitValidators,
                splitVoters, params);
        assertFalse(plan.isEmpty(), "precondition: epoch fee split has a voter recipient");
        List<Transaction> payouts = new ArrayList<>();
        for (Map.Entry<String, BigInteger> entry : plan.entrySet()) {
            Transaction payout = new Transaction(params);
            payout.addOutput(new Coin(entry.getValue(), NetworkParameters.BIGT_AI_TOKENID),
                    Address.fromBase58(params, entry.getKey()));
            payouts.add(payout);
        }
        Block child = signedBeacon(parent, seedKey, 64L, 65L, 65L, Set.of(r2.getHash()),
                List.of(), nowSeconds - 1, payouts);

        // Node X: confirm a higher-hash sibling Q at the same chainlength first,
        // then connect P as an unconfirmed side-branch beacon.
        BlockStoreService nodeX = newNode(urlX);
        Block sibling = null;
        for (int attempt = 0; attempt < 256 && sibling == null; attempt++) {
            Block candidate = signedBeacon(base, seedKey, 65L + attempt, 64L, 64L, Set.of(),
                    List.of(), nowSeconds - 2 + attempt, List.of());
            if (candidate.getHash().toString().compareTo(parent.getHash().toString()) > 0) {
                sibling = candidate;
            }
        }
        assertNotNull(sibling, "precondition: found a same-chainlength sibling Q with higher hash");
        deliver(nodeX, storeX, sibling);
        assertTrue(storeX.getRewardConfirmed(sibling.getHash()),
                "precondition: sibling Q is confirmed on node X");
        deliver(nodeX, storeX, parent);
        assertTrue(storeX.get(parent.getHash()) != null,
                "precondition: parent P is stored on node X");
        assertFalse(storeX.getRewardConfirmed(parent.getHash()),
                "precondition: parent P remains unconfirmed on node X");

        // Shared validation verdict must agree on both nodes: P's derived
        // accepted R1 vetoes the conflicting R2.
        ServiceBaseCheck checkY = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, Json.jsonmapper());
        ServiceBaseCheck checkX = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, Json.jsonmapper());
        checkY.handlerRegistry().register(BlockType.BLOCKTYPE_GOVERNANCE, new ConflictKeyHandler());
        checkX.handlerRegistry().register(BlockType.BLOCKTYPE_GOVERNANCE, new ConflictKeyHandler());
        ReferenceVerdicts.Result verdictY = SettlementReferences.resolveForValidation(
                Set.of(r2.getHash()), false, 65L, parent.getHash(), storeY, checkY, null).verdict();
        ReferenceVerdicts.Result verdictX = SettlementReferences.resolveForValidation(
                Set.of(r2.getHash()), false, 65L, parent.getHash(), storeX, checkX, null).verdict();
        assertTrue(verdictY.isVetoed(r2.getHash()),
                "confirmed parent must veto the conflicting child reference");
        assertTrue(verdictX.isVetoed(r2.getHash()),
                "unconfirmed parent's derived outcome must veto the same conflicting reference");
        assertEquals(verdictY.accepted(), verdictX.accepted());
        assertEquals(verdictY.vetoed(), verdictX.vetoed());

        // Deliver C through the production connect/confirmation path on both
        // nodes. Neither node may accept or store the invalid child.
        deliver(nodeY, storeY, child);
        deliver(nodeX, storeX, child);
        assertNull(storeY.get(child.getHash()),
                "node Y must reject the child whose fee pays the vetoed reference");
        assertNull(storeX.get(child.getHash()),
                "node X must reject the child for the same reason while P is unconfirmed");

        // Production reorg on node Y: a competing beacon P2 at the same
        // chainlength supersedes P. The unwind must clear P's recorded summary
        // and R1's confirmed state.
        Block replacement = signedBeacon(base, seedKey, 66L, 64L, 64L, Set.of(), List.of(),
                nowSeconds - 2, List.of());
        storeY.put(replacement);
        ServiceVerifyReward verifier = unwindVerifier();
        ServiceVerifyReward.ReorgOutcome outcome = BlockStoreService.adoptBranchInOwnedBatch(
                storeY, params, verifier, replacement, new ArrayList<>());
        assertTrue(outcome.adopted(), "reorg onto the competing sibling must be adopted: " + outcome);
        assertTrue(storeY.getRewardConfirmed(replacement.getHash()),
                "the replacement sibling becomes the confirmed head");
        assertFalse(storeY.getRewardConfirmed(parent.getHash()),
                "the losing parent P is unconfirmed by the reorg");
        assertFalse(storeY.getBlockEvaluationsByhashs(r1.getHash()).isConfirmed(),
                "R1 confirmed only by the losing branch is unconfirmed");
        assertNull(storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(parent.getHash().getBytes())),
                "the reorg must remove the losing branch's recorded outcome summary");
        assertTrue(storeY.getPosStateByServicePrefix(ReferenceVerdicts.OUTCOME_SERVICE,
                Utils.HEX.encode(parent.getHash().getBytes()) + "|").isEmpty(),
                "the reorg must remove the losing branch's per-reference outcome rows");
    }

    private void bootstrapStore(PostgreSQLFullBlockStore store) throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
    }

    private void seedStake(PostgreSQLFullBlockStore store) throws Exception {
        StakeRecord seed = new StakeRecord(seedKey.getPubKey(), StakeService.MIN_STAKE,
                seedKey.getPubKeyHash());
        seed.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(seedKey.getPubKey()));
        seed.setActivatedEpoch(0L);
        store.saveStakeDeposit(seed);
    }

    private void installConfirmedBase(PostgreSQLFullBlockStore store, Block base) throws Exception {
        store.put(base);
        store.updateBlockEvaluationChainlength(base.getHash(), 63L);
        store.updateBlockEvaluationConfirmed(base.getHash(), true);
        store.updateBlockEvaluationSolid(base.getHash(), 2L);
        store.insertReward(base.getHash(), genesis.getHash(), 63L);
        store.updateRewardConfirmed(base.getHash(), true);
        store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(base.getHash().getBytes()),
                ReferenceVerdicts.frameSummary("B|1\n"));
    }

    private Block feePayingConflictBlock(Block parent, String conflictKey, String txTag, long time)
            throws Exception {
        Sha256Hash fundingTx = Sha256Hash.of(("funding-" + txTag).getBytes());
        UTXO funding = new UTXO();
        funding.setBlockHash(parent.getHash());
        funding.setHash(fundingTx);
        funding.setIndex(0L);
        funding.setValue(new Coin(BigInteger.valueOf(10_000), NetworkParameters.BIGT_AI_TOKENID));
        funding.setScript(new Script(new byte[] { 0x51 }));
        funding.setConfirmed(true);
        funding.setSpent(false);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.addUnspentTransactionOutput(List.of(funding));
        }

        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_GOVERNANCE.name(), time, 0);
        block.setHeight(1L);
        Transaction tx = new Transaction(params);
        tx.setData(conflictKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        tx.addInput(parent.getHash(), fundingTx, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(new TransactionOutput(params, tx,
                new Coin(BigInteger.valueOf(9_000), NetworkParameters.BIGT_AI_TOKENID),
                new byte[] { 0x51 }));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private void installReference(PostgreSQLFullBlockStore store, Block block, String tag)
            throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(block.getHash(), false);
        store.updateBlockEvaluationSolid(block.getHash(), 0L);
    }

    private AttestationData epochZeroVote(Block target, Block base) {
        long spe = params.getSlotsPerEpoch();
        AttestationData vote = new AttestationData();
        vote.setSlot(AttestationData.assignedSlot(seedKey.getPubKey(), 0L, spe));
        vote.setEpoch(0L);
        vote.setSourceEpoch(0L);
        vote.setTargetEpoch(0L);
        vote.setSourceCheckpoint(target.getHash());
        vote.setTargetCheckpoint(target.getHash());
        vote.setBeaconBlockHash(base.getHash());
        vote.setValidatorPubkey(seedKey.getPubKey());
        AttestationSigner.sign(vote, seedKey, params);
        return vote;
    }

    private Block signedBeacon(Block parent, PQKey proposer, long slot, long chainlength, long height,
            Set<Sha256Hash> refs, List<AttestationData> votes, long timeSeconds,
            List<Transaction> extraTransactions) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(height);
        block.setLastMiningRewardBlock(chainlength);
        block.setTime(timeSeconds);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(refs), chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        block.addTransaction(rewardTx);
        for (Transaction extra : extraTransactions) {
            block.addTransaction(extra);
        }
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        sd.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(proposer.getPubKey(), sd.getSlot()));
        sd.setProposerSignature(proposer.sign(BeaconCommitment.compute(block, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }

    private void deliver(BlockStoreService node, PostgreSQLFullBlockStore store, Block block)
            throws Exception {
        node.addFromSync(block, false, store);
        node.processChainConnected(store, false, false);
    }

    private BlockStoreService newNode(String url) throws Exception {
        BlockStoreService service = new BlockStoreService();
        ObjectMapper mapper = Json.jsonmapper();
        CacheBlockService cache = new CacheBlockService();
        setField(cache, "jsonmapper", mapper);
        setField(service, "networkParameters", params);
        setField(service, "serverConfiguration", new ServerConfiguration());
        setField(service, "storeService", new StoreOpener(url));
        setField(service, "cacheBlockService", cache);
        setField(service, "jsonmapper", mapper);
        setField(service, "mempoolService", null);
        setField(service, "stakeServiceProvider", emptyProvider());
        setField(service, "casperServiceProvider", emptyProvider());
        setField(service, "slotServiceProvider", emptyProvider());
        setField(service, "ghostServiceProvider", emptyProvider());
        setField(service, "syncBlockServiceProvider", emptyProvider());
        setField(service, "scheduleConfigurationProvider", emptyProvider());
        return service;
    }

    private ServiceVerifyReward unwindVerifier() throws Exception {
        ObjectMapper mapper = Json.jsonmapper();
        CacheBlockService cache = new CacheBlockService();
        setField(cache, "jsonmapper", mapper);
        ServiceVerifyReward verifier = new ServiceVerifyReward(new ServerConfiguration(), params,
                cache, mapper);
        verifier.setCasperServiceProvider(emptyProvider());
        verifier.setSlotServiceProvider(emptyProvider());
        ObjectProvider<StakeService> stakeProvider = mock(ObjectProvider.class);
        when(stakeProvider.getIfAvailable()).thenReturn(mock(StakeService.class));
        verifier.setStakeServiceProvider(stakeProvider);
        return verifier;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private final class StoreOpener extends StoreService {
        private final String url;

        StoreOpener(String url) {
            this.url = url;
        }

        @Override
        public BlockStoreInterface getStore() throws BlockStoreException {
            try {
                return new PostgreSQLFullBlockStore(params, DriverManager.getConnection(url, USER, PASSWORD));
            } catch (SQLException e) {
                throw new BlockStoreException(e);
            }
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
