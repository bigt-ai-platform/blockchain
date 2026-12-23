package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.ConsensusConfirmTestSupport;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * H-2 (2026-12-23 re-review): stablecoin version continuity must compare
 * {@code previousPolicyHash} against the ancestry-derived latest confirmed
 * policy, not against the delayed binding view. With policy delay 4, a v1
 * confirmed at chainlength 4 is not yet binding at beacon chainlength 5, but a
 * v2 naming v1 as predecessor must still validate there. Transfer enforcement
 * keeps using the delayed binding policy.
 */
public class StablecoinPolicyDelayContinuityDbTest {

    private static final String DB = "bigtangle_stable_policy_delay_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private ServiceBaseCheck check;
    private Block genesis;
    private PQKey issuer;
    private PQKey owner;
    private PQKey recipient;
    private String tokenid;
    private String ownerBase58;
    private String recipientBase58;
    private Sha256Hash inputTx;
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
        params.setStablecoinPolicyDelay(4);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        check = new ServiceBaseCheck(new ServerConfiguration(), params, null, Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_STABLECOIN_POLICY,
                new StablecoinPolicyHandler());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER,
                new StablecoinTransferHandler());
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void predecessorContinuityUsesAncestryWhileBindingPolicyStaysDelayed() throws Exception {
        issuer = PQKey.createNew();
        owner = PQKey.createNew();
        recipient = PQKey.createNew();
        tokenid = Utils.HEX.encode(issuer.getPubKey());
        ownerBase58 = Address.fromHash160(params, Utils.sha256hash160(owner.getPubKey())).toBase58();
        recipientBase58 = Address.fromHash160(params, Utils.sha256hash160(recipient.getPubKey())).toBase58();
        Block tokenBlock = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1_700_000_050L, 0);
        Transaction tokenTx = new Transaction(params);
        tokenTx.addOutput(new Coin(BigInteger.ONE, Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, recipientBase58));
        tokenBlock.addTransaction(tokenTx);
        tokenBlock.invalidateTransactionHashes();
        store.put(tokenBlock);
        store.updateBlockEvaluationChainlength(tokenBlock.getHash(), 1L);
        store.updateBlockEvaluationSolid(tokenBlock.getHash(), 2L);
        Sha256Hash tokenBlockHash = tokenBlock.getHash();

        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        // The token issuance is confirmed by an earlier beacon B0 on the
        // reward ancestry (chainlength 1). The local token row flag stays
        // clear so only the branch-derived confirmation counts.
        store.insertToken(tokenBlockHash, false, tokenid, 0L, BigInteger.valueOf(1_000_000),
                "HKD-X", null, null, 1, TokenType.currency.ordinal(), false, Sha256Hash.ZERO_HASH,
                values.toByteArray(), false, null, null, 2, "domain-prev");
        MultiSignAddress multiSign = new MultiSignAddress(tokenid, "",
                Utils.HEX.encode(issuer.getPubKey()));
        multiSign.setBlockhash(tokenBlockHash);
        store.insertMultiSignAddress(multiSign);

        Block b0 = beacon(genesis, 1L, Set.of(tokenBlockHash), 1_700_000_060L);
        store.put(b0);
        store.updateBlockEvaluationChainlength(b0.getHash(), 1L);
        store.updateBlockEvaluationSolid(b0.getHash(), 2L);
        store.insertReward(b0.getHash(), genesis.getHash(), 1L);
        store.updateRewardConfirmed(b0.getHash(), true);
        BranchFactTestSupport.recordConfirmed(b0, List.of(tokenBlock), store);

        // v1: DENYLIST owner; confirmed at chainlength 4 on beacon B1.
        StablecoinPolicy v1 = policy(tokenBlockHash, 1, null, true, ownerBase58);
        Block v1Block = policyBlock(v1);
        store.put(v1Block);

        Block b1 = beacon(b0, 4L, Set.of(v1Block.getHash()), 1_700_000_100L);
        store.put(b1);
        store.updateBlockEvaluationChainlength(b1.getHash(), 4L);
        store.updateBlockEvaluationSolid(b1.getHash(), 2L);
        store.insertReward(b1.getHash(), b0.getHash(), 4L);
        store.updateRewardConfirmed(b1.getHash(), true);
        BranchFactTestSupport.recordConfirmed(b1, List.of(v1Block), store);
        store.updateBlockEvaluationChainlength(v1Block.getHash(), 4L);
        store.updateBlockEvaluationConfirmed(v1Block.getHash(), true);
        store.updateBlockEvaluationSolid(v1Block.getHash(), 2L);
        store.updateBlockEvaluationConfirmedBatch(List.of(v1Block.getHash()), List.of(4L),
                List.of(b1.getHash()));
        confirmPolicy(v1Block, v1, 4L);

        // v2: previous = v1, empty denylist (allows everyone).
        StablecoinPolicy v2 = policy(tokenBlockHash, 2, v1Block.getHash(), false, null);
        Block v2Block = policyBlock(v2);
        store.put(v2Block);

        // At beacon chainlength 5, delay 4 means the binding limit is 1: v1 is
        // NOT binding yet. Continuity is still against v1 on the ancestry.
        SolidityContext ctx = ctx(v2Block, 5L, b1.getHash());
        assertNotNull(StablecoinPolicySupport.latestTokenOnAncestry(store, v2.getTokenid(),
                        b1.getHash()),
                "the token issuance must be confirmed on B1's reward ancestry, not by a local flag");
        assertEquals(SolidityState.State.Success,
                new StablecoinPolicyHandler().checkFull(ctx).getState(),
                "real full validation must accept v2 with the token confirmed on the branch");
        assertTrue(new StablecoinPolicyHandler().checkPreConfirm(ctx),
                "v2 naming the confirmed v1 predecessor must pass even while v1 is not yet binding");

        ReferenceVerdicts.Result verdict = ReferenceVerdicts.evaluate(5L,
                List.of(v2Block.getHash()), store, check, b1.getHash(), b1.getHash());
        assertTrue(verdict.isAccepted(v2Block.getHash()),
                "shared verdict must accept v2 continuity independent of the binding delay");
        assertFalse(verdict.isVetoed(v2Block.getHash()));

        SettlementReferences.BeaconSettlement confirm = SettlementReferences.resolveForBeacon(
                Set.of(v2Block.getHash()), false, 5L, b1.getHash(), store, check, null);
        assertTrue(confirm.verdict().isAccepted(v2Block.getHash()),
                "confirmation verdict must accept v2 at chainlength 5");
        SettlementReferences.BeaconSettlement proposal = SettlementReferences.resolveForProposal(
                Set.of(v2Block.getHash()), false, 5L, b1.getHash(), store, check, null);
        assertTrue(proposal.selectedReferences().contains(v2Block.getHash()),
                "proposer must select v2 once continuity is satisfied");
        assertEquals(proposal.verdict().accepted(), confirm.verdict().accepted(),
                "proposal and confirmation must agree on the v2 set");

        // Confirm v2 on beacon B2 at chainlength 5 through the real
        // ServiceVerifyReward confirmation path.
        Block b2 = beacon(b1, 5L, Set.of(v2Block.getHash()), 1_700_000_200L);
        b2.setPrevBlockHash(b1.getHash());
        store.put(b2);
        store.insertReward(b2.getHash(), b1.getHash(), 5L);
        ServiceVerifyReward verifier = ConsensusConfirmTestSupport.confirmVerifier(params, store);
        verifier.handlerRegistry().register(BlockType.BLOCKTYPE_STABLECOIN_POLICY,
                new StablecoinPolicyHandler());
        verifier.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER,
                new StablecoinTransferHandler());
        verifier.verifyRewardChainConfirmReferenced(b2, store);
        assertTrue(store.getBlockEvaluationsByhashs(v2Block.getHash()).isConfirmed(),
                "the real confirm path must confirm v2");
        assertEquals(5L, store.getBlockEvaluationsByhashs(v2Block.getHash()).getChainlength(),
                "v2 must be confirmed at the beacon's chainlength");
        String b2Summary = new String(store.getPosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(b2.getHash().getBytes())), StandardCharsets.UTF_8);
        assertTrue(b2Summary.contains("A|" + v2Block.getHash()),
                "the real confirm path must record v2 accepted on the branch");

        // Transfer enforcement stays delayed: delay 4, policy chainlengths 4/5.
        Block transfer = transferBlock();
        store.put(transfer);
        addOwnerUtxo(transfer, 100);

        // chainlength 7 -> binding limit 3: no policy in force -> allowed.
        assertTrue(ReferenceVerdicts.evaluate(7L, List.of(transfer.getHash()), store, check,
                b2.getHash(), b2.getHash()).isAccepted(transfer.getHash()),
                "before the delay elapses no policy is binding, so the transfer is accepted");
        // chainlength 8 -> binding limit 4: v1 (deny owner) is in force.
        assertTrue(ReferenceVerdicts.evaluate(8L, List.of(transfer.getHash()), store, check,
                b2.getHash(), b2.getHash()).isVetoed(transfer.getHash()),
                "the confirmed v1 must bind at chainlength 4 + delay and veto the denied owner");
        // chainlength 9 -> binding limit 5: v2 (empty denylist) is in force.
        assertTrue(ReferenceVerdicts.evaluate(9L, List.of(transfer.getHash()), store, check,
                b2.getHash(), b2.getHash()).isAccepted(transfer.getHash()),
                "once v2 binds it replaces v1 for transfer enforcement");

        // Mint eligibility uses the same delayed binding view: at limit 4 the
        // confirmed v1 denies the owner; at limit 5 v2 admits it.
        Block mint = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 1_700_000_600L, blockSeq++);
        Transaction mintTx = new Transaction(params);
        mintTx.addOutput(new Coin(BigInteger.TEN, Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, ownerBase58));
        mint.addTransaction(mintTx);
        mint.invalidateTransactionHashes();
        assertFalse(StablecoinTransferHandler.mintOutputsEligible(mint, store, params, 4L),
                "v1 must still bind mint eligibility at limit 4");
        assertTrue(StablecoinTransferHandler.mintOutputsEligible(mint, store, params, 5L),
                "v2 must replace v1 for mint eligibility at limit 5");
    }

    private StablecoinPolicy policy(Sha256Hash tokenBlockHash, long version, Sha256Hash previous,
            boolean denyOwner, String deniedAddress) {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(version);
        policy.setPreviousPolicyHash(previous);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        List<byte[]> entries = deniedAddress == null ? List.of()
                : List.of(StablecoinPolicy.addressHash(deniedAddress));
        policy.setEntries(entries);
        policy.setListRoot(StablecoinPolicy.computeListRoot(entries));
        return policy;
    }

    private Block policyBlock(StablecoinPolicy policy) throws Exception {
        Block block = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 1_700_000_000L + blockSeq, blockSeq++);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StablecoinPolicy.DATA_CLASS_NAME);
        tx.setData(policy.toByteArray());
        SignatureBundle signature = issuer.sign(StablecoinPolicy.signingHash(params.getChainId(), policy));
        MultiSignBy by = new MultiSignBy();
        by.setTokenid(policy.getTokenid());
        by.setAddress(issuer.toAddress(params).toBase58());
        by.setPublickey(Utils.HEX.encode(issuer.getPubKey()));
        by.setSignature(Utils.HEX.encode(signature.serialize()));
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(MultiSignByRequest.create(List.of(by))));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block transferBlock() {
        Block transfer = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 1_700_000_500L, blockSeq++);
        Transaction tx = new Transaction(params);
        Sha256Hash txHash = Sha256Hash.of("stable-transfer-input".getBytes(StandardCharsets.UTF_8));
        tx.addInput(genesis.getHash(), txHash, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(new Coin(BigInteger.valueOf(100), Utils.HEX.decode(tokenid)),
                Address.fromBase58(params, recipientBase58));
        transfer.addTransaction(tx);
        transfer.invalidateTransactionHashes();
        inputTx = txHash;
        return transfer;
    }

    private void addOwnerUtxo(Block transfer, long amount) throws Exception {
        UTXO utxo = new UTXO();
        utxo.setBlockHash(genesis.getHash());
        utxo.setHash(inputTx);
        utxo.setIndex(0L);
        utxo.setAddress(ownerBase58);
        utxo.setValue(new Coin(BigInteger.valueOf(amount), Utils.HEX.decode(tokenid)));
        utxo.setScript(net.bigtai.script.ScriptBuilder.createOutputScript(
                Address.fromBase58(params, ownerBase58)));
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        store.addUnspentTransactionOutput(List.of(utxo));
    }

    private void confirmPolicy(Block block, StablecoinPolicy policy, long chainlength) throws Exception {
        SolidityContext ctx = SolidityContext.builder().block(block).store(store)
                .height(1).chainlength(chainlength).confirmation(true).throwExceptions(false)
                .blockHash(block.getHash()).base(check).build();
        new StablecoinPolicyHandler().confirm(ctx);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
    }

    private SolidityContext ctx(Block block, long chainlength, Sha256Hash anchor) {
        return SolidityContext.builder().block(block).store(store).height(1)
                .chainlength(chainlength).confirmation(false).throwExceptions(false)
                .blockHash(block.getHash()).branchAnchor(anchor).base(check).build();
    }

    private Block beacon(Block parent, long chainlength, Set<Sha256Hash> refs, long time) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(time / 1000L);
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
