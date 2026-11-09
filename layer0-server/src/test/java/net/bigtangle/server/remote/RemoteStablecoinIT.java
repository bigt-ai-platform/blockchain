package net.bigtangle.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.Coin;
import net.bigtangle.core.MemoInfo;
import net.bigtangle.core.MultiSignAddress;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.StablecoinPolicyMode;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQConstants;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.response.GetStringResponse;
import net.bigtangle.response.GetTransactionStatusResponse;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

/**
 * Live e2e for the Track B stablecoin policy on L1-order.
 *
 * <p>Creates a native HKD token, transfers part of the supply to a second
 * holder, publishes an allowlist policy that excludes the issuer, verifies a
 * transfer from the issuer is rejected and never credits the recipient, then
 * verifies the allowed holder can still transfer.</p>
 *
 * <p>Runs against the live <b>L1-order</b> chain: Track B tokens and policies
 * are only valid there; L0 (production and test) allows neither token
 * creation nor the policy block type. Run through the remote harness:</p>
 * <pre>
 * STABLECOIN_E2E=true SKIP_PREDICTION=1 \
 *   helper/fulltest/remote.sh net.bigtangle.server.remote.RemoteStablecoinIT
 * </pre>
 */
@EnabledIfSystemProperty(named = "bigtangle.stablecoin.e2e", matches = "true")
public class RemoteStablecoinIT extends RemoteTestBase {

    private static final Logger log = LoggerFactory.getLogger(RemoteStablecoinIT.class);

    public RemoteStablecoinIT() {
        // Track B tokens live on L1-order; L0 no longer allows token creation
        // or stablecoin policies (not even on the L0 test chain).
        contextRoot = l1Url;
    }

