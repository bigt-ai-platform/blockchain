package net.bigtai.l1.order.security;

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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.KeyValue;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityActionType;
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
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * 2026-12-22 review R-7: the consensus token lookup for security actions and
 * claims must be branch-derived. A raw store that carries only the node-local
 * {@code Token.confirmed} flag must not authorize an action, and a token
 * confirmed on the branch must authorize even when that local flag is clear.
 */
public class SecurityTokenBranchConfirmationDbTest {

    private static final String DB = "bigtangle_security_token_branch";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private OrderPostgreSQLFullBlockStore store;
    private ServiceBaseCheck check;
    private Block genesis;
    private int seq;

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
        params = new TestParams();
        store = new OrderPostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        check = new ServiceBaseCheck(new ServerConfiguration(), params, null, Json.jsonmapper());
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void aStaleLocalConfirmedTokenCannotAuthorizeAnAction() throws Exception {
        Fixture f = fixture(true, false);

        assertNull(SecurityActionSupport.latestToken(store, f.tokenid),
                "a raw store's node-local Token.confirmed flag must not be a consensus authorization");
        assertFalse(new SecurityActionHandler().checkPreConfirm(
                        context(f.actionBlock, store, genesis.getHash())),
                "a locally confirmed token that is not branch-confirmed cannot authorize an action");
    }

    @Test
    public void aBranchConfirmedTokenAuthorizesEvenWhenTheLocalFlagIsClear() throws Exception {
        Fixture f = fixture(false, true);

        BlockStoreInterface branchScoped = ReferenceVerdicts.branchView(store, 20L,
                f.parentBeacon.getHash(), check);
        assertNotNull(SecurityActionSupport.latestToken(branchScoped, f.tokenid),
                "a branch-scoped store resolves the token from the branch confirmation");
        assertTrue(new SecurityActionHandler().checkPreConfirm(
                        context(f.actionBlock, store, f.parentBeacon.getHash())),
                "a branch-confirmed token authorizes an action even when Token.confirmed is false");
    }

    private Fixture fixture(boolean localTokenConfirmed, boolean branchConfirmed) throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        String address = Address.fromHash160(params, Utils.sha256hash160(issuer.getPubKey())).toBase58();
        Block tokenBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1_700_000_050L, seq++);
        Transaction tokenTx = new Transaction(params);
        tokenTx.addOutput(new Coin(BigInteger.ONE, Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, address));
        tokenBlock.addTransaction(tokenTx);
        tokenBlock.invalidateTransactionHashes();
        store.put(tokenBlock);
        store.updateBlockEvaluationChainlength(tokenBlock.getHash(), 1L);
        store.updateBlockEvaluationSolid(tokenBlock.getHash(), 2L);

        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(SecurityProfile.ASSET_CLASS_KEY);
        kv.setValue(SecurityProfile.EQUITY);
        values.addKeyvalue(kv);
        store.insertToken(tokenBlock.getHash(), localTokenConfirmed, tokenid, 0L,
                BigInteger.valueOf(1_000_000), "ACME", null, null, 1, TokenType.token.ordinal(),
                false, Sha256Hash.ZERO_HASH, values.toByteArray(), false, null, null, 0, "domain-prev");
        MultiSignAddress multiSign = new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()));
        multiSign.setBlockhash(tokenBlock.getHash());
        store.insertMultiSignAddress(multiSign);

        Block parentBeacon = null;
        if (branchConfirmed) {
            parentBeacon = Block.createBlock(params, genesis, genesis);
            parentBeacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
            parentBeacon.setHeight(1L);
            Transaction tx = new Transaction(params);
            tx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(Set.of(tokenBlock.getHash())), 1L)
                    .toByteArray());
            parentBeacon.addTransaction(tx);
            parentBeacon.invalidateTransactionHashes();
            store.put(parentBeacon);
            store.updateBlockEvaluationChainlength(parentBeacon.getHash(), 1L);
            store.updateBlockEvaluationSolid(parentBeacon.getHash(), 1L);
            store.insertReward(parentBeacon.getHash(), genesis.getHash(), 1L);
            BranchFactTestSupport.recordConfirmed(parentBeacon, List.of(tokenBlock), store);
        }

        SecurityActionInfo action = new SecurityActionInfo();
        action.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        action.setAssetClass(SecurityProfile.EQUITY);
        action.setTokenId(tokenid);
        action.setSequence(1L);
        action.setRecordChainlength(10L);
        action.setExChainlength(9L);
        action.setPayChainlength(11L);
        action.setTermsHash("terms");
        action.setLegalDocHash("legal");
        action.setEntitlementRoot(Utils.HEX.encode(
                net.bigtai.core.SecurityMerkle.leafHash("placeholder", "addr", BigInteger.TEN).getBytes()));
        action.setEntitlementTotal(BigInteger.TEN);
        action.setPayoutTokenId(tokenid);
        action.setPayoutPool(BigInteger.TEN);
        action.setAmountPerUnit(BigInteger.ONE);

        Block actionBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_SECURITY_ACTION.name(), 1_700_000_100L, seq++);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityActionInfo.DATA_CLASS_NAME);
        tx.setData(action.toByteArray());
        SignatureBundle signature = issuer.sign(SecurityActionInfo.signingHash(params.getChainId(), action));
        MultiSignBy by = new MultiSignBy();
        by.setTokenid(tokenid);
        by.setAddress(issuer.toAddress(params).toBase58());
        by.setPublickey(Utils.HEX.encode(issuer.getPubKey()));
        by.setSignature(Utils.HEX.encode(signature.serialize()));
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(MultiSignByRequest.create(List.of(by))));
        actionBlock.addTransaction(tx);
        actionBlock.invalidateTransactionHashes();
        store.put(actionBlock);

        Fixture f = new Fixture();
        f.tokenid = tokenid;
        f.actionBlock = actionBlock;
        f.parentBeacon = parentBeacon;
        return f;
    }

    private SolidityContext context(Block block, BlockStoreInterface s, Sha256Hash branchAnchor) {
        return SolidityContext.builder().block(block).store(s).height(1)
                .chainlength(20L).confirmation(false).throwExceptions(false)
                .blockHash(block.getHash()).branchAnchor(branchAnchor)
                .base(check).build();
    }

    private static final class Fixture {
        String tokenid;
        Block actionBlock;
        Block parentBeacon;
    }
}
