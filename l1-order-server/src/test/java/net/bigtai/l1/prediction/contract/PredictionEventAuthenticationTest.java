package net.bigtai.l1.prediction.contract;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.KeyValue;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor.Event;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;

/**
 * Bindings the executor must enforce before it credits a beneficiary or lets a
 * market settle: the event's beneficiary has to be a key that signed the
 * block, the payout script has to be that key's own output (not the first
 * input's, which may be a fee payer's), and stablecoin collateral is rejected
 * because virtual settlement payouts cannot run the stablecoin policy.
 */
class PredictionEventAuthenticationTest {

    private final NetworkParameters params = new TestParams();
    private final PredictionContractExecutor executor = new PredictionContractExecutor();
    private final PredictionConfig cfg = new PredictionConfig("contract", new BigInteger("1000"), "coll-token",
            "yes-token", "no-token", "q?", 1000, 100, 500, BigInteger.TEN,
            List.of("r1", "r2", "r3"), 2);

    private Block eventBlock(PQKey signer, Sha256Hash prevTx) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        Transaction tx = new Transaction(params);
        Script scriptSig = new ScriptBuilder()
                .data(new byte[] { 1, 2, 3, 4 }) // placeholder signature bundle
                .data(signer.getPubKey())
                .build();
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, scriptSig);
        block.addTransaction(tx);
        return block;
    }

    private UTXO prevOut(String address, Script script) {
        return new UTXO(Sha256Hash.of("prev".getBytes(StandardCharsets.UTF_8)), 0,
                new Coin(BigInteger.TEN, net.bigtai.core.Utils.HEX.decode("aa")), false, script, address,
                Sha256Hash.ZERO_HASH, "", null, "aa", false, true, false, 1, 0, 0, null);
    }

    @Test
    void beneficiaryMustHaveSignedTheEvent() throws Exception {
        PQKey signer = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        Sha256Hash prevTx = Sha256Hash.of("prev-auth".getBytes(StandardCharsets.UTF_8));
        Script prevScript = new ScriptBuilder().data(new byte[] { 9, 9, 9 }).build();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", prevScript));

        Event spoofed = new Event();
        spoofed.beneficiary = signer.toAddressString(params);
        executor.fillBurns(spoofed, eventBlock(attacker, prevTx), store, cfg, params);
        assertFalse(spoofed.authenticated, "metadata beneficiary was never proven by an input");
        assertEquals(null, spoofed.payoutScript, "no payout target may be taken from a foreign input");

        Event honest = new Event();
        honest.beneficiary = signer.toAddressString(params);
        executor.fillBurns(honest, eventBlock(signer, prevTx), store, cfg, params);
        assertTrue(honest.authenticated);
        assertArrayEquals(prevScript.getProgram(), honest.payoutScript,
                "the payout target must be the beneficiary's own spent output");
    }

    @Test
    void stablecoinCollateralIsRejected() throws Exception {
        Token collateral = new Token("coll-token", "USDX");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        collateral.setTokenKeyValues(values);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("coll-token")).thenReturn(List.of(collateral));

        assertThrows(IllegalStateException.class, () -> executor.enforceCollateralPolicy(store, cfg, 10));

        // Native BIG collateral is unaffected.
        PredictionConfig bigCfg = new PredictionConfig("contract", new BigInteger("1000"),
                NetworkParameters.BIGT_AI_TOKENID_STRING, "yes-token", "no-token", "q?", 1000, 100, 500,
                BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        executor.enforceCollateralPolicy(store, bigCfg, 10);
    }
}
