package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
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
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.layer0.params.Layer0Params;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-23 acceptance gate: exercise the election seed and canonical beacon
 * identity with PRODUCTION {@link Layer0Params}, not only the test parameters.
 */
public class ProductionParamsConsensusIT {

    private static final String DB = "bigtangle_production_params_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long spe;
    private PostgreSQLFullBlockStore store;
    private Block genesis;
    private PQKey validator;
    private byte[] secret;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
        }
        params = new Layer0Params();
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        secret = Sha256Hash.of("prod-secret".getBytes(StandardCharsets.UTF_8)).getBytes();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void productionParamsSeedAndBeaconIdentityAreStableAcrossBranchesAndReload() throws Exception {
        long top = 4L * spe - 1L;
        byte[] commit = RandaoService.randaoCommitment(secret, validator.getPubKey(), 3L);
        Block prev = genesis;
        Sha256Hash boundary2 = genesis.getHash();
        Sha256Hash boundary3 = genesis.getHash();
        for (long cl = 1; cl <= top; cl++) {
            List<AttestationData> votes = new ArrayList<>();
            if (cl == 3L * spe - 1L) {
                votes.add(randaoVote(2, boundary2, commit, null));
            } else if (cl == top) {
                votes.add(randaoVote(3, boundary3, null, secret));
            }
            Block b = beacon(prev, cl, votes, (int) (cl + 100));
            if (cl == 2L * spe) {
                boundary2 = b.getHash();
            }
            if (cl == 3L * spe) {
                boundary3 = b.getHash();
            }
            store.put(b);
            prev = b;
        }
        Block branchA = extend(prev, top + 1, 5L * spe, 11);
        Block branchB = extend(prev, top + 1, 5L * spe, 22);
        long slot = 5L * spe + 1L;
        byte[] seedA = RandaoService.seedForAncestry(branchA, slot, spe, store);
        byte[] seedB = RandaoService.seedForAncestry(branchB, slot, spe, store);
        assertArrayEquals(seedA, seedB,
                "production-parameter seed must not depend on the candidate boundary block");
        assertNotEquals(branchA.getHash(), Sha256Hash.wrap(seedA),
                "seed must never equal the candidate boundary block hash");

        Block reloaded = params.getDefaultSerializer().makeBlock(branchA.unsafeBitcoinSerialize());
        assertEquals(branchA.getHash(), reloaded.getHash(),
                "production-parameter beacon identity round-trips after storage/reload");
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_BEACON));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TOKEN_CREATION),
                "production L0 parameters allow stablecoin token creation");
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY),
                "production L0 parameters allow stablecoin policies");
    }

    private Block extend(Block from, long fromCl, long toCl, int salt) throws Exception {
        Block prev = from;
        for (long cl = fromCl; cl <= toCl; cl++) {
            Block b = beacon(prev, cl, new ArrayList<>(), salt * 100 + (int) cl);
            store.put(b);
            prev = b;
        }
        return prev;
    }

    private AttestationData randaoVote(long targetEpoch, Sha256Hash targetCheckpoint,
            byte[] commitmentValue, byte[] revealValue) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(validator.getPubKey(), targetEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(0L);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(genesis.getHash());
        a.setTargetCheckpoint(targetCheckpoint);
        a.setValidatorPubkey(validator.getPubKey());
        a.setRandaoCommitment(commitmentValue);
        a.setRandaoReveal(revealValue);
        AttestationSigner.sign(a, validator, params);
        return a;
    }

    private Block beacon(Block prev, long chainlength, List<AttestationData> votes, int salt)
            throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 1_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / spe, salt, prev.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }
}
