package net.bigtangle.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Address;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQConstants;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.response.GetBalancesResponse;
import net.bigtangle.script.Script;
import net.bigtangle.script.ScriptBuilder;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.FreeStandingTransactionOutput;

/**
 * REAL L0 -> L1 peg-in against a DEPLOYED stack (opt-in).
 *
 * It signs with the deterministic test wallet (seed 0x01), locks a small BIG
 * UTXO into the L0 bridge vault with `PegInInfo{chainId}`, submits
 * `processPegIn`, and waits for the L1 chain to mint the wrapped amount to the
 * same key. The target chain defaults to `ordermatch`; the L1 node must run
 * the PegInWatcher with the matching bridge issuance key and `ANCHOR_L0_URL`.
 *
 * Opt-in because it MOVES FUNDS and leaves the amount locked in the vault:
 *   -Dbridge.prod=true -Dbridge.amountSat=100000 -Dbridge.chainId=ordermatch
 *
 * Prerequisites:
 *   - L0 test wallet funded: `FUND_L0=1 FUND_L1=0 bash helper/prod/fund-test-wallets.sh`
 *   - PROD_URL = L0, PROD_L1_URL = the target L1 (default ordereu1 for ordermatch)
 *
 * Run through e2e/prod-bridge-smoke.sh.
 */
public class RemoteBridgeIT extends RemoteTestBase {

    private static final Logger log = LoggerFactory.getLogger(RemoteBridgeIT.class);

    private static final int AMOUNT_SAT = Math.max(10000,
            Integer.getInteger("bridge.amountSat", 100000));
    /** L0 finality can take several minutes; poll up to this (default 20m). */
    private static final int MINT_TIMEOUT_SEC = Math.max(120,
            Integer.getInteger("bridge.timeoutSec", 1200));
    private static final String CHAIN_ID = System.getProperty("bridge.chainId", "ordermatch");
    /**
     * Optional fixed 32-byte ML-DSA seed hex for the beneficiary. Default keeps
     * the throwaway key (a bridge smoke only proves the mint path). Set it to
     * the test wallet's seed ({@code 01} × 32) to fund THAT key on the target
     * L1, so a follow-up full-chain run (RemotePredictionIT / RemoteOrderIT)
     * has BIG for its token/order fees.
     */
    private static final String BENEFICIARY_SEED = System.getProperty("bridge.beneficiarySeed", "").trim();

    @Test
    @EnabledIfSystemProperty(named = "bridge.prod", matches = "true")
    public void testL0ToL1PegIn() throws Exception {
        Map<?, ?> info = Json.jsonmapper().readValue(
                OkHttp3Util.post(contextRoot + ReqCmd.getBridgeInfo.name(), "{}".getBytes(StandardCharsets.UTF_8)),
                Map.class);
        assertEquals(Boolean.TRUE, info.get("active"),
                "L0 bridge is not active (getBridgeInfo: " + info + ")");
        String vaultScriptHex = String.valueOf(info.get("vaultScriptHex"));
        assertTrue(vaultScriptHex.matches("[0-9a-fA-F]+"),
                "L0 getBridgeInfo returned no vaultScriptHex: " + info);
        log.info("Bridge active: vaultAddress={} chainId={}", info.get("vaultAddress"), CHAIN_ID);

        // A fresh beneficiary key: the peg-in pays its L1 address, so the test
        // cannot accidentally credit an unrelated wallet. bridge.beneficiarySeed
        // pins the beneficiary instead (funding the shared test wallet).
        PQKey user = BENEFICIARY_SEED.isEmpty()
                ? PQKey.createNew()
                : PQKey.fromPrivateKeyHex(BENEFICIARY_SEED);
        if (!BENEFICIARY_SEED.isEmpty()) {
            log.info("peg-in beneficiary pinned to the bridge.beneficiarySeed key ({})",
                    Utils.HEX.encode(Utils.sha256hash160(user.getPubKey())));
        }
        payBigTo(user, BigInteger.valueOf(AMOUNT_SAT), new ArrayList<>());
        waitForConfirmedBc(user);
        UTXO source = null;
        for (UTXO u : getBalance(false, List.of(user))) {
            if (u.getValue().getValue().signum() > 0
                    && Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid())
                    && u.getValue().getValue().compareTo(BigInteger.valueOf(AMOUNT_SAT)) >= 0) {
                source = u;
                break;
            }
        }
        assertNotNull(source, "funded test wallet has no spendable BIG UTXO");
        log.info("L0 source {}:{} = {}", source.getBlockHash(), source.getIndex(), source.getValue());

