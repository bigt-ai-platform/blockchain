package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/** 2026-12-23 review item 5: chain-axis seed independent of boundary offsets/skipped slots. */
public class ElectionSeedIndependentIT {

    private static final String DB = "bigtangle_seed_independent_it";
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
    private byte[] commitment;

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
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        secret = Sha256Hash.of("seed-secret".getBytes(StandardCharsets.UTF_8)).getBytes();
        commitment = RandaoService.randaoCommitment(secret, validator.getPubKey(), 4L);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void seedDependsOnlyOnFixedChainHistoryNotBoundaryBlockParentOrSkippedSlots() throws Exception {
        long top = 5L * spe - 1L;
        Block prefixTip = putPrefix(top, true, secret);
        // Extend two branches above the fixed reveal window.
        Block anchorA = extend(prefixTip, top + 1, 6L * spe, 101);
        Block anchorB = extend(prefixTip, top + 1, 6L * spe, 202);
        long slot = 6L * spe + 1L;
        byte[] seedA = RandaoService.seedForAncestry(anchorA, slot, spe, store);
        byte[] seedB = RandaoService.seedForAncestry(anchorB, slot, spe, store);
        assertArrayEquals(seedA, seedB,
                "changing the candidate/boundary block and its parent above the fixed window must not move the seed");
        assertArrayEquals(seedA, RandaoService.seedForAncestry(prefixTip, slot, spe, store),
                "the anchor at the exact end of the boundary epoch must select the same fixed seed");

        // Varying the anchor chainlength offset within the same chain epoch
        // (boundary offsets 0, 1 and 2) must not select another seed, on either
        // branch with a different boundary parent.
        for (long offset = 0; offset <= 2; offset++) {
            long anchorCl = (5L * spe - 1L) + 1L + offset;
            Block offsetA = store.get(findAt(anchorA, anchorCl).getHash());
            Block offsetB = store.get(findAt(anchorB, anchorCl).getHash());
            assertNotEquals(offsetA.getHash(), offsetB.getHash(),
                    "precondition: the two anchors differ at offset " + offset);
            assertArrayEquals(seedA, RandaoService.seedForAncestry(offsetA, slot, spe, store),
                    "boundary offset " + offset + " on branch A must use the fixed seed");
            assertArrayEquals(seedA, RandaoService.seedForAncestry(offsetB, slot, spe, store),
                    "boundary offset " + offset + " with a different boundary parent must use the fixed seed");
        }

        // Skipped slots within the epoch keep the fixed chain-axis seed.
        byte[] skipped = RandaoService.seedForAncestry(anchorA, slot + 5L, spe, store);
        assertArrayEquals(seedA, skipped, "skipped slots must not move the seed");

        // The last eligible reveal position (top = (B+1)*S - 1) is included.
        Block noRevealPrefix = putPrefix(top, false, secret);
        Block noRevealAnchor = extend(noRevealPrefix, top + 1, 6L * spe, 303);
        byte[] noRevealSeed = RandaoService.seedForAncestry(noRevealAnchor, slot, spe, store);
        assertFalse(java.util.Arrays.equals(seedA, noRevealSeed),
                "the reveal at chainlength (B+1)*S - 1 must be included in the seed");

        byte[] otherSecret = Sha256Hash.of("other-secret".getBytes(StandardCharsets.UTF_8)).getBytes();
        Block otherPrefix = putPrefix(top, true, otherSecret);
        Block otherAnchor = extend(otherPrefix, top + 1, 6L * spe, 404);
        byte[] otherSeed = RandaoService.seedForAncestry(otherAnchor, slot, spe, store);
        assertNotEquals(Sha256Hash.wrap(seedA), Sha256Hash.wrap(otherSeed),
                "a different reveal at the last eligible position changes the seed");
    }

    @Test
    public void noCommitmentFallbackIsInvariantAcrossOffsetsAndBoundaryParents() throws Exception {
        long top = 5L * spe - 1L;
        Block prefixTip = putPlainPrefix(top);
        Block anchorA = extend(prefixTip, top + 1, 6L * spe, 505);
        Block anchorB = extend(prefixTip, top + 1, 6L * spe, 606);
        long slot = 6L * spe + 1L;
        byte[] seed = RandaoService.seedForAncestry(anchorA, slot, spe, store);
        assertArrayEquals(seed, RandaoService.seedForAncestry(prefixTip, slot, spe, store),
                "the exact epoch-edge anchor must select the same no-commitment fallback seed");
        for (long offset = 0; offset <= 2; offset++) {
            long anchorCl = top + 1L + offset;
            Block offsetA = store.get(findAt(anchorA, anchorCl).getHash());
            Block offsetB = store.get(findAt(anchorB, anchorCl).getHash());
            assertNotEquals(offsetA.getHash(), offsetB.getHash(),
                    "precondition: the boundary parents differ at offset " + offset);
            assertArrayEquals(seed, RandaoService.seedForAncestry(offsetA, slot, spe, store),
                    "no-commitment fallback offset " + offset + " must be chain-fixed");
            assertArrayEquals(seed, RandaoService.seedForAncestry(offsetB, slot, spe, store),
                    "the boundary parent must not move the no-commitment fallback at offset " + offset);
            assertNotEquals(offsetA.getHash(), Sha256Hash.wrap(seed),
                    "the seed must never be the candidate block hash");
        }
    }

    private Block putPlainPrefix(long top) throws Exception {
        Block prev = genesis;
        for (long cl = 1; cl <= top; cl++) {
            Block b = beacon(prev, cl, new ArrayList<>(), (int) (cl + 7700));
            store.put(b);
            prev = b;
        }
        return prev;
    }

    private Block findAt(Block tip, long chainlength) throws Exception {
        Block cursor = tip;
        while (cursor != null && cursor.getHeight() != chainlength) {
            if (cursor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            RewardInfo ri = new RewardInfo().parseChecked(cursor.getTransactions().get(0).getData());
            cursor = store.get(ri.getPrevRewardHash());
        }
        return cursor;
    }

    private Block putPrefix(long top, boolean includeReveal, byte[] secretValue) throws Exception {
        byte[] commit = RandaoService.randaoCommitment(secretValue, validator.getPubKey(), 4L);
        Block prev = genesis;
        Sha256Hash boundary3 = genesis.getHash();
        Sha256Hash boundary4 = genesis.getHash();
        for (long cl = 1; cl <= top; cl++) {
            List<AttestationData> votes = new ArrayList<>();
            if (cl == 3L * spe) {
                boundary3 = prev.getHash();
            }
            if (cl == 4L * spe) {
                boundary4 = prev.getHash();
            }
            if (cl == 4L * spe - 1L) {
                votes.add(randaoVote(3, boundary3, commit, null));
            } else if (cl == top) {
                votes.add(randaoVote(4, boundary4, null, includeReveal ? secretValue : null));
            }
            Block b = beacon(prev, cl, votes, (int) (cl + 7000));
            if (cl == 3L * spe) {
                boundary3 = b.getHash();
            }
            if (cl == 4L * spe) {
                boundary4 = b.getHash();
            }
            store.put(b);
            prev = b;
        }
        return prev;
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
