package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * F-2 (2026-12-23 review): the slot/chainlength uniqueness gates must derive
 * their marker from the canonical confirmed reward row, not a node-local
 * pos_state alias. A store that lost the alias must reach the same verdict as
 * a peer that still has it, and must supersede (unconfirm) the confirmed
 * sibling before confirming the candidate.
 */
public class SlotChainlengthMarkerDerivedDbTest {

    private static final String DB_A = "bigtangle_marker_derived_a";
    private static final String DB_B = "bigtangle_marker_derived_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeA;
    private PostgreSQLFullBlockStore storeB;
    private ServiceVerifyReward verifier;
    private Block genesis;
    private Block marker;
    private Block candidate;
    private final long chainlength = 2L;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_A, DB_B }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        CasperService.useAttestationPolicy(params);
        storeA = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_A, USER, PASSWORD));
        storeB = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB_B, USER, PASSWORD));
        storeA.create();
        storeB.create();
        CacheBlockService cache = new CacheBlockService() {
            {
                this.jsonmapper = Json.jsonmapper();
            }
        };
        verifier = new ServiceVerifyReward(mock(ServerConfiguration.class), params, cache, Json.jsonmapper());
        buildBranches();
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    private void buildBranches() throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        PQKey validator = PQKey.createNew();
        ValidatorPubkeyIndex.register(validator.getPubKey());
        long spe = params.getSlotsPerEpoch();

        Block markerParent = beacon(genesis, genesis.getHash(), 1L, 10L, 1, List.of());
        marker = beacon(markerParent, markerParent.getHash(), chainlength, 12L, 2, List.of());
        Block candidateParent = beacon(genesis, genesis.getHash(), 1L, 11L, 3, List.of());

        AttestationData vote = new AttestationData();
        long voteSlot = AttestationData.assignedSlot(validator.getPubKey(), 0L, spe);
        vote.setSlot(voteSlot);
        vote.setEpoch(params.getEpochForSlot(voteSlot));
        vote.setSourceEpoch(0L);
        vote.setTargetEpoch(0L);
        vote.setSourceCheckpoint(genesis.getHash());
        vote.setTargetCheckpoint(candidateParent.getHash());
        vote.setBeaconBlockHash(candidateParent.getHash());
        vote.setValidatorPubkey(validator.getPubKey());
        AttestationSigner.sign(vote, validator, params);
        candidate = beacon(candidateParent, candidateParent.getHash(), chainlength, 12L, 4,
                List.of(vote));

        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationSolid(genesis.getHash(), 0L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);

            putBeacon(store, markerParent, genesis.getHash(), 1L, true);
            putBeacon(store, candidateParent, genesis.getHash(), 1L, false);
            putBeacon(store, marker, markerParent.getHash(), chainlength, true);
            putBeacon(store, candidate, candidateParent.getHash(), chainlength, false);

            StakeRecord seed = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                    validator.getPubKeyHash());
            seed.setBlockHash(null);
            seed.setActivatedEpoch(0L);
            store.saveStakeDeposit(seed);
        }
        // Only store A still has the node-local aliases; B lost them (fresh
        // replay/partial state loss). Both must derive the same canonical marker.
        storeA.savePosState("chainlen", "cl_" + chainlength, marker.getHash().getBytes());
        storeA.savePosState("slotmap", "beacon_12", marker.getHash().getBytes());
    }

    private void putBeacon(PostgreSQLFullBlockStore store, Block block, Sha256Hash prevReward,
            long cl, boolean confirmed) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), cl);
        store.updateBlockEvaluationSolid(block.getHash(), confirmed ? 2L : 0L);
        store.insertReward(block.getHash(), prevReward, cl);
        if (confirmed) {
            store.updateRewardConfirmed(block.getHash(), true);
            store.updateBlockEvaluationConfirmed(block.getHash(), true);
        }
    }

    private Block beacon(Block dagParent, Sha256Hash prevReward, long cl, long slot, int salt,
            List<AttestationData> votes) throws Exception {
        Block b = Block.createBlock(params, dagParent, dagParent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(cl);
        b.setTime(1_700_000_000L + salt * 10_000L + cl);
        RewardInfo ri = new RewardInfo(prevReward, new HashSet<>(), cl);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        b.addTransaction(rewardTx);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), salt, dagParent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    @Test
    public void deletedChainlengthMarkerStillSupersedesConfirmedSibling() throws Exception {
        assertSameOutcomeAndCanonicalCleanup("sameChainlengthGateEntry", chainlength);
    }

    @Test
    public void deletedSlotMarkerStillSupersedesConfirmedSibling() throws Exception {
        assertSameOutcomeAndCanonicalCleanup("sameSlotGateEntry", null);
    }

    @Test
    public void realConfirmEntryReachesTheSameSupersedeOutcomeWithoutLocalMarkers() throws Exception {
        confirmPathVerifier(storeA).verifyRewardChainConfirmReferenced(candidate, storeA);
        confirmPathVerifier(storeB).verifyRewardChainConfirmReferenced(candidate, storeB);
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeA, storeB }) {
            assertTrue(store.getBlockEvaluationsByhashs(candidate.getHash()).isConfirmed(),
                    "the winning candidate must be confirmed through the real confirm entry");
            assertTrue(store.getRewardConfirmed(candidate.getHash()),
                    "the winning candidate must own the canonical confirmed reward row");
            assertFalse(store.getBlockEvaluationsByhashs(marker.getHash()).isConfirmed(),
                    "the superseded sibling must not stay confirmed at the same chainlength");
            assertFalse(store.getRewardConfirmed(marker.getHash()),
                    "the superseded sibling's reward row must be unconfirmed");
            TXReward confirmed = store.getRewardConfirmedAtHeight(chainlength);
            assertTrue(confirmed != null, "a canonical confirmed reward row must exist at the height");
            assertEquals(candidate.getHash(), confirmed.getBlockHash(),
                    "exactly the winning candidate must hold the canonical height row");
        }
    }

    private ServiceVerifyReward confirmPathVerifier(PostgreSQLFullBlockStore backing) throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(false);
        when(cache.isTxValidated(any(Block.class))).thenReturn(false);
        when(cache.getMaxConfirmedReward(any())).thenReturn(backing.getMaxConfirmedReward());
        return new ServiceVerifyReward(mock(ServerConfiguration.class), params, cache,
                Json.jsonmapper()) {
            @Override
            public long getRewardCutoffHeight(Sha256Hash prevRewardHash,
                    net.bigtai.store.BlockStoreInterface s) {
                return 0L;
            }

            @Override
            protected SolidityState checkBeaconSolidity(Block b,
                    net.bigtai.store.BlockStoreInterface s) {
                return SolidityState.getSuccessState();
            }

            @Override
            public void solidifyBlocks(RewardInfo info,
                    net.bigtai.store.BlockStoreInterface s) {
            }

            @Override
            public void solidifyBlock(Block block, SolidityState state,
                    boolean setChainlengthSuccess, net.bigtai.store.BlockStoreInterface s) {
            }

            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash,
                    net.bigtai.store.BlockStoreInterface s) throws BlockStoreException {
                Block b = s.get(hash);
                if (b == null) {
                    return null;
                }
                return new BlockWrap(b, s.getBlockEvaluationsByhashs(hash), params);
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b,
                    net.bigtai.store.BlockStoreInterface s, Sha256Hash branchAnchor) {
                return SolidityState.getSuccessState();
            }

            @Override
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    net.bigtai.store.BlockStoreInterface s) {
                return false;
            }

            @Override
            public void confirmBlocksSorted(net.bigtai.store.BlockStoreInterface s, long cl,
                    boolean checksum, Collection<BlockWrap> blocks,
                    HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    s.updateBlockEvaluationConfirmed(w.getBlockHash(), true);
                    s.updateRewardConfirmed(w.getBlockHash(), true);
                }
            }
        };
    }

    private void assertSameOutcomeAndCanonicalCleanup(String gateName, Long chainlengthArg)
            throws Exception {
        Method gate = chainlengthArg == null
                ? ServiceVerifyReward.class.getDeclaredMethod(gateName, Block.class,
                        net.bigtai.store.BlockStoreInterface.class)
                : ServiceVerifyReward.class.getDeclaredMethod(gateName, Block.class, long.class,
                        net.bigtai.store.BlockStoreInterface.class);
        gate.setAccessible(true);

        Object resultA = invoke(gate, storeA, chainlengthArg);
        Object resultB = invoke(gate, storeB, chainlengthArg);
        assertEquals(resultA, resultB,
                "the marker alias must not change the sibling verdict: " + gateName);
        assertEquals(candidate.getHash(), resultA,
                "the candidate with the branch majority vote must win the gate");
        assertNull(storeA.getRewardConfirmedAtHeight(chainlength),
                "store A must unconfirm the old confirmed row before confirming the candidate");
        assertNull(storeB.getRewardConfirmedAtHeight(chainlength),
                "a store that lost its local marker must still unconfirm the confirmed sibling");
    }

    private Object invoke(Method gate, PostgreSQLFullBlockStore store, Long chainlengthArg)
            throws Exception {
        try {
            return chainlengthArg == null
                    ? gate.invoke(verifier, candidate, store)
                    : gate.invoke(verifier, candidate, chainlengthArg, store);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new AssertionError(cause);
        }
    }
}