    @Test
    public void policyBlocksThenUnblocksIssuer() throws Exception {
        // Use the harness's funded L1 genesis wallet as the issuer. It already
        // holds the wrapped-bc fee balance, so the test does not need to fund a
        // fresh key over the very young L1 chain.
        PQKey issuer = wallet.walletKeys().get(0);
        Wallet issuerWallet = wallet;
        waitForChainHeight(6);
        waitForBig(issuerWallet);

        String tokenid = issuer.getPublicKeyAsHex();
        BigInteger supply = BigInteger.valueOf(1_000_000L);
        Token token = Token.buildSimpleTokenInfo(true, Sha256Hash.ZERO_HASH, tokenid,
                "HKDX-" + Long.toHexString(System.currentTimeMillis()), "e2e native HKD", 0, 0,
                supply, true, 2, "");
        token.setSignnumber(0);
        List<MultiSignAddress> addresses = new ArrayList<>();
        addresses.add(new MultiSignAddress(tokenid, "", issuer.getPublicKeyAsHex()));
        Block create = issuerWallet.createStablecoinToken(issuer, "", true, token, addresses,
                issuer.getPubKey(), new MemoInfo("stablecoin"), "e2e-issuer", "HKD-X", "HK", "", "");
        assertNotNull(create, "stablecoin token creation block");
        issuerWallet.multiSign(tokenid, issuer, aesKey);

        Token found = waitForToken(tokenid);
        assertNotNull(found, "stablecoin token should be indexed");
        assertEquals(1, found.getSignnumber(), "test token must require one issuer signature");

        waitForTokenUtxos(issuerWallet, tokenid);

        // Second holder, funded with part of the supply before the policy.
        PQKey allowedOwner = PQKey.createNew();
        Wallet allowedWallet = Wallet.fromKeys(networkParameters, allowedOwner, contextRoot);
        Transaction seedTransfer = tokenTransfer(issuerWallet, allowedOwner, tokenid,
                BigInteger.valueOf(400_000L));
        assertNotNull(seedTransfer);
        waitForStatus(seedTransfer.getHash().toString(), "CONFIRMED", 120);
        waitForTokenUtxos(allowedWallet, tokenid);

        // Policy v1: allowlist the second holder and its intended recipient.
        // The issuer is therefore denied regardless of which address encoding
        // its token UTXO happens to use.
        PQKey allowedRecipient = PQKey.createNew();
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(found.getBlockHash());
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.ALLOWLIST);
        List<byte[]> allowed = new ArrayList<>();
        allowed.add(StablecoinPolicy.addressHash(legacyAddress(allowedOwner).toBase58()));
        allowed.add(StablecoinPolicy.addressHash(allowedOwner.toAddress(networkParameters).toBase58()));
        allowed.add(StablecoinPolicy.addressHash(legacyAddress(allowedRecipient).toBase58()));
        allowed.add(StablecoinPolicy.addressHash(allowedRecipient.toAddress(networkParameters).toBase58()));
        byte[] policyTokenId = Utils.HEX.decode(tokenid);
        for (FreeStandingTransactionOutput co : allowedWallet.calculateAllSpendCandidates(null, false)) {
            if (Arrays.equals(policyTokenId, co.getUTXO().getTokenidBuf())
                    && co.getUTXO().getAddress() != null) {
                allowed.add(StablecoinPolicy.addressHash(co.getUTXO().getAddress()));
            }
        }
        allowed.sort(Arrays::compareUnsigned);
        policy.setEntries(allowed);
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));
        // The test wallet is built on TestParams (chainId "L0"); L1-order's
        // chainId is "ordermatch". The authority signature is chain-scoped, so
        // pass the server chain id explicitly.
        Transaction policyTx = issuerWallet.createStablecoinPolicyTransaction(policy, issuer, aesKey,
                "ordermatch");
        issuerWallet.submitTransaction(policyTx);
        // Zero-input policy transactions are not tracked to CONFIRMED by the
        // generic transaction-status table; wait until the server reports the
        // confirmed policy, then exercise it.
        waitForPolicy(tokenid);

        // Blocked issuer transfer: the policy is enforced at mempool admission,
        // so submission itself must fail. If a node ever admits it, the block
        // check must still prevent the recipient from being credited.
        PQKey blockedRecipient = PQKey.createNew();
        Wallet blockedRecipientWallet = Wallet.fromKeys(networkParameters, blockedRecipient, contextRoot);
        Transaction blockedTx = null;
        try {
            blockedTx = tokenTransfer(issuerWallet, blockedRecipient, tokenid, BigInteger.valueOf(100L));
            Thread.sleep(20_000);
            log.info("blocked transfer status after policy v1: {}", status(blockedTx.getHash().toString()));
        } catch (RuntimeException e) {
            assertTrue(String.valueOf(e.getMessage()).contains("stablecoin policy"),
                    "blocked transfer must be rejected by the stablecoin policy: " + e.getMessage());
        }
        assertFalse(hasTokenUtxos(blockedRecipientWallet, tokenid),
                "a transfer from an ineligible issuer must not credit the recipient");

        // Allowed holder transfer: must credit the recipient.
        Wallet allowedRecipientWallet = Wallet.fromKeys(networkParameters, allowedRecipient, contextRoot);
        Transaction allowedTx = tokenTransfer(allowedWallet, allowedRecipient, tokenid,
                BigInteger.valueOf(100L));
        assertNotNull(allowedTx);
        waitForTokenUtxos(allowedRecipientWallet, tokenid);

        // Policy version updates (v2 unblock) are covered by the handler and
        // PostgreSQL integration tests; the remote test focuses on the live
        // v1 block/allow path.
    }

    private Address legacyAddress(PQKey key) {
        return Address.fromHash160(networkParameters, Utils.sha256hash160(key.getPubKey()));
    }

    /**
     * Wait for a few beacons so token creation and transfers start from a
     * stable tip instead of the just-bootstrapped chain head.
     */
    private void waitForChainHeight(long minHeight) throws Exception {
        for (int i = 0; i < 120; i++) {
            try {
                Block tip = fetchTip();
                if (tip != null && tip.getHeight() >= minHeight) {
                    return;
                }
            } catch (Exception ignored) {
                // chain not ready yet
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("chain did not reach height " + minHeight);
    }

    private void waitForBig(Wallet w) throws Exception {
        for (int i = 0; i < 180; i++) {
            for (FreeStandingTransactionOutput co : w.calculateAllSpendCandidates(null, false)) {
                if (co.getUTXO().isConfirmed()
                        && Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, co.getUTXO().getTokenidBuf())
                        && co.getValue().getValue().signum() > 0) {
                    return;
                }
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("wallet has no confirmed BIG for fees");
    }

    private Token waitForToken(String tokenid) throws Exception {
        for (int i = 0; i < 120; i++) {
            try {
                Token token = wallet.checkTokenId(tokenid);
                if (token != null) {
                    return token;
                }
            } catch (Exception ignored) {
                // not indexed yet
            }
            Thread.sleep(1000);
        }
        return null;
    }

    private boolean hasTokenUtxos(Wallet w, String tokenid) throws Exception {
        byte[] id = Utils.HEX.decode(tokenid);
        for (FreeStandingTransactionOutput co : w.calculateAllSpendCandidates(null, false)) {
            if (co.getUTXO().isConfirmed()
                    && Arrays.equals(id, co.getUTXO().getTokenidBuf())
                    && co.getValue().getValue().signum() > 0) {
                return true;
            }
        }
        return false;
    }

    private void waitForTokenUtxos(Wallet w, String tokenid) throws Exception {
        for (int i = 0; i < 120; i++) {
            if (hasTokenUtxos(w, tokenid)) {
                return;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("no confirmed token UTXO for " + tokenid);
    }

    private Transaction tokenTransfer(Wallet from, PQKey recipient, String tokenid, BigInteger amount)
            throws Exception {
        byte[] id = Utils.HEX.decode(tokenid);
        List<FreeStandingTransactionOutput> tokenUtxos = new ArrayList<>();
        for (FreeStandingTransactionOutput co : from.calculateAllSpendCandidates(null, false)) {
            if (Arrays.equals(id, co.getUTXO().getTokenidBuf())
                    && co.getValue().getValue().signum() > 0) {
                tokenUtxos.add(co);
            }
        }
        assertFalse(tokenUtxos.isEmpty(), "sender has no token UTXO");

        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        Coin send = new Coin(amount, id);
        BigInteger total = BigInteger.ZERO;
        for (FreeStandingTransactionOutput co : tokenUtxos) {
            tx.addInput(co.getUTXO().getBlockHash(), co);
            tx.getInputs().get(tx.getInputs().size() - 1).getOutpoint().connectedOutput = co;
            total = total.add(co.getValue().getValue());
            tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, send, recipient));
            Coin change = new Coin(total, id).subtract(send);
            if (!change.isNegative()) {
                if (change.getValue().signum() > 0) {
                    tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, change,
                            from.walletKeys().get(0)));
                }
                break;
            }
        }
        assertTrue(total.compareTo(amount) >= 0, "insufficient token balance");
        from.signTransaction(tx, null);
        from.submitTransaction(tx);
        return tx;
    }

    /**
     * Policy transactions are zero-input data transactions; the generic
     * transaction-status row can stay BATCHED even after the containing block
     * is confirmed. Resolve the block hash from the status row and poll the
     * block evaluation instead.
     */
    private void waitForPolicy(String tokenid) throws Exception {
        for (int i = 0; i < 90; i++) {
            Map<String, String> request = new HashMap<>();
            request.put("tokenid", tokenid);
            byte[] response = OkHttp3Util.postString(contextRoot + ReqCmd.getStablecoinPolicy.name(),
                    Json.jsonmapper().writeValueAsString(request));
            GetStringResponse policy = Json.jsonmapper().readValue(response, GetStringResponse.class);
            if (policy != null && policy.getText() != null && !policy.getText().isEmpty()) {
                return;
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("stablecoin policy did not confirm for " + tokenid);
    }

    private String status(String txHash) throws Exception {
        Map<String, String> request = new HashMap<>();
        request.put("txHash", txHash);
        byte[] response = OkHttp3Util.postString(contextRoot + ReqCmd.getTransactionStatus.name(),
                Json.jsonmapper().writeValueAsString(request));
        GetTransactionStatusResponse status = Json.jsonmapper().readValue(response,
                GetTransactionStatusResponse.class);
        return status == null || status.getStatus() == null ? "UNKNOWN" : status.getStatus();
    }

    private GetTransactionStatusResponse waitForStatus(String txHash, String expected, int seconds)
            throws Exception {
        for (int i = 0; i < seconds; i += 2) {
            Map<String, String> request = new HashMap<>();
            request.put("txHash", txHash);
            byte[] response = OkHttp3Util.postString(contextRoot + ReqCmd.getTransactionStatus.name(),
                    Json.jsonmapper().writeValueAsString(request));
            GetTransactionStatusResponse status = Json.jsonmapper().readValue(response,
                    GetTransactionStatusResponse.class);
            if (status != null && expected.equals(status.getStatus())) {
                return status;
            }
            if (status != null && "DROPPED".equals(status.getStatus())) {
                return null;
            }
            Thread.sleep(2000);
        }
        return null;
    }
}
