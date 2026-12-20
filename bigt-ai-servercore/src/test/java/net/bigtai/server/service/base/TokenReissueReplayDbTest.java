package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import com.fasterxml.jackson.databind.ObjectMapper;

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
import net.bigtai.core.Utils;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-20 review item 5: an issuance is unique per {@code (tokenid, index)}.
 * The 2026-12-19 rule covered index 0 only; for index &gt; 0 the spent check
 * lived only in the proposer's conflict routines, so a dishonest proposer could
 * wrap the signed reissue in a new block and every verifier accepted it,
 * minting the amount again and bypassing {@code tokenstop} / the multisig.
 *
 * <p>Database-backed: the confirmed issuer is a real {@code tokens} row and a
 * real stored block, so the check reads the same store the verifier reads.
 */
public class TokenReissueReplayDbTest {

    private static final String DB = "bigtangle_token_replay_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private NetworkParameters params;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aConfirmedReissueCannotBeWrappedIntoAnotherBlock() throws Exception {
        String tokenHex = "ab12cd34";
        byte[] tokenId = Utils.HEX.decode(tokenHex);
        BigInteger amount = BigInteger.valueOf(1_000);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);

        Block issuer = tokenCreationBlock(genesis, tokenHex, amount, 0);
        store.put(issuer);
        // The issuer carries the confirmed (tokenid, index 1) row. The
        // convenience insertToken(hash, token) hardcodes confirmed=false, so the
        // full form is used here (the confirmed row is what the rule reads).
        store.insertToken(issuer.getHash(), true, tokenHex, 1L, amount, "ReplayToken", null, null,
                1, TokenType.token.ordinal(), false, issuer.getHash(), null, false, null, null, 0,
                "domain-prev");
        // The issuer is confirmed on this branch by a beacon. A reissue that
        // shares the confirmed issuer's parent ancestry therefore conflicts
        // with it; the uniqueness check reads the branch, not just the local row.
        long chainlength = 2L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, chainlength, Set.of(issuer.getHash()));
        store.put(parent);
        store.updateBlockEvaluationChainlength(parent.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(parent.getHash(), false);
        store.insertReward(parent.getHash(), genesis.getHash(), chainlength);
        store.updateRewardConfirmed(parent.getHash(), false);
        net.bigtai.server.service.BranchFactTestSupport.recordConfirmed(parent,
                List.of(issuer), store);

        // R': a DIFFERENT block carrying the same signed issuance data.
        Block replay = tokenCreationBlock(parent, tokenHex, amount, 1);

        org.junit.jupiter.api.Assertions.assertNotNull(
                store.getTokenIssuingConfirmedBlock(tokenHex, 1L),
                "precondition: the confirmed (tokenid, index) row resolves to the issuer block");

        ServiceBaseCheck check = new ServiceBaseCheck(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper());

        InvalidTransactionDataException rejected = assertThrows(InvalidTransactionDataException.class,
                () -> check.checkFullTokenSolidity(replay, 0, true, store));
        assertTrue(rejected.getMessage().contains("already confirmed"),
                "the rejection must be the reissue-uniqueness rule, not an unrelated check: "
                        + rejected.getMessage());

        assertEquals(net.bigtai.server.data.SolidityState.State.Invalid,
                check.checkFullTokenSolidity(replay, 0, false, store).getState(),
                "the non-throwing verifier path must also fail the replay");

        // A replay block can pick an OLDER DAG parent that predates the issuer's
        // confirmation (here the genesis) and still be validated while the
        // confirming beacon settles on the parent branch. Reference validation
        // must anchor uniqueness at that confirming branch, not at the
        // candidate's submitter-chosen parent.
        Block replayOldParent = tokenCreationBlock(genesis, tokenHex, amount, 2);
        ServiceBaseCheck anchored = new ServiceBaseCheck(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper())
                .withReferenceSlashAnchor(parent.getHash());
        InvalidTransactionDataException anchoredRejected = assertThrows(
                InvalidTransactionDataException.class,
                () -> anchored.checkFullTokenSolidity(replayOldParent, 0, true, store),
                "an old-parent replay must be rejected when anchored at the confirming branch");
        assertTrue(anchoredRejected.getMessage().contains("already confirmed"),
                "the rejection must be the reissue-uniqueness rule, not an unrelated check: "
                        + anchoredRejected.getMessage());
        assertEquals(net.bigtai.server.data.SolidityState.State.Invalid,
                anchored.checkFullTokenSolidity(replayOldParent, 0, false, store).getState(),
                "the non-throwing anchored path must also fail the old-parent replay");
    }

    /**
     * Critical: two wrappers of one token issuance in the SAME beacon must not
     * both be accepted. Reference evaluation sees pre-beacon confirmed state,
     * so without an intra-beacon identity conflict the second block passes and
     * both outputs become confirmed, minting the issued amount twice.
     */
    @Test
    public void twoIssuancesForTheSameIdentityInOneBeaconCannotBothBeAccepted() throws Exception {
        String tokenHex = "ab12cd34";
        BigInteger amount = BigInteger.valueOf(1_000);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Block first = tokenCreationBlock(genesis, tokenHex, amount, 0);
        Block second = tokenCreationBlock(genesis, tokenHex, amount, 1);
        store.put(first);
        store.put(second);

        ServiceBaseCheck check = new ServiceBaseCheck(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_TOKEN_CREATION,
                new TokenCreationHandler());

        ReferenceVerdicts.Result result = ReferenceVerdicts.evaluate(4L,
                List.of(first.getHash(), second.getHash()), store, check);

        assertEquals(1, result.accepted().size(),
                "only one issuance for the same (tokenid, index) may be accepted in a beacon");
        assertEquals(1, result.vetoed().size(),
                "the duplicate issuance wrapper must be vetoed deterministically");
        assertEquals(first.getHash(), result.accepted().iterator().next(),
                "the deterministic lower-height/hash wrapper wins");
    }

    private Token tokenForReplay(String tokenHex, BigInteger amount, Sha256Hash prevBlock, boolean confirmed) {
        Token token = new Token();
        token.setTokenid(tokenHex);
        token.setTokenindex(1);
        token.setTokenname("ReplayToken");
        token.setAmount(amount);
        token.setSignnumber(1);
        token.setTokentype(TokenType.token.ordinal());
        token.setPrevblockhash(prevBlock);
        token.setDomainNameBlockHash("domain-prev");
        token.setConfirmed(confirmed);
        return token;
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> refs) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new net.bigtai.core.RewardInfo(parent.getHash(), new HashSet<>(refs), chainlength)
                .toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block tokenCreationBlock(Block parent, String tokenHex, BigInteger amount, long timeOffset)
            throws Exception {
        byte[] tokenId = Utils.HEX.decode(tokenHex);
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);
        block.setTime(block.getTimeSeconds() + timeOffset);

        TokenInfo info = new TokenInfo();
        info.setToken(tokenForReplay(tokenHex, amount,
                Sha256Hash.of(("prev-" + timeOffset).getBytes()), true));
        info.setMultiSignAddresses(new ArrayList<>());

        Transaction tx = new Transaction(params);
        TransactionOutPoint outpoint = TransactionOutPoint.fromTransactionOutPoint4(params, -1,
                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH);
        tx.addInput(TransactionInput.fromOutpoint4(params, null, new byte[0], outpoint));
        tx.addOutput(new net.bigtai.core.TransactionOutput(params, tx,
                new Coin(amount, tokenId), new byte[] { 1, 2, 3 }));
        tx.setData(info.toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
