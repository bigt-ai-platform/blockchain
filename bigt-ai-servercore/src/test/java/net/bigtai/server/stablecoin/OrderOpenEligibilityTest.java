package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * One eligibility decision for an order open, shared by the confirmation
 * pre-check and the matcher: every transaction in the block, the pause flag on
 * both declared tokens, and the beneficiary.
 */
class OrderOpenEligibilityTest {

    private final NetworkParameters params = new TestParams();
    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;

    private StablecoinPolicy policy(String tokenid, StablecoinPolicyMode mode, boolean paused, Address... entries) {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setPolicyversion(1);
        policy.setModeEnum(mode);
        policy.setPaused(paused);
        policy.setEntries(java.util.Arrays.stream(entries).map(a -> StablecoinPolicy.addressHash(a.toBase58()))
                .toList());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        return policy;
    }

    private BlockStoreInterface store(String policyTokenid, StablecoinPolicy policy, Address funder,
            String fundingTokenid) throws Exception {
        Sha256Hash policyHash = Sha256Hash.of("policy".getBytes(StandardCharsets.UTF_8));
        UserData row = new UserData();
        row.setBlockhash(policyHash);
        row.setData(policy.toByteArray());
        row.setPubKey(policyTokenid);
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());

        UTXO utxo = new UTXO();
        utxo.setAddress(funder.toBase58());
        utxo.setValue(new Coin(BigInteger.TEN, Utils.HEX.decode(fundingTokenid)));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), eq(List.of(policyTokenid))))
                .thenReturn(List.of(row));
        when(store.getBlockEvaluationsByhashs(policyHash))
                .thenReturn(BlockEvaluation.build(policyHash, 0, 1, 0, 0, 0, true));
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(utxo);
        when(store.getTokenID(any())).thenReturn(List.of(stablecoinToken(policyTokenid)));
        Sha256Hash beacon = Sha256Hash.of("policy-beacon".getBytes(StandardCharsets.UTF_8));
        when(store.getConfirmingBeacon(policyHash)).thenReturn(beacon);
        when(store.getRewardChainLength(beacon)).thenReturn(1L);
        when(store.getRewardConfirmedAtHeight(1L)).thenReturn(
                new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH, null, 1L));
        return store;
    }

    private Token stablecoinToken(String tokenid) {
        Token token = new Token(tokenid, "USDX");
        token.setDecimals(2);
        return token;
    }

    private UTXO utxo(Address owner, String tokenid) {
        UTXO utxo = new UTXO();
        utxo.setAddress(owner.toBase58());
        utxo.setValue(new Coin(BigInteger.TEN, Utils.HEX.decode(tokenid)));
        return utxo;
    }

    private Transaction fundingTx(String txSeed) {
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of(txSeed.getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        return tx;
    }

    private Block orderBlock(Transaction... txs) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        for (Transaction tx : txs) {
            block.addTransaction(tx);
        }
        return block;
    }

    @Test
    void aDenylistedFundingOwnerVetoesTheOrder() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));

        BlockStoreInterface store = store(tokenid, policy(tokenid, StablecoinPolicyMode.DENYLIST, false,
                funderAddress), funderAddress, tokenid);
        Block block = orderBlock(fundingTx("funding"));
        assertFalse(StablecoinPolicySupport.orderOpenEligible(block, tokenid, BIG, beneficiary.getPubKey(), params,
                store, 10, true), "the funding input owner is checked, not just the beneficiary");
        assertFalse(StablecoinPolicySupport.orderOpenEligible(block, tokenid, BIG, beneficiary.getPubKey(), params,
                store, 10, false), "the transaction rule applies at every height");
    }

    @Test
    void aDenylistedBeneficiaryVetoesTheOrderEvenWithACleanFunder() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));
        Address beneficiaryAddress = Address.fromHash160(params, Utils.sha256hash160(beneficiary.getPubKey()));

        BlockStoreInterface store = store(tokenid, policy(tokenid, StablecoinPolicyMode.DENYLIST, false,
                beneficiaryAddress), funderAddress, tokenid);
        assertFalse(StablecoinPolicySupport.orderOpenEligible(orderBlock(fundingTx("funding")), tokenid, BIG,
                beneficiary.getPubKey(), params, store, 10, true));
    }

    @Test
    void cleanFundingAndBeneficiaryPass() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));
        Address clean = Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey()));

        BlockStoreInterface store = store(tokenid, policy(tokenid, StablecoinPolicyMode.DENYLIST, false, clean),
                funderAddress, tokenid);
        assertTrue(StablecoinPolicySupport.orderOpenEligible(orderBlock(fundingTx("funding")), tokenid, BIG,
                beneficiary.getPubKey(), params, store, 10, true));
    }

    @Test
    void aPolicyControlledSiblingTransactionIsChecked() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String policyTokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));
        Address cleanAddress = Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey()));
        Sha256Hash orderTx = Sha256Hash.of("order".getBytes(StandardCharsets.UTF_8));
        Sha256Hash siblingTx = Sha256Hash.of("sibling".getBytes(StandardCharsets.UTF_8));

        // Declared pair (BIG/BIG) has no policy. Transaction zero is CLEAN; only
        // the sibling transaction spends the denylisted policy token, so this
        // fails only when every transaction in the block is checked.
        BlockStoreInterface store = store(policyTokenid, policy(policyTokenid, StablecoinPolicyMode.DENYLIST, false,
                funderAddress), cleanAddress, BIG);
        when(store.getTransactionOutput(any(), eq(orderTx), anyLong())).thenReturn(utxo(cleanAddress, BIG));
        when(store.getTransactionOutput(any(), eq(siblingTx), anyLong()))
                .thenReturn(utxo(funderAddress, policyTokenid));

        Block block = orderBlock(fundingTx("order"), fundingTx("sibling"));
        assertFalse(StablecoinPolicySupport.orderOpenEligible(block, BIG, BIG, beneficiary.getPubKey(), params,
                store, 10, true), "a sibling transaction's policy movement is checked");
        // And without the sibling the same block would be admissible: the test
        // would pass if only transaction zero were inspected, because tx0 is clean.
        assertTrue(StablecoinPolicySupport.orderOpenEligible(orderBlock(fundingTx("order")), BIG, BIG,
                beneficiary.getPubKey(), params, store, 10, true));
    }

    @Test
    void payoutEligibilityReadsPolicyOnlyNotTheFundingBlock() throws Exception {
        String governed = Utils.HEX.encode(PQKey.createNew().getPubKey());
        PQKey beneficiary = PQKey.createNew();
        Address beneficiaryAddress = Address.fromHash160(params, Utils.sha256hash160(beneficiary.getPubKey()));
        BlockStoreInterface store = store(governed, policy(governed, StablecoinPolicyMode.DENYLIST, false,
                beneficiaryAddress), beneficiaryAddress, governed);

        // No order block is passed at all: a resting order's payout verdict must
        // not depend on retained funding UTXOs.
        assertFalse(StablecoinPolicySupport.orderPayoutEligible(governed, BIG, beneficiary.getPubKey(), params,
                store, 10, true));
        BlockStoreInterface cleanStore = store(governed, policy(governed, StablecoinPolicyMode.DENYLIST, false),
                beneficiaryAddress, governed);
        assertTrue(StablecoinPolicySupport.orderPayoutEligible(governed, BIG, beneficiary.getPubKey(), params,
                cleanStore, 10, true));
    }

    @Test
    void aPausedTargetTokenVetoesTheOrderEvenWithoutAFundingMovement() throws Exception {
        String pausedTokenid = Utils.HEX.encode(PQKey.createNew().getPubKey());
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));

        // Funding is native BIG (no policy); the target token is paused.
        BlockStoreInterface store = store(pausedTokenid, policy(pausedTokenid, StablecoinPolicyMode.DENYLIST, true),
                funderAddress, BIG);
        assertFalse(StablecoinPolicySupport.orderOpenEligible(orderBlock(fundingTx("funding")), BIG, pausedTokenid,
                beneficiary.getPubKey(), params, store, 10, true),
                "a paused target token must not be admitted just because it never moves");
    }

    @Test
    void aGovernedButUnpausedPairPasses() throws Exception {
        String governed = Utils.HEX.encode(PQKey.createNew().getPubKey());
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));

        BlockStoreInterface store = store(governed, policy(governed, StablecoinPolicyMode.DENYLIST, false),
                funderAddress, governed);
        assertTrue(StablecoinPolicySupport.orderOpenEligible(orderBlock(fundingTx("funding")), governed, BIG,
                beneficiary.getPubKey(), params, store, 10, true));
    }

    @Test
    void aVetoedCancellationIsRejectedByTheSameDecisionConfirmationUses() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));

        BlockStoreInterface denied = store(tokenid, policy(tokenid, StablecoinPolicyMode.DENYLIST, false,
                funderAddress), funderAddress, tokenid);
        assertFalse(StablecoinPolicySupport.orderCancelEligible(orderBlock(fundingTx("cancel")), params, denied, 10),
                "a cancel whose movement is policy-controlled must not refund the order");

        Address clean = Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey()));
        Address elseDenied = Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey()));
        BlockStoreInterface allowed = store(tokenid,
                policy(tokenid, StablecoinPolicyMode.DENYLIST, false, elseDenied), clean, tokenid);
        assertTrue(StablecoinPolicySupport.orderCancelEligible(orderBlock(fundingTx("cancel")), params, allowed, 10));
    }

    @Test
    void aMissingBlockIsNotEligible() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertFalse(StablecoinPolicySupport.orderOpenEligible(null, BIG, BIG, new byte[] { 1 }, params, store, 10,
                true));
    }
}
