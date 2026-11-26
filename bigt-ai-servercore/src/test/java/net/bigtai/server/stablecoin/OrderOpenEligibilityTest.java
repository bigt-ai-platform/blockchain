package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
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
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * One eligibility decision for an order open: the confirmation pre-check and
 * the matcher call the same method, so a funding address that differs from the
 * beneficiary cannot slip through one and be vetoed by the other.
 */
class OrderOpenEligibilityTest {

    private final NetworkParameters params = new TestParams();

    private Token stablecoinToken(String tokenid) {
        Token token = new Token(tokenid, "USDX");
        token.setDecimals(2);
        return token;
    }

    private StablecoinPolicy denylist(String tokenid, Address... denied) {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(java.util.Arrays.stream(denied).map(a -> StablecoinPolicy.addressHash(a.toBase58()))
                .toList());
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        return policy;
    }

    private BlockStoreInterface store(String tokenid, StablecoinPolicy policy, Address funder) throws Exception {
        Sha256Hash policyHash = Sha256Hash.of("policy".getBytes(StandardCharsets.UTF_8));
        UserData row = new UserData();
        row.setBlockhash(policyHash);
        row.setData(policy.toByteArray());
        row.setPubKey(tokenid);
        row.setDataclassname(StablecoinPolicy.DATA_CLASS_NAME);
        row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());

        UTXO utxo = new UTXO();
        utxo.setAddress(funder.toBase58());
        utxo.setValue(new Coin(BigInteger.TEN, Utils.HEX.decode(tokenid)));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(stablecoinToken(tokenid)));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of(row));
        when(store.getBlockEvaluationsByhashs(policyHash))
                .thenReturn(BlockEvaluation.build(policyHash, 0, 1, 0, 0, 0, true));
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(utxo);
        return store;
    }

    private Block orderBlock(Address funder) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of("funding".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        block.addTransaction(tx);
        return block;
    }

    @Test
    void aDenylistedFundingOwnerVetoesTheOrder() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));
        Address beneficiaryAddress = Address.fromHash160(params, Utils.sha256hash160(beneficiary.getPubKey()));

        BlockStoreInterface store = store(tokenid, denylist(tokenid, funderAddress), funderAddress);
        Block block = orderBlock(funderAddress);
        assertFalse(StablecoinPolicySupport.orderOpenEligible(block, tokenid,
                NetworkParameters.BIGT_AI_TOKENID_STRING, beneficiary.getPubKey(), params, store, 10, true),
                "the funding input owner is checked, not just the beneficiary");
        assertFalse(StablecoinPolicySupport.orderOpenEligible(block, tokenid,
                NetworkParameters.BIGT_AI_TOKENID_STRING, beneficiary.getPubKey(), params, store, 10, false),
                "the transaction rule applies at every height");
        assertTrue(beneficiaryAddress != null);
    }

    @Test
    void aDenylistedBeneficiaryVetoesTheOrderEvenWithACleanFunder() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));
        Address beneficiaryAddress = Address.fromHash160(params, Utils.sha256hash160(beneficiary.getPubKey()));

        BlockStoreInterface store = store(tokenid, denylist(tokenid, beneficiaryAddress), funderAddress);
        Block block = orderBlock(funderAddress);
        assertFalse(StablecoinPolicySupport.orderOpenEligible(block, tokenid,
                NetworkParameters.BIGT_AI_TOKENID_STRING, beneficiary.getPubKey(), params, store, 10, true));
    }

    @Test
    void cleanFundingAndBeneficiaryPass() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey funder = PQKey.createNew();
        PQKey beneficiary = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Address funderAddress = Address.fromHash160(params, Utils.sha256hash160(funder.getPubKey()));
        Address clean = Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey()));

        BlockStoreInterface store = store(tokenid, denylist(tokenid, clean), funderAddress);
        assertTrue(StablecoinPolicySupport.orderOpenEligible(orderBlock(funderAddress), tokenid,
                NetworkParameters.BIGT_AI_TOKENID_STRING, beneficiary.getPubKey(), params, store, 10, true));
    }

    @Test
    void noPolicyIsEligibleWithoutReadingTheBlock() throws Exception {
        String tokenid = Utils.HEX.encode(PQKey.createNew().getPubKey());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        assertTrue(StablecoinPolicySupport.orderOpenEligible(null, tokenid, NetworkParameters.BIGT_AI_TOKENID_STRING,
                new byte[] { 1 }, params, store, 10, true));
    }
}
