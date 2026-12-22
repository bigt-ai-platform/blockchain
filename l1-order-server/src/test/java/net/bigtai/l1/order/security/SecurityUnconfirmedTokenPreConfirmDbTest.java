package net.bigtai.l1.order.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.KeyValue;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.PQKey;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityActionType;
import net.bigtai.core.SecurityMerkle;
import net.bigtai.core.SecurityProfile;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.ConsensusConfirmTestSupport;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * C-1 (2026-12-23 re-review): a security action/claim pre-confirm must not
 * authorize against a token issuance that is merely stored/gossiped locally but
 * never confirmed. Node A holds an unconfirmed token row for the token id; node
 * B holds no token row at all. The same action beacon must receive the same
 * verdict on both nodes, and an unconfirmed token must never authorize it.
 */
public class SecurityUnconfirmedTokenPreConfirmDbTest {

    private static final String DB_X = "bigtangle_sec_unconf_token_x";
    private static final String DB_Y = "bigtangle_sec_unconf_token_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private OrderPostgreSQLFullBlockStore storeX;
    private OrderPostgreSQLFullBlockStore storeY;
    private ServiceBaseCheck checkX;
    private ServiceBaseCheck checkY;
    private Block genesis;
    private Block actionBlock;
    private String tokenid;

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
        storeX = new OrderPostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_X, USER, PASSWORD));
        storeY = new OrderPostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_Y, USER, PASSWORD));
        storeX.create();
        storeY.create();
        checkX = newChecker();
        checkY = newChecker();

        genesis = UtilGeneseBlock.createGenesis(params);
        for (OrderPostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(genesis);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
        }
        buildAction();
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
    public void unconfirmedTokenRowCannotAuthorizeASecurityActionOnOneNodeOnly() throws Exception {
        ReferenceVerdicts.Result verdictX = ReferenceVerdicts.evaluate(20L,
                List.of(actionBlock.getHash()), storeX, checkX, genesis.getHash(), genesis.getHash());
        ReferenceVerdicts.Result verdictY = ReferenceVerdicts.evaluate(20L,
                List.of(actionBlock.getHash()), storeY, checkY, genesis.getHash(), genesis.getHash());

        assertEquals(verdictY.accepted(), verdictX.accepted(),
                "two nodes must reach the same verdict for the same action beacon");
        assertEquals(verdictY.vetoed(), verdictX.vetoed(),
                "two nodes must veto the same action reference");
        assertFalse(verdictX.isAccepted(actionBlock.getHash()),
                "an unconfirmed token issuance saved on node A must not authorize the action");
        assertFalse(verdictY.isAccepted(actionBlock.getHash()),
                "node B without the token row must reject the action as well");
        assertTrue(verdictX.isVetoed(actionBlock.getHash()));
        assertTrue(verdictY.isVetoed(actionBlock.getHash()));

        // The confirmation-mode shared verdict sees the same input and must
        // agree; the proposal path must never select a vetoed action.
        ReferenceVerdicts.Result confirmX = net.bigtai.server.service.base.SettlementReferences
                .resolveForBeacon(Set.of(actionBlock.getHash()), false, 20L, genesis.getHash(),
                        storeX, checkX, null).verdict();
        ReferenceVerdicts.Result confirmY = net.bigtai.server.service.base.SettlementReferences
                .resolveForBeacon(Set.of(actionBlock.getHash()), false, 20L, genesis.getHash(),
                        storeY, checkY, null).verdict();
        assertEquals(confirmY.vetoed(), confirmX.vetoed(),
                "confirmation verdicts must agree across nodes with different local token rows");
        assertTrue(confirmX.isVetoed(actionBlock.getHash()));
        assertNull(SecurityActionSupport.latestToken(storeX, tokenid),
                "the consensus token lookup must ignore an unconfirmed local issuance");
        assertNull(SecurityActionSupport.latestToken(storeY, tokenid));
        assertNotNull(SecurityActionSupport.latestTokenForSnapshot(storeX, tokenid),
                "the explicit non-consensus snapshot helper still sees the stored issuance");

        // Real confirmation path: the beacon names the unconfirmed-token
        // action, so both nodes' ServiceVerifyReward must record the same
        // rejecting branch outcome and never confirm the action.
        Block actionBeacon = Block.createBlock(params, genesis, genesis);
        actionBeacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        actionBeacon.setHeight(1L);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(new net.bigtai.core.RewardInfo(genesis.getHash(),
                new java.util.HashSet<>(List.of(actionBlock.getHash())), 1L).toByteArray());
        actionBeacon.addTransaction(rewardTx);
        actionBeacon.invalidateTransactionHashes();
        String summaryKey = "sum|" + Utils.HEX.encode(actionBeacon.getHash().getBytes());
        for (OrderPostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(actionBeacon);
            ServiceVerifyReward verifier = ConsensusConfirmTestSupport.confirmVerifier(params, store);
            verifier.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_ACTION,
                    new SecurityActionHandler());
            verifier.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_CLAIM,
                    new SecurityClaimHandler());
            verifier.verifyRewardChainConfirmReferenced(actionBeacon, store);
            assertFalse(store.getBlockEvaluationsByhashs(actionBlock.getHash()).isConfirmed(),
                    "an unconfirmed token must not authorize confirmation of the action");
            byte[] summary = store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey);
            assertNotNull(summary, "confirmation must record the branch summary");
            assertTrue(new String(summary, StandardCharsets.UTF_8)
                            .contains("L|" + actionBlock.getHash()),
                    "the action must be recorded as vetoed on the branch");
        }
        assertEquals(new String(storeY.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                        StandardCharsets.UTF_8),
                new String(storeX.getPosState(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                        StandardCharsets.UTF_8),
                "both nodes must record the same branch outcome for the action");

        net.bigtai.server.service.base.SettlementReferences.BeaconSettlement proposal =
                net.bigtai.server.service.base.SettlementReferences.resolveForProposal(
                        Set.of(actionBlock.getHash()), false, 20L, genesis.getHash(),
                        storeX, checkX, null);
        assertFalse(proposal.selectedReferences().contains(actionBlock.getHash()),
                "a proposer must not select an action whose token is unconfirmed");
    }

    private ServiceBaseCheck newChecker() {
        ServiceBaseCheck check = new ServiceBaseCheck(new ServerConfiguration(), params, null, Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_ACTION, new SecurityActionHandler());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_CLAIM, new SecurityClaimHandler());
        return check;
    }

    private void buildAction() throws Exception {
        PQKey issuer = PQKey.createNew();
        Sha256Hash tokenBlockHash = Sha256Hash.of("unconfirmed-equity-token".getBytes(StandardCharsets.UTF_8));
        tokenid = Utils.HEX.encode(issuer.getPubKey());

        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(SecurityProfile.ASSET_CLASS_KEY);
        kv.setValue(SecurityProfile.EQUITY);
        values.addKeyvalue(kv);
        // Node A: the token issuance was saved/gossiped but never confirmed.
        storeX.insertToken(tokenBlockHash, false, tokenid, 0L, BigInteger.valueOf(1_000_000),
                "ACME", null, null, 1, TokenType.token.ordinal(), false, Sha256Hash.ZERO_HASH,
                values.toByteArray(), false, null, null, 0, "domain-prev");
        MultiSignAddress multiSign = new MultiSignAddress(tokenid, "",
                Utils.HEX.encode(issuer.getPubKey()));
        multiSign.setBlockhash(tokenBlockHash);
        storeX.insertMultiSignAddress(multiSign);
        // Node B deliberately has no token row or signer row.

        SecurityActionInfo action = new SecurityActionInfo();
        action.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        action.setAssetClass(SecurityProfile.EQUITY);
        action.setTokenId(tokenid);
        action.setSequence(1);
        action.setRecordChainlength(10);
        action.setExChainlength(9);
        action.setPayChainlength(11);
        action.setTermsHash("terms");
        action.setLegalDocHash("legal");
        action.setPayoutTokenId(tokenid);
        action.setPayoutPool(BigInteger.valueOf(100));
        action.setAmountPerUnit(BigInteger.ONE);
        action.setEntitlementTotal(BigInteger.valueOf(100));
        action.setEntitlementRoot(Utils.HEX.encode(
                SecurityMerkle.leafHash("placeholder", "addr", BigInteger.TEN).getBytes()));

        actionBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_SECURITY_ACTION.name(), 1_700_000_300L, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityActionInfo.DATA_CLASS_NAME);
        tx.setData(action.toByteArray());
        SignatureBundle signature = issuer.sign(SecurityActionInfo.signingHash(params.getChainId(), action));
        MultiSignBy by = new MultiSignBy();
        by.setTokenid(action.getTokenId());
        by.setAddress(issuer.toAddress(params).toBase58());
        by.setPublickey(Utils.HEX.encode(issuer.getPubKey()));
        by.setSignature(Utils.HEX.encode(signature.serialize()));
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(MultiSignByRequest.create(List.of(by))));
        actionBlock.addTransaction(tx);
        actionBlock.invalidateTransactionHashes();
        for (OrderPostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(actionBlock);
        }
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            throw new IllegalStateException("unreachable");
        }
    }
}
