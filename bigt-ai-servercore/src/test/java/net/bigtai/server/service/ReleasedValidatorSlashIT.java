package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.store.PostgreSQLFullBlockStore;

/** 2026-12-23 review item 1/7: released-validator slash is a branch-derived consumed no-op. */
public class ReleasedValidatorSlashIT {

    private static final String DB_A = "bigtangle_released_slash_a";
    private static final String DB_B = "bigtangle_released_slash_b";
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
    public void sameEvidenceConsumesIdenticallyOnANodeThatNeverHadTheStakeRow() throws Exception {
        PostgreSQLFullBlockStore storeA = openStore(DB_A);
        PostgreSQLFullBlockStore storeB = openStore(DB_B);

        Chain chain = buildChain();
        for (Block b : chain.blocks) {
            storeA.put(b);
            storeB.put(b);
            if (b.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                BranchFactTestSupport.materializeSummary(b, storeA);
                BranchFactTestSupport.materializeSummary(b, storeB);
            }
        }
        storeA.updateBlockEvaluationChainlength(chain.tip.getHash(), 5L * spe);
        storeB.updateBlockEvaluationChainlength(chain.tip.getHash(), 5L * spe);
        // Node A had the live row and withdrawal set; node B never had the row.
        StakeRecord live = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                offender.getPubKeyHash());
        live.setBlockHash(chain.stake.getHash());
        live.setActivatedEpoch(0L);
        live.setExiting(true);
        live.setWithdrawableEpoch(2L);
        storeA.saveStakeDeposit(live);
        storeB.saveStakeDeposit(genesisSeed(other));
        storeA.saveStakeDeposit(genesisSeed(other));
        storeA.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, chain.stake.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));
        storeB.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, chain.stake.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));

        assertTrue(StakeService.branchGenerationReleasedBefore(
                StakeService.branchGenerationAtOffence(offender.getPubKey(), spe - 1,
                        chain.tip.getHash(), storeA), chain.tip.getHash(), storeA));
        assertTrue(StakeService.branchGenerationReleasedBefore(
                StakeService.branchGenerationAtOffence(offender.getPubKey(), spe - 1,
                        chain.tip.getHash(), storeB), chain.tip.getHash(), storeB),
                "release reconstruction must not require the local stake row");

        StakeService serviceA = newStakeService();
        StakeService serviceB = newStakeService();
        Block slashing = chain.slashing;
        BlockWrap wrap = new BlockWrap(slashing,
                BlockEvaluation.buildInitial(slashing), params);
        long confirmationPosition = 4L * spe - 1L;
        PosTransitionService.applyConfirmed(serviceA, List.of(wrap), 4L, spe, 4L, chain.tip, storeA);
        PosTransitionService.applyConfirmed(serviceB, List.of(wrap), 4L, spe, 4L, chain.tip, storeB);

        assertNull(storeA.getStakeDeposit(offender.getPubKey()), "released bond consumes no stake");
        assertNull(storeB.getStakeDeposit(offender.getPubKey()));
        byte[] evidenceKey = net.bigtai.server.service.StakeService.SLASH_EVIDENCE_SERVICE.getBytes(StandardCharsets.UTF_8);
        java.util.Map<String, byte[]> evA = storeA.getPosStateByService(StakeService.SLASH_EVIDENCE_SERVICE);
        java.util.Map<String, byte[]> evB = storeB.getPosStateByService(StakeService.SLASH_EVIDENCE_SERVICE);
        assertEquals(evA.keySet(), evB.keySet(), "the consumed evidence facts must match");
        String progressKey = Utils.HEX.encode(chain.tip.getHash().getBytes()) + "|" + slashing.getHash();
        assertEquals(new String(storeA.getPosState("slashprogress", progressKey),
                StandardCharsets.UTF_8),
                new String(storeB.getPosState("slashprogress", progressKey),
                        StandardCharsets.UTF_8));
        assertEquals("0|0|true", new String(storeA.getPosState("slashprogress",
                progressKey), StandardCharsets.UTF_8));
        assertNull(storeA.getPosState("slashprogress", slashing.getHash().toString()),
                "no unscoped slash progress row");
        assertFalse(storeA.getPosStateByService("posslash").containsKey(
                Utils.HEX.encode(offender.getPubKey())), "no slash ledger row was written");
        assertFalse(storeB.getPosStateByService("posslash").containsKey(
                Utils.HEX.encode(offender.getPubKey())));
    }

    @Test
    public void reorgedNoOpSlashDeletesMintsLeftByAbandonedBranch() throws Exception {
        PostgreSQLFullBlockStore storeA = openStore(DB_A);
        PostgreSQLFullBlockStore storeB = openStore(DB_B);

        Chain chain = buildChain();
        for (Block b : chain.blocks) {
            storeA.put(b);
            storeB.put(b);
            if (b.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                BranchFactTestSupport.materializeSummary(b, storeA);
                BranchFactTestSupport.materializeSummary(b, storeB);
            }
        }
        storeA.updateBlockEvaluationChainlength(chain.tip.getHash(), 5L * spe);
        storeB.updateBlockEvaluationChainlength(chain.tip.getHash(), 5L * spe);
        StakeRecord live = new StakeRecord(offender.getPubKey(), StakeService.MIN_STAKE,
                offender.getPubKeyHash());
        live.setBlockHash(chain.stake.getHash());
        live.setActivatedEpoch(0L);
        live.setExiting(true);
        live.setWithdrawableEpoch(2L);
        storeA.saveStakeDeposit(live);
        storeB.saveStakeDeposit(genesisSeed(other));
        storeA.saveStakeDeposit(genesisSeed(other));
        storeA.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, chain.stake.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));
        storeB.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, chain.stake.getHash().toString(),
                "0".getBytes(StandardCharsets.UTF_8));

        // Node A previously confirmed an applied container on the abandoned
        // branch, minted refund/reporter rows, then unwound it (cancel marks
        // rows spent with ZERO_HASH and deletes the lock). Node B is fresh.
        StakeService serviceA = newStakeService();
        StakeService serviceB = newStakeService();
        Sha256Hash mintHash = serviceA.slashingMintTxHash(chain.slashing, storeA);
        assertEquals(mintHash, serviceB.slashingMintTxHash(chain.slashing, storeB),
                "precondition: both nodes derive the same synthetic mint hash");
        addStaleMint(storeA, chain.slashing, mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX, 1_000L);
        addStaleMint(storeA, chain.slashing, mintHash,
                2L, 100L);
        storeA.updateTransactionOutputSpent(chain.slashing.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX, true, Sha256Hash.ZERO_HASH);
        storeA.updateTransactionOutputSpent(chain.slashing.getHash(), mintHash,
                2L, true, Sha256Hash.ZERO_HASH);
        StakeRecord staleLock = new StakeRecord(mintHash.getBytes(), BigInteger.valueOf(1_000L),
                offender.getPubKeyHash());
        staleLock.setBlockHash(chain.slashing.getHash());
        staleLock.setTxHash(mintHash);
        staleLock.setActivatedEpoch(-1L);
        staleLock.setRefundLock(true);
        staleLock.setSlashed(true);
        staleLock.setWithdrawableEpoch(-1L);
        storeA.saveStakeDeposit(staleLock);

        BlockWrap wrap = new BlockWrap(chain.slashing,
                BlockEvaluation.buildInitial(chain.slashing), params);
        PosTransitionService.applyConfirmed(serviceA, List.of(wrap), 4L, spe, 4L, chain.tip, storeA);
        PosTransitionService.applyConfirmed(serviceB, List.of(wrap), 4L, spe, 4L, chain.tip, storeB);

        for (PostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            assertNull(store.getTransactionOutput(chain.slashing.getHash(), mintHash,
                    StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                    "no stale refund row may survive the winning no-op branch");
            assertNull(store.getTransactionOutput(chain.slashing.getHash(), mintHash,
                    2L),
                    "no stale reporter row may survive the winning no-op branch");
            assertNull(store.getStakeDeposit(mintHash.getBytes()),
                    "no stale refund lock may survive the winning no-op branch");
            assertEquals(0L, outputRowCount(store, chain.slashing.getHash()),
                    "reorged node must hold exactly the empty output set of a fresh replay");
        }
    }

    private void addStaleMint(PostgreSQLFullBlockStore store, Block slashing, Sha256Hash mintHash,
            long index, long value) throws Exception {
        Address address = Address.fromHash160(params, offender.getPubKeyHash());
        Script script = ScriptBuilder.createOutputScript(address);
        UTXO utxo = new UTXO();
        utxo.setHash(mintHash);
        utxo.setIndex(index);
        utxo.setValue(new Coin(BigInteger.valueOf(value), NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setScript(script);
        utxo.setAddress(address.toBase58());
        utxo.setBlockHash(slashing.getHash());
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        utxo.setCoinbase(true);
        store.addUnspentTransactionOutput(List.of(utxo));
    }

    private long outputRowCount(PostgreSQLFullBlockStore store, Sha256Hash blockHash) throws Exception {
        try (java.sql.PreparedStatement ps = store.getConnection().prepareStatement(
                "select count(*) from outputs where blockhash = ?")) {
            ps.setBytes(1, blockHash.getBytes());
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private StakeRecord genesisSeed(PQKey key) {
        StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, key.getPubKeyHash());
        r.setActivatedEpoch(0L);
        return r;
    }

    private StakeService newStakeService() throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private static final class Chain {
        final List<Block> blocks = new ArrayList<>();
        Block stake;
        Block tip;
        Block slashing;
    }

    private Chain buildChain() throws Exception {
        Chain chain = new Chain();
        chain.blocks.add(genesis);
        chain.stake = stakeBlock(genesis, offender);
        chain.blocks.add(chain.stake);

        Block b1 = beacon(genesis, 1, spe,
                Set.of(chain.stake.getHash()), Collections.emptyList(), 11);
        chain.blocks.add(b1);
        Sha256Hash boundary1 = b1.getHash();

        // Exit confirmed at b2 (chainlength 2*S -> exit epoch 1 -> withdrawable 2).
        Block exit = exitBlock(genesis, offender);
        chain.blocks.add(exit);
        List<AttestationData> votes1 = votesForEpoch(1, genesis.getHash(), boundary1, 21);
        Block b2 = beacon(b1, 2, 2L * spe, Set.of(exit.getHash()), votes1, 12);
        chain.blocks.add(b2);
        Sha256Hash boundary2 = b2.getHash();

        List<AttestationData> votes2 = votesForEpoch(2, boundary1, boundary2, 22);
        Block b3 = beacon(b2, 3, 3L * spe, Set.of(), votes2, 13);
        chain.blocks.add(b3);
        Sha256Hash boundary3 = b3.getHash();

        List<AttestationData> votes3 = votesForEpoch(3, boundary2, boundary3, 23);
        Block b4 = beacon(b3, 4, 4L * spe, Set.of(), votes3, 14);
        chain.blocks.add(b4);
        // The confirming beacon is a child of b4: release finsality (epoch 2)
        // is established by votes in b4, i.e. BEFORE the candidate beacon under
        // the parent-state branch view.
        Block b5 = beacon(b4, 5, 5L * spe, Set.of(), Collections.emptyList(), 15);
        chain.blocks.add(b5);
        chain.tip = b5;

        AttestationData a1 = vote(offender, 1, b1.getHash(), genesis.getHash(),
                Sha256Hash.of("head-a".getBytes()), 101);
        AttestationData a2 = vote(offender, 1, b1.getHash(), genesis.getHash(),
                Sha256Hash.of("head-b".getBytes()), 101);
        chain.slashing = slashingBlock(b5, 20, a1, a2);
        chain.blocks.add(chain.slashing);
        return chain;
    }

    private List<AttestationData> votesForEpoch(long targetEpoch, Sha256Hash source, Sha256Hash target,
            int salt) {
        List<AttestationData> out = new ArrayList<>();
        for (PQKey key : List.of(offender, other)) {
            AttestationData a = vote(key, targetEpoch, target, source,
                    Sha256Hash.of(("head-" + targetEpoch + "-" + salt).getBytes()), salt);
            out.add(a);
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
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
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

    private Block exitBlock(Block parent, PQKey key) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(key.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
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
