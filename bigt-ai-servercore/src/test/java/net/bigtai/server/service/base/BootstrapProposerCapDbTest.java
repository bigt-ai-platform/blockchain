package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.math.BigInteger;
import java.nio.ByteBuffer;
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

import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F-1 (2026-12-23 review), updated by F2 (2026-12-25 review): the eligible
 * validator set is now capped at {@link net.bigtai.core.StakeWeights#MAX_ACTIVE_VALIDATORS}
 * (1,024) in the shared derivation. Bootstrap proposer verification must use that
 * exact capped set, not a different smaller truncation: the proposer elected at
 * the last sorted index of the capped set must authenticate even when many
 * more deposits exist on chain.
 */
public class BootstrapProposerCapDbTest {

    private static final String DB = "bigtangle_bootstrap_proposer_cap";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final int VALIDATORS = 1025;

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;
    private String savedSeedProperty;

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
            return;
        }
        savedSeedProperty = System.getProperty(GenesisValidatorSeeds.PROPERTY);
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        params = new TestParams();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 0L);
    }

    @AfterEach
    public void tearDown() {
        if (savedSeedProperty == null) {
            System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        } else {
            System.setProperty(GenesisValidatorSeeds.PROPERTY, savedSeedProperty);
        }
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void beaconSignedByTheLastSortedElectedValidatorIsAcceptedBeyondTheCap() throws Exception {
        List<PQKey> keys = new ArrayList<>(VALIDATORS);
        for (int i = 0; i < VALIDATORS; i++) {
            byte[] seed = new byte[32];
            ByteBuffer.wrap(seed).putInt(i + 1);
            PQKey key = PQKey.fromMLDSA(seed);
            keys.add(key);
            StakeRecord deposit = new StakeRecord(key.getPubKey(),
                    net.bigtai.server.service.StakeService.MIN_STAKE, key.getPubKeyHash());
            deposit.setBlockHash(null);
            deposit.setActivatedEpoch(0L);
            store.saveStakeDeposit(deposit);
        }
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(0L, genesis.getHash());
        assertEquals(net.bigtai.core.StakeWeights.MAX_ACTIVE_VALIDATORS, active.size(),
                "F2: the shared derivation caps the active set at the consensus maximum despite 1025 deposits");
        StakeRecord last = active.get(active.size() - 1);
        PQKey signer = keys.stream()
                .filter(k -> Utils.HEX.encode(k.getPubKey()).equals(Utils.HEX.encode(last.getPubkey())))
                .findFirst().orElseThrow();

        long spe = params.getSlotsPerEpoch();
        long slot = -1L;
        for (long candidateSlot = 2L * spe; candidateSlot < 200_000L; candidateSlot++) {
            byte[] mix = RandaoService.seedForAncestry(genesis, candidateSlot, spe, store);
            long idx = SlotService.selectProposerForSlot(candidateSlot, active, mix);
            if (idx == active.size() - 1) {
                slot = candidateSlot;
                break;
            }
        }
        assertTrue(slot > 0, "fixture must find a slot electing the last sorted validator");

        Block beacon = signedBeacon(slot, signer);
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        assertTrue(check.verifyProposerSignature(beacon, store),
                "the chain-elected proposer after sorted index 1024 must authenticate in bootstrap");
        assertTrue(check.verifyBeaconSlotData(beacon, store),
                "the full beacon SlotData verifier must accept the same elected beacon");
    }

    private Block signedBeacon(long slot, PQKey signer) throws Exception {
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(1);
        block.setTime(genesis.getTimeSeconds() + 30);
        RewardInfo ri = new RewardInfo(genesis.getHash(), new HashSet<>(), 1L);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        block.addTransaction(rewardTx);

        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, genesis.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        sd.setProposerSignature(new byte[0]);
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();

        sd.setProposerReveal(RandaoService.bootstrapProposerReveal(signer.getPubKey(), slot));
        sd.setProposerSignature(signer.sign(BeaconCommitment.compute(block, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }
}
