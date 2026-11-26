package net.bigtai.l1.prediction.contract;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.TreeMap;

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
import net.bigtai.core.Utils;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor.Event;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;

/**
 * What the executor must prove before crediting a beneficiary or settling a
 * market: the beneficiary signed the transaction that carries the event (not
 * merely some transaction in the block, and not merely by naming a public key),
 * the payout script derives from that verified key, and policy-controlled
 * tokens are rejected before settlement.
 */
class PredictionEventAuthenticationTest {

    /** ORDER chain parameters with the hardening active from chainlength 0. */
    private final NetworkParameters params = hardeningParams();
    private final PredictionContractExecutor executor = new PredictionContractExecutor();
    private final PredictionConfig cfg = new PredictionConfig("contract", new BigInteger("1000"), "coll-token",
            "yes-token", "no-token", "q?", 1000, 100, 500, BigInteger.TEN,
            List.of("r1", "r2", "r3"), 2);

    private static NetworkParameters hardeningParams() {
        OrderMatchL1Params p = new OrderMatchL1Params("ordermatch");
        p.setHardeningChainlength(0L);
        return p;
    }

    private Transaction eventTransaction(PQKey signer, Sha256Hash prevTx, Script prevScript, boolean signProperly) {
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        // Sign the exact transaction that carries the event payload.
        Sha256Hash sighash = tx.hashForSignature(0, prevScript.getProgram(), Transaction.SigHash.ALL, false);
        Script scriptSig = signProperly
                ? ScriptBuilder.createInputScriptForPQ(signer.sign(sighash), signer)
                : new ScriptBuilder().data(new byte[] { 1, 2, 3, 4 }).data(signer.getPubKey()).build();
        tx.getInputs().get(0).setScriptSig(scriptSig);
        return tx;
    }

    private Block block(Transaction... txs) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        for (Transaction tx : txs) {
            block.addTransaction(tx);
        }
        return block;
    }

    private UTXO prevOut(String address, Script script, Sha256Hash txHash) {
        return new UTXO(txHash, 0, new Coin(BigInteger.TEN, Utils.HEX.decode("aa")), false, script, address,
                Sha256Hash.ZERO_HASH, "", null, "aa", false, true, false, 1, 0, 0, null);
    }

    @Test
    void beneficiaryMustHaveSignedTheEventTransaction() throws Exception {
        PQKey signer = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        Sha256Hash prevTx = Sha256Hash.of("prev-auth".getBytes(StandardCharsets.UTF_8));
        Script ownerScript = ScriptBuilder.createOutputScript(signer);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));

        Event spoofed = new Event();
        spoofed.beneficiary = signer.toAddressString(params);
        executor.fillBurns(spoofed, block(eventTransaction(attacker, prevTx, ownerScript, false)), store, cfg, true);
        executor.authenticate(spoofed, block(eventTransaction(attacker, prevTx, ownerScript, false)), store, params);
        assertFalse(spoofed.authenticated, "a named public key is not proof: the signature must verify");
        assertNull(spoofed.payoutScript);

        Event honest = new Event();
        honest.beneficiary = signer.toAddressString(params);
        executor.fillBurns(honest, block(eventTransaction(signer, prevTx, ownerScript, true)), store, cfg, true);
        executor.authenticate(honest, block(eventTransaction(signer, prevTx, ownerScript, true)), store, params);
        assertTrue(honest.authenticated);
        assertArrayEquals(ScriptBuilder.createOutputScript(signer).getProgram(), honest.payoutScript,
                "the payout destination is derived from the verified key");
    }

    @Test
    void inputsOfOtherTransactionsDoNotAuthorizeTheEvent() throws Exception {
        PQKey signer = PQKey.createNew();
        Sha256Hash eventPrevTx = Sha256Hash.of("event-prev".getBytes(StandardCharsets.UTF_8));
        Sha256Hash otherPrevTx = Sha256Hash.of("other-prev".getBytes(StandardCharsets.UTF_8));
        Script ownerScript = ScriptBuilder.createOutputScript(signer);

        // Transaction zero (carries the payload) spends an output owned by
        // someone else and is unsigned; the same key signs only transaction one.
        Transaction payloadTx = new Transaction(params);
        payloadTx.addInput(Sha256Hash.ZERO_HASH, eventPrevTx, 0, new Script(new byte[] {}));
        payloadTx.getInputs().get(0).setScriptSig(
                new ScriptBuilder().data(new byte[] { 9, 9, 9, 9 }).data(PQKey.createNew().getPubKey()).build());
        Transaction siblingTx = eventTransaction(signer, otherPrevTx, ownerScript, true);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(eventPrevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, eventPrevTx));
        when(store.getTransactionOutput(any(), eq(otherPrevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, otherPrevTx));

        Event e = new Event();
        e.beneficiary = signer.toAddressString(params);
        Block b = block(payloadTx, siblingTx);
        executor.fillBurns(e, b, store, cfg, true);
        executor.authenticate(e, b, store, params);
        assertFalse(e.authenticated, "an input in a sibling transaction must not authorize the event");
    }

    @Test
    void stablecoinCollateralAndOutcomeTokensAreRejected() throws Exception {
        Token collateral = stablecoinToken("coll-token");
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("coll-token")).thenReturn(List.of(collateral));

        assertThrows(IllegalStateException.class, () -> executor.enforceCollateralPolicy(store, cfg, 10));

        // Native BIG collateral is unaffected.
        PredictionConfig bigCfg = new PredictionConfig("contract", new BigInteger("1000"),
                NetworkParameters.BIGT_AI_TOKENID_STRING, "yes-token", "no-token", "q?", 1000, 100, 500,
                BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        executor.enforceCollateralPolicy(store, bigCfg, 10);
    }

    @Test
    void aSettlementWithNoDestinationFailsInsteadOfDroppingThePayout() {
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        TreeMap<String, BigInteger> byToken = new TreeMap<>();
        byToken.put("aa", BigInteger.TEN);
        // A PQ identity that is not base58-decodable and has no recorded script.
        payouts.put("00" + "11".repeat(34), byToken);
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        assertThrows(IllegalStateException.class,
                () -> executor.createPayoutTransaction(params, block, payouts, new TreeMap<>(), true));
        // Legacy settlements keep the historical warn-and-skip.
        executor.createPayoutTransaction(params, block, payouts, new TreeMap<>(), false);
    }

    private static Token stablecoinToken(String tokenid) {
        Token token = new Token(tokenid, "USDX");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }
}
