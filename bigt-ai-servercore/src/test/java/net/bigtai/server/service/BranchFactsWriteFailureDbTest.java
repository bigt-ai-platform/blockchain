package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Admission-time EXIT nonce and TOKEN issuance facts are consensus-critical:
 * their absence lets a fold-only node accept a replay that peers reject. A
 * transient store failure while writing those facts must surface as retryable
 * state instead of silently storing an unindexed block, and the confirmation
 * path must repair the branch evidence for an accepted block.
 */
public class BranchFactsWriteFailureDbTest {

    private static final String DB_X = "bigtangle_brfact_fail_x";
    private static final String DB_Y = "bigtangle_brfact_fail_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private FailingStore storeY;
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
        CasperService.useAttestationPolicy(params);
        genesis = UtilGeneseBlock.createGenesis(params);
        storeX = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new FailingStore(params, DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            bootstrap(target);
        }
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] { storeX, storeY }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    @Test
    public void failedExitNonceFactWriteDefersAndConfirmationRepairsBothNodes() throws Exception {
        long chainlength = 2L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, genesis.getHash(), chainlength, Set.of(), 1);
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            putStored(target, parent, chainlength, false);
            target.insertReward(parent.getHash(), genesis.getHash(), chainlength);
            target.updateRewardConfirmed(parent.getHash(), false);
        }
        PQKey key = PQKey.createNew();
        String pubkeyHex = Utils.HEX.encode(key.getPubKey());
        long nonce = 42L;
        Block exit = exitBlock(parent, pubkeyHex, nonce, "branch-exit");
        storeX.put(exit);
        storeX.updateBlockEvaluationChainlength(exit.getHash(), chainlength);

        storeY.failNextSavePosState = true;
        assertThrows(TransientCheckException.class, () -> storeY.put(exit),
                "a failed EXIT nonce fact write must defer admission, not succeed");
        assertFalse(storeY.failNextSavePosState, "the first write must have been the failed one");
        assertNull(BranchFacts.readExitNonceFact(exit.getHash(), storeY),
                "precondition: the failed admission left the nonce fact missing on Y");
        assertTrue(BranchFacts.exitNonceCandidates(pubkeyHex, nonce, storeY).isEmpty(),
                "precondition: the failed admission left the nonce index empty on Y");
        storeY.updateBlockEvaluationChainlength(exit.getHash(), chainlength);

        Block confirm = beacon(parent, parent.getHash(), 3L * params.getSlotsPerEpoch(),
                Set.of(exit.getHash()), 2);
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            putStored(target, confirm, 3L * params.getSlotsPerEpoch(), false);
            target.insertReward(confirm.getHash(), parent.getHash(), 3L * params.getSlotsPerEpoch());
            target.updateRewardConfirmed(confirm.getHash(), false);
            BranchFactTestSupport.recordConfirmed(confirm, List.of(exit), target);
        }
        assertNotNull(BranchFacts.readExitNonceFact(exit.getHash(), storeY),
                "confirmation must repair the missing EXIT nonce fact");
        assertFalse(BranchFacts.exitNonceCandidates(pubkeyHex, nonce, storeY).isEmpty(),
                "confirmation must repair the missing EXIT nonce index");

        Block replay = exitBlock(confirm, pubkeyHex, nonce, "branch-exit-replay");
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            assertTrue(StakeService.exitNonceUsedOnBranch(replay, pubkeyHex, nonce, target),
                    "both nodes must reject the same-nonce replay after confirmation");
        }
    }

    @Test
    public void failedTokenIssuanceFactWriteDefersAndConfirmationRepairsBothNodes() throws Exception {
        long chainlength = 4L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, genesis.getHash(), chainlength, Set.of(), 3);
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            putStored(target, parent, chainlength, false);
            target.insertReward(parent.getHash(), genesis.getHash(), chainlength);
            target.updateRewardConfirmed(parent.getHash(), false);
        }
        String tokenId = "cafe0001";
        Block issuer = tokenCreationBlock(parent, tokenId, 0L, "example", true,
                "domain-pred", "branch-domain-issuer");
        storeX.put(issuer);
        storeX.updateBlockEvaluationChainlength(issuer.getHash(), chainlength);

        storeY.failNextSavePosState = true;
        assertThrows(TransientCheckException.class, () -> storeY.put(issuer),
                "a failed token issuance fact write must defer admission, not succeed");
        assertFalse(storeY.failNextSavePosState, "the first write must have been the failed one");
        assertNull(BranchFacts.readTokenIssuanceFact(issuer.getHash(), storeY),
                "precondition: the failed admission left the issuance fact missing on Y");
        assertTrue(BranchFacts.tokenIssuanceCandidates(tokenId, 0L, false, null, null, storeY)
                .isEmpty(), "precondition: the failed admission left the token index empty on Y");
        storeY.updateBlockEvaluationChainlength(issuer.getHash(), chainlength);

        Block confirm = beacon(parent, parent.getHash(), 5L * params.getSlotsPerEpoch(),
                Set.of(issuer.getHash()), 4);
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            putStored(target, confirm, 5L * params.getSlotsPerEpoch(), false);
            target.insertReward(confirm.getHash(), parent.getHash(), 5L * params.getSlotsPerEpoch());
            target.updateRewardConfirmed(confirm.getHash(), false);
            BranchFactTestSupport.recordConfirmed(confirm, List.of(issuer), target);
        }
        assertNotNull(BranchFacts.readTokenIssuanceFact(issuer.getHash(), storeY),
                "confirmation must repair the missing token issuance fact");
        assertFalse(BranchFacts.tokenIssuanceCandidates(tokenId, 0L, false, null, null, storeY)
                .isEmpty(), "confirmation must repair the missing token identity index");

        Block tokenReplay = tokenCreationBlock(confirm, tokenId, 0L, "different-name", true,
                "different-pred", "branch-domain-token-replay");
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            assertTrue(ServiceBaseCheck.tokenIssuanceReplay(tokenReplay, target, tokenId, 0L),
                    "both nodes must reject the (tokenid, index) replay after confirmation");
        }
        Block domainReplay = tokenCreationBlock(confirm, "cafe0002", 0L, "example", true,
                "domain-pred", "branch-domain-identity-replay");
        for (PostgreSQLFullBlockStore target : List.of(storeX, storeY)) {
            assertTrue(ServiceBaseCheck.domainIssuanceReplay(domainReplay, target, "example",
                    "domain-pred", 0L),
                    "both nodes must reject the domain identity replay after confirmation");
        }
    }

    // ---- fixtures -----------------------------------------------------------

    private void bootstrap(PostgreSQLFullBlockStore target) throws Exception {
        target.put(genesis);
        target.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        target.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        target.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        target.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        target.updateRewardConfirmed(genesis.getHash(), true);
    }

    private void putStored(PostgreSQLFullBlockStore target, Block block, long chainlength,
            boolean confirmed) throws Exception {
        target.put(block);
        target.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        target.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        target.updateBlockEvaluationSolid(block.getHash(), 0L);
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            Set<Sha256Hash> refs, int salt) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(block.getTimeSeconds() + salt * 1000L);
        Transaction tx = new Transaction(params);
        tx.setData(new net.bigtai.core.RewardInfo(prevReward,
                new java.util.HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block exitBlock(Block parent, String pubkeyHex, long nonce, String tag) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(parent.getHeight() + 1L);
        block.setTime(block.getTimeSeconds() + Math.abs(tag.hashCode() % 1000));
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("pubkey", pubkeyHex);
        data.put("nonce", nonce);
        data.put("signature", Utils.HEX.encode(Sha256Hash.of(tag.getBytes(StandardCharsets.UTF_8))
                .getBytes()));
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block tokenCreationBlock(Block parent, String tokenHex, long index, String name,
            boolean domain, String domainPred, String tag) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);
        block.setHeight(parent.getHeight() + 1L);
        block.setTime(block.getTimeSeconds() + Math.abs(tag.hashCode() % 1000) + 1L);
        Token token = new Token();
        token.setTokenid(tokenHex);
        token.setTokenindex(index);
        token.setTokenname(name);
        token.setAmount(BigInteger.valueOf(1_000));
        token.setSignnumber(1);
        token.setTokentype(domain ? TokenType.domainname.ordinal() : TokenType.token.ordinal());
        token.setPrevblockhash(Sha256Hash.of(("prev-" + tag).getBytes(StandardCharsets.UTF_8)));
        token.setDomainNameBlockHash(domainPred);
        token.setConfirmed(true);
        if (domain) {
            token.setDomainName(name);
        }
        TokenInfo info = new TokenInfo();
        info.setToken(token);
        info.setMultiSignAddresses(new ArrayList<>());
        Transaction tx = new Transaction(params);
        TransactionOutPoint outpoint = TransactionOutPoint.fromTransactionOutPoint4(params, -1,
                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH);
        tx.addInput(TransactionInput.fromOutpoint4(params, null, new byte[0], outpoint));
        tx.addOutput(new TransactionOutput(params, tx,
                new Coin(BigInteger.valueOf(1_000), Utils.HEX.decode(tokenHex)),
                new byte[] { 1, 2, 3 }));
        tx.setData(info.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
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

    private static final class FailingStore extends PostgreSQLFullBlockStore {
        boolean failNextSavePosState;

        FailingStore(NetworkParameters params, Connection connection) {
            super(params, connection);
        }

        @Override
        public void savePosState(String service, String key, byte[] value) throws BlockStoreException {
            if (failNextSavePosState) {
                failNextSavePosState = false;
                throw new BlockStoreException("injected first savePosState failure for " + service);
            }
            super.savePosState(service, key, value);
        }
    }
}