        // The bridge beneficiary is a 20-byte h160 address, exactly like
        // SocialFundTool: RIPEMD160(SHA256(pubkey)), not the 32-byte PQAddress.
        byte[] beneficiary = Utils.sha256hash160(user.getPubKey());
        String l1Address = Address.fromHash160(networkParameters, beneficiary).toBase58();
        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(beneficiary);
        tx.setDataClassName("PegInInfo");
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", CHAIN_ID)));
        FreeStandingTransactionOutput co = new FreeStandingTransactionOutput(networkParameters, source);
        tx.addInput(source.getBlockHash(), co);
        tx.getInputs().get(0).getOutpoint().connectedOutput = co;
        tx.addOutput(source.getValue(), new Script(Utils.HEX.decode(vaultScriptHex)));
        Sha256Hash sighash = tx.hashForSignature(0, source.getScript().getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(user.sign(sighash), user));

        byte[] resp = OkHttp3Util.post(contextRoot + ReqCmd.processPegIn.name(), tx.bitcoinSerialize());
        String respText = new String(resp, StandardCharsets.UTF_8);
        Map<?, ?> result = Json.jsonmapper().readValue(respText, Map.class);
        // OkResponse may omit an explicit errorcode (the "duration" field is
        // the only body on success); a non-zero code is the failure signal.
        Object code = result.get("errorcode");
        assertTrue(code == null || (code instanceof Number
                        && (((Number) code).intValue() == 0 || ((Number) code).intValue() == 100)),
                "processPegIn failed: " + respText);
        log.info("Peg-in submitted: txid={} amount={} sat -> L1 {} ({})",
                tx.getHashAsString(), AMOUNT_SAT, l1Address, CHAIN_ID);

        BigInteger minted = BigInteger.ZERO;
        int polls = MINT_TIMEOUT_SEC / 2;
        for (int i = 0; i < polls; i++) {
            minted = l1Big(user);
            if (minted.compareTo(BigInteger.valueOf(AMOUNT_SAT)) >= 0) break;
            if (i > 0 && i % 30 == 0) {
                log.info("still waiting for L1 mint: {} / {} sat ({}s)", minted, AMOUNT_SAT, i * 2);
            }
            Thread.sleep(2000);
        }
        log.info("L1 minted={} sat (expected >= {})", minted, AMOUNT_SAT);
        assertTrue(minted.compareTo(BigInteger.valueOf(AMOUNT_SAT)) >= 0,
                "L1 did not mint the peg-in: " + minted + " < " + AMOUNT_SAT + " sat");
    }

    /** Sum of BIG UTXOs at the key on the configured L1 chain. */
    private BigInteger l1Big(PQKey key) throws Exception {
        String body = Json.jsonmapper().writeValueAsString(
                List.of(Utils.HEX.encode(Utils.sha256hash160(key.getPubKey()))));
        byte[] resp = OkHttp3Util.post(l1Url + ReqCmd.getBalances.name(),
                body.getBytes(StandardCharsets.UTF_8));
        GetBalancesResponse balances = Json.jsonmapper().readValue(resp, GetBalancesResponse.class);
        BigInteger total = BigInteger.ZERO;
        if (balances.getOutputs() != null) {
            for (UTXO u : balances.getOutputs()) {
                if (u.getValue() != null
                        && Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, u.getValue().getTokenid())) {
                    total = total.add(u.getValue().getValue());
                }
            }
        }
        return total;
    }
}
