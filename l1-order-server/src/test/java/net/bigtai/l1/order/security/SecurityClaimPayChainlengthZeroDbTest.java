package net.bigtai.l1.order.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityActionType;
import net.bigtai.core.SecurityClaimInfo;
import net.bigtai.core.SecurityClaimType;
import net.bigtai.core.SecurityMerkle;
import net.bigtai.core.SecurityProfile;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.ConsensusConfirmTestSupport;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * H-1 (2026-12-23 re-review): a claim must not skip its pay-chainlength gate at
 * chainlength 0. Before the fix {@code if (ctx.chainlength() > 0 && ...)}
 * accepted a claim paying only at chainlength 2 when the confirming beacon sat
 * at chainlength 0.
 *
 * <p>Runs against a real PostgreSQL store and drives the shared
 * {@link ReferenceVerdicts} pre-confirm predicate as well as the handler.</p>
 */
public class SecurityClaimPayChainlengthZeroDbTest {

    private static final String DB = "bigtangle_sec_claim_zero_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private OrderPostgreSQLFullBlockStore store;
    private ServiceBaseCheck check;
    private Block genesis;
    private Block actionBlock;
    private Block parentBeacon;
    private Block claimBlock;
    private SecurityActionInfo action;
    private int blockSeq;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = new TestParams();
        store = new OrderPostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        check = new ServiceBaseCheck(new ServerConfiguration(), params, null, Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_ACTION, new SecurityActionHandler());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_CLAIM, new SecurityClaimHandler());

        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);

        buildActionAndClaim();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void claimPayGateIsEnforcedAtCharacteristicZeroAndOneAndOpensAtPayPosition() throws Exception {
        // Direct handler: chainlength 0 and 1 are below payChainlength 2.
        assertFalse(new SecurityClaimHandler().checkPreConfirm(context(claimBlock, 0L)),
                "a claim must be rejected at chainlength 0 when payChainlength is 2");
        assertFalse(new SecurityClaimHandler().checkPreConfirm(context(claimBlock, 1L)),
                "a claim must be rejected at chainlength 1 when payChainlength is 2");
        assertTrue(new SecurityClaimHandler().checkPreConfirm(context(claimBlock, 2L)),
                "the same claim opens once the beacon reaches payChainlength");

        // Shared verifier must agree at every position. At chainlength 0 the
        // pre-fix predicate skipped the pay gate and accepted the claim.
        boolean sharedZero = ReferenceVerdicts.preConfirmAllows(claimBlock, 0L,
                parentBeacon.getHash(), Set.of(), store, check);
        boolean sharedOne = ReferenceVerdicts.preConfirmAllows(claimBlock, 1L,
                parentBeacon.getHash(), Set.of(), store, check);
        boolean sharedTwo = ReferenceVerdicts.preConfirmAllows(claimBlock, 2L,
                parentBeacon.getHash(), Set.of(), store, check);
        assertFalse(sharedZero, "shared verifier must reject the claim at chainlength 0");
        assertFalse(sharedOne, "shared verifier must reject the claim at chainlength 1");
        assertTrue(sharedTwo, "shared verifier must accept the claim at chainlength 2");

        ReferenceVerdicts.Result zeroVerdict = ReferenceVerdicts.evaluate(0L,
                List.of(claimBlock.getHash()), store, check, parentBeacon.getHash(),
                parentBeacon.getHash());
        ReferenceVerdicts.Result oneVerdict = ReferenceVerdicts.evaluate(1L,
                List.of(claimBlock.getHash()), store, check, parentBeacon.getHash(),
                parentBeacon.getHash());
        assertTrue(zeroVerdict.isVetoed(claimBlock.getHash()),
                "the shared beacon verdict must veto the claim at chainlength 0");
        assertTrue(oneVerdict.isVetoed(claimBlock.getHash()),
                "the shared beacon verdict must veto the claim at chainlength 1");
        assertEquals(ReferenceVerdicts.preConfirmAllows(claimBlock, 0L, parentBeacon.getHash(),
                Set.of(), store, check),
                new SecurityClaimHandler().checkPreConfirm(context(claimBlock, 0L)),
                "handler and shared verifier must agree at chainlength 0");

        // The stateless full check does not have an authoritative chainlength;
        // it must keep the block admissible for the chain-state verdict.
        SolidityContext fullCtx = SolidityContext.builder().block(claimBlock).store(store)
                .height(1).chainlength(-1).confirmation(false).throwExceptions(false)
                .base(check).build();
        assertEquals(SolidityState.State.Success,
                new SecurityClaimHandler().checkFull(fullCtx).getState(),
                "checkFull must stay chainlength-independent so pre-confirm can decide");

        // Real confirmation path at chainlength 1 (below payChainlength 2):
        // the claim must be recorded vetoed, not confirmed. Genesis carries the
        // action in its explicit branch summary so the claim can resolve it.
        store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(genesis.getHash().getBytes()),
                ReferenceVerdicts.frameSummary("B|1\nA|" + actionBlock.getHash() + "\n"));
        Block claimBeaconAt1 = beaconAt(genesis, 1L, claimBlock.getHash());
        store.put(claimBeaconAt1);
        ServiceVerifyReward verifier1 = ConsensusConfirmTestSupport.confirmVerifier(params, store);
        verifier1.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_ACTION,
                new SecurityActionHandler());
        verifier1.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_CLAIM,
                new SecurityClaimHandler());
        verifier1.verifyRewardChainConfirmReferenced(claimBeaconAt1, store);
        assertFalse(store.getBlockEvaluationsByhashs(claimBlock.getHash()).isConfirmed(),
                "the real confirm path must not confirm a claim below payChainlength");
        String summary1 = new String(store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(claimBeaconAt1.getHash().getBytes())),
                StandardCharsets.UTF_8);
        assertTrue(summary1.contains("L|" + claimBlock.getHash()),
                "the real confirm path must record the early claim as vetoed");

        // At chainlength 2 the same claim opens and confirms through the real
        // confirmation path on the parent beacon's ancestry.
        Block claimBeaconAt2 = beaconAt(parentBeacon, 2L, claimBlock.getHash());
        store.put(claimBeaconAt2);
        ServiceVerifyReward verifier2 = ConsensusConfirmTestSupport.confirmVerifier(params, store);
        verifier2.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_ACTION,
                new SecurityActionHandler());
        verifier2.handlerRegistry().register(BlockType.BLOCKTYPE_SECURITY_CLAIM,
                new SecurityClaimHandler());
        verifier2.verifyRewardChainConfirmReferenced(claimBeaconAt2, store);
        assertTrue(store.getBlockEvaluationsByhashs(claimBlock.getHash()).isConfirmed(),
                "the same claim must confirm through the real path at payChainlength");
        String summary2 = new String(store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(claimBeaconAt2.getHash().getBytes())),
                StandardCharsets.UTF_8);
        assertTrue(summary2.contains("A|" + claimBlock.getHash()),
                "the real confirm path must record the claim accepted at payChainlength");
    }

    private Block beaconAt(Block parent, long chainlength, Sha256Hash ref) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(List.of(ref)), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private SolidityContext context(Block block, long chainlength) {
        return SolidityContext.builder().block(block).store(store).height(1)
                .chainlength(chainlength).confirmation(false).throwExceptions(false)
                .blockHash(block.getHash()).branchAnchor(parentBeacon.getHash())
                .base(check).build();
    }

    private void buildActionAndClaim() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey holder = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        String address = Address.fromHash160(params, Utils.sha256hash160(holder.getPubKey())).toBase58();
        String addressHash = SecurityActionSupport.addressHash(address);
        Block tokenBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1_700_000_050L, blockSeq++);
        Transaction tokenTx = new Transaction(params);
        tokenTx.addOutput(new Coin(BigInteger.ONE, Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, address));
        tokenBlock.addTransaction(tokenTx);
        tokenBlock.invalidateTransactionHashes();
        store.put(tokenBlock);
        store.updateBlockEvaluationChainlength(tokenBlock.getHash(), 1L);
        store.updateBlockEvaluationSolid(tokenBlock.getHash(), 2L);
        Sha256Hash tokenBlockHash = tokenBlock.getHash();

        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(SecurityProfile.ASSET_CLASS_KEY);
        kv.setValue(SecurityProfile.EQUITY);
        values.addKeyvalue(kv);
        store.insertToken(tokenBlockHash, true, tokenid, 0L, BigInteger.valueOf(1_000_000),
                "ACME", null, null, 1, TokenType.token.ordinal(), false, Sha256Hash.ZERO_HASH,
                values.toByteArray(), false, null, null, 0, "domain-prev");
        MultiSignAddress multiSign = new MultiSignAddress(tokenid, "",
                Utils.HEX.encode(issuer.getPubKey()));
        multiSign.setBlockhash(tokenBlockHash);
        store.insertMultiSignAddress(multiSign);

        BigInteger amount = BigInteger.valueOf(100);
        action = new SecurityActionInfo();
        action.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        action.setAssetClass(SecurityProfile.EQUITY);
        action.setTokenId(tokenid);
        action.setSequence(1);
        action.setRecordChainlength(1);
        action.setExChainlength(0);
        // Pay position 2: claims at chainlength 0 and 1 must be rejected,
        // chainlength 2 opens.
        action.setPayChainlength(2);
        action.setTermsHash("terms");
        action.setLegalDocHash("legal");
        action.setPayoutTokenId(tokenid);
        action.setPayoutPool(amount);
        action.setAmountPerUnit(BigInteger.ONE);
        action.setEntitlementTotal(amount);
        action.setEntitlementRoot(Utils.HEX.encode(
                SecurityMerkle.leafHash(action.computeActionId(), addressHash, amount).getBytes()));

        actionBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_SECURITY_ACTION.name(), 1_700_000_100L, blockSeq++);
        Transaction actionTx = new Transaction(params);
        actionTx.setDataClassName(SecurityActionInfo.DATA_CLASS_NAME);
        actionTx.setData(action.toByteArray());
        actionBlock.addTransaction(actionTx);
        actionBlock.invalidateTransactionHashes();
        store.put(actionBlock);
        store.updateBlockEvaluationChainlength(actionBlock.getHash(), 1L);
        store.updateBlockEvaluationConfirmed(actionBlock.getHash(), true);
        store.updateBlockEvaluationSolid(actionBlock.getHash(), 2L);
        UserData actionRow = new UserData();
        actionRow.setBlockhash(actionBlock.getHash());
        actionRow.setDataclassname(SecurityActionSupport.ACTION_DATA_CLASS);
        actionRow.setData(action.toByteArray());
        actionRow.setPubKey(action.computeActionId());
        actionRow.setBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());
        store.insertUserData(actionRow);

        // A parent beacon accepts the action so the branch-derived overlay sees
        // it confirmed on this ancestry.
        parentBeacon = beaconBlock(genesis, 1L, Set.of(actionBlock.getHash(), tokenBlock.getHash()));
        store.put(parentBeacon);
        store.updateBlockEvaluationChainlength(parentBeacon.getHash(), 1L);
        store.updateBlockEvaluationSolid(parentBeacon.getHash(), 1L);
        store.insertReward(parentBeacon.getHash(), genesis.getHash(), 1L);
        BranchFactTestSupport.recordConfirmed(parentBeacon,
                List.of(actionBlock, tokenBlock), store);
        // Canonical security visibility is a chain fact: an action row is
        // visible only when its owning block is canonically confirmed, i.e. its
        // durable confirming-beacon provenance names a beacon whose reward row
        // is the unique confirmed row at its chainlength. A node-local
        // blocks.confirmed flag alone is not sufficient. Use a dedicated
        // confirmed beacon that does not collide with the chainlength 1 and 2
        // claim-confirmation paths exercised below.
        Block actionBeacon = beaconBlock(genesis, 3L,
                Set.of(actionBlock.getHash(), tokenBlock.getHash()));
        store.put(actionBeacon);
        store.updateBlockEvaluationChainlength(actionBeacon.getHash(), 3L);
        store.updateBlockEvaluationSolid(actionBeacon.getHash(), 1L);
        store.insertReward(actionBeacon.getHash(), genesis.getHash(), 3L);
        store.updateRewardConfirmed(actionBeacon.getHash(), true);
        store.updateBlockEvaluationConfirmedBatch(
                List.of(actionBlock.getHash(), tokenBlock.getHash()),
                List.of(3L, 3L),
                List.of(actionBeacon.getHash(), actionBeacon.getHash()));

        SecurityClaimInfo claim = new SecurityClaimInfo();
        claim.setActionId(action.computeActionId());
        claim.setClaimType(SecurityClaimType.DIVIDEND.name());
        claim.setAddressHash(addressHash);
        claim.setAmount(amount);
        claim.setPayoutTokenId(tokenid);
        claim.setPayoutAmount(amount);
        claim.setProof(List.of());
        claim.computeNullifier();

        Sha256Hash inputTx = Sha256Hash.of("claim-holder-input".getBytes(StandardCharsets.UTF_8));
        claimBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_SECURITY_CLAIM.name(), 1_700_000_200L, blockSeq++);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityClaimInfo.DATA_CLASS_NAME);
        tx.setData(claim.toByteArray());
        tx.addInput(genesis.getHash(), inputTx, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(new Coin(amount, Utils.HEX.decode(tokenid)), Address.fromBase58(params, address));
        claimBlock.addTransaction(tx);
        claimBlock.invalidateTransactionHashes();
        store.put(claimBlock);

        UTXO utxo = new UTXO();
        utxo.setBlockHash(genesis.getHash());
        utxo.setHash(inputTx);
        utxo.setIndex(0L);
        utxo.setAddress(address);
        utxo.setValue(new Coin(amount, Utils.HEX.decode(tokenid)));
        // Matching dummy scripts (OP_1 / OP_1) so the real confirm-time
        // signature re-check can isolate the claim pay-chainlength rule.
        utxo.setScript(new Script(new byte[] { 0x51 }));
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        store.addUnspentTransactionOutput(List.of(utxo));
    }

    private Block beaconBlock(Block parent, long chainlength, Set<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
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
