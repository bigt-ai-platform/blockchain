package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.KeyValue;
import net.bigtai.core.PQKey;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.params.NetworkParameters;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.wallet.Wallet;

/**
 * Remote IT for prediction-market contracts on the L1-order chain
 * ({@code -Dl1.url}, default 8086 — see remote.sh Step 7).
 *
 * <p>Exercises the full path unit tests cannot: contract-event submission
 * (action JSON in {@code ContractEventInfo.offerSystem}), mempool/solidity
 * acceptance, beacon confirmation, engine execution
 * ({@code confirmPredictionExecution}) and the coinbase payout. Scope is the
 * non-timed happy path create -> split -> merge; the resolver/dispute ladder
 * is time-dependent and covered by {@code PredictionEngineTest}.
 */
public class RemotePredictionIT extends RemoteTestBase {

    private static final Logger log = LoggerFactory.getLogger(RemotePredictionIT.class);

    private static final BigInteger SUPPLY = new BigInteger("1000000");
    private static final BigInteger SPLIT_AMOUNT = new BigInteger("100000");
    /** BIG outputs the wallet needs so a contract burn and its fee never share one. */
    private static final int MIN_FEE_OUTPUTS = 4;

    /** Fixed resolver committee (seeds outside the harness's 0x01..0x06 range). */
    private static final byte COMMITTEE_SEED_BASE = 0x21;
    private static final int COMMITTEE_SIZE = 3;

    public RemotePredictionIT() {
        // Prediction markets run on the L1-order node.
        contextRoot = l1Url;
    }

    private static PQKey fixedKey(byte seed) {
        byte[] seedBytes = new byte[32];
        Arrays.fill(seedBytes, seed);
        return PQKey.fromMLDSA(seedBytes);
    }

    private String committeeAddresses() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < COMMITTEE_SIZE; i++) {
            if (i > 0) sb.append(',');
            sb.append(fixedKey((byte) (COMMITTEE_SEED_BASE + i)).toAddressString(networkParameters));
        }
        return sb.toString();
    }

    @Test
    public void testCreateSplitMergeLifecycle() throws Exception {
        // Fresh market per run: random ids so re-runs never inherit a
        // finalized/expired vault state.
        PQKey yesKey = PQKey.createNew();
        PQKey noKey = PQKey.createNew();
        PQKey contractKey = PQKey.createNew();
        String yesId = yesKey.getPublicKeyAsHex();
        String noId = noKey.getPublicKeyAsHex();
        String contractId = contractKey.getPublicKeyAsHex();

        Wallet w = wallet;
        waitForConfirmedBc(w.walletKeys(null).get(0));
        ensureFeeOutputs();

        // 1. YES + NO: fixed supply S, tokenstop (no re-issuance, §2.5).
        createFixedSupplyToken(yesKey, yesId, "PREDYES", SUPPLY);
        createFixedSupplyToken(noKey, noId, "PREDNO", SUPPLY);
        assertTrue(waitFor(() -> tokenBalance(yesId).compareTo(SUPPLY) >= 0
                && tokenBalance(noId).compareTo(SUPPLY) >= 0, 60),
                "operator should hold the full YES+NO supply");

        // 2. Contract token: config key-values only (no amount/token
        //    constraints, so checkContractBase stays permissive).
        long resolutionTimeSec = System.currentTimeMillis() / 1000 + 7 * 24 * 3600;
        createPredictionContract(contractKey, contractId, yesId, noId, resolutionTimeSec);
        assertNotNull(waitForToken(contractId, 60), "contract token should exist on the order chain");

        // 3. create: escrow the pre-minted S YES + S NO into the vault.
        Map<String, BigInteger> createBurns = new LinkedHashMap<>();
        createBurns.put(yesId, SUPPLY);
        createBurns.put(noId, SUPPLY);
        awaitFeeSpendable();
        w.payContractMulti(null, createBurns, yesId, SUPPLY, null, null, contractId,
                "{\"action\":\"create\"}");
        assertTrue(waitFor(() -> tokenBalance(yesId).signum() == 0 && tokenBalance(noId).signum() == 0, 90),
                "create should burn the full YES+NO supply into the vault");

        // 4. split: burn C collateral -> vault pays C YES + C NO.
        BigInteger bcBeforeSplit = totalBc();
        awaitFeeSpendable();
        w.payContractMulti(null, singletonBurn(NetworkParameters.BIGT_AI_TOKENID_STRING, SPLIT_AMOUNT),
                NetworkParameters.BIGT_AI_TOKENID_STRING, SPLIT_AMOUNT, null, null, contractId,
                "{\"action\":\"split\"}");
        assertTrue(waitFor(() -> tokenBalance(yesId).compareTo(SPLIT_AMOUNT) >= 0
                && tokenBalance(noId).compareTo(SPLIT_AMOUNT) >= 0, 90),
                "split should pay out YES+NO from the vault");
        assertEquals(SPLIT_AMOUNT, tokenBalance(yesId), "YES balance after split");
        assertEquals(SPLIT_AMOUNT, tokenBalance(noId), "NO balance after split");
        log.info("split confirmed: YES=NO={} (bc spent {})", SPLIT_AMOUNT, bcBeforeSplit.subtract(totalBc()));

        // 5. merge: burn C YES + C NO -> vault pays C collateral.
        BigInteger bcBeforeMerge = totalBc();
        Map<String, BigInteger> mergeBurns = new LinkedHashMap<>();
        mergeBurns.put(yesId, SPLIT_AMOUNT);
        mergeBurns.put(noId, SPLIT_AMOUNT);
        awaitFeeSpendable();
        w.payContractMulti(null, mergeBurns, yesId, SPLIT_AMOUNT, null, null, contractId,
                "{\"action\":\"merge\"}");
        assertTrue(waitFor(() -> tokenBalance(yesId).signum() == 0 && tokenBalance(noId).signum() == 0, 90),
                "merge should burn the YES+NO pair back into the vault");
        // Payout of SPLIT_AMOUNT minus the merge fee tx (FEE_DEFAULT = 1000).
        BigInteger mergeTarget = bcBeforeMerge.add(SPLIT_AMOUNT).subtract(BigInteger.valueOf(5000));
        // The merge fee tx spends a large BIG input; until it confirms that
        // input is spend-pending and getBalance() excludes it, so a single
        // immediate sample can show the pre-merge balance minus the collateral.
        assertTrue(waitFor(() -> totalBc().compareTo(mergeTarget) >= 0, 90),
                "merge should return the collateral (balance " + totalBc() + " vs before " + bcBeforeMerge + ")");
        log.info("merge confirmed: collateral returned (bc {} -> {})", bcBeforeMerge, totalBc());
    }

    /**
     * Phase 4: a staked-optimistic market (no committee) accepts the config
     * on-chain and runs the same create/split path; the engine resolves it via
     * the bonded propose/challenge/vote ladder (covered by PredictionEngineTest).
     */
    @Test
    public void testStakedMarketCreateSplit() throws Exception {
        PQKey yesKey = PQKey.createNew();
        PQKey noKey = PQKey.createNew();
        PQKey contractKey = PQKey.createNew();
        String yesId = yesKey.getPublicKeyAsHex();
        String noId = noKey.getPublicKeyAsHex();
        String contractId = contractKey.getPublicKeyAsHex();

        Wallet w = wallet;
        waitForConfirmedBc(w.walletKeys(null).get(0));
        ensureFeeOutputs();

        createFixedSupplyToken(yesKey, yesId, "SPREDYES", SUPPLY);
        createFixedSupplyToken(noKey, noId, "SPREDNO", SUPPLY);
        assertTrue(waitFor(() -> tokenBalance(yesId).compareTo(SUPPLY) >= 0
                && tokenBalance(noId).compareTo(SUPPLY) >= 0, 60), "operator should hold the full supply");

        long resolutionTimeSec = System.currentTimeMillis() / 1000 + 7 * 24 * 3600;
        createPredictionContract(contractKey, contractId, yesId, noId, resolutionTimeSec, true);
        Token contract = waitForToken(contractId, 60);
        assertNotNull(contract, "staked contract token should exist");
        assertEquals("staked", contractValue(contract, "oracle"), "contract should declare the staked oracle");

        Map<String, BigInteger> createBurns = new LinkedHashMap<>();
        createBurns.put(yesId, SUPPLY);
        createBurns.put(noId, SUPPLY);
        awaitFeeSpendable();
        w.payContractMulti(null, createBurns, yesId, SUPPLY, null, null, contractId,
                "{\"action\":\"create\"}");
        assertTrue(waitFor(() -> tokenBalance(yesId).signum() == 0 && tokenBalance(noId).signum() == 0, 90),
                "create should escrow the full YES+NO supply");

        awaitFeeSpendable();
        w.payContractMulti(null, singletonBurn(NetworkParameters.BIGT_AI_TOKENID_STRING, SPLIT_AMOUNT),
                NetworkParameters.BIGT_AI_TOKENID_STRING, SPLIT_AMOUNT, null, null, contractId,
                "{\"action\":\"split\"}");
        assertTrue(waitFor(() -> tokenBalance(yesId).compareTo(SPLIT_AMOUNT) >= 0
                && tokenBalance(noId).compareTo(SPLIT_AMOUNT) >= 0, 90), "staked split should pay out YES+NO");
        log.info("staked market split confirmed: YES=NO={}", SPLIT_AMOUNT);
    }

    /**
     * Phase 5: a multi-outcome market (N winner-take-all tokens) runs the same
     * complete-set path as a binary market: create escrows S of every outcome,
     * split of C collateral mints C of every outcome, and merge burns a full
     * complete set back to C collateral.
     */
    @Test
    public void testMultiOutcomeCreateSplitMerge() throws Exception {
        PQKey yesKey = PQKey.createNew();
        PQKey aKey = PQKey.createNew();
        PQKey bKey = PQKey.createNew();
        PQKey contractKey = PQKey.createNew();
        String yesId = yesKey.getPublicKeyAsHex();
        String aId = aKey.getPublicKeyAsHex();
        String bId = bKey.getPublicKeyAsHex();
        String contractId = contractKey.getPublicKeyAsHex();
        List<String> outcomes = Arrays.asList(yesId, aId, bId);

        Wallet w = wallet;
        waitForConfirmedBc(w.walletKeys(null).get(0));
        ensureFeeOutputs();

        createFixedSupplyToken(yesKey, yesId, "MPREDA", SUPPLY);
        createFixedSupplyToken(aKey, aId, "MPREDB", SUPPLY);
        createFixedSupplyToken(bKey, bId, "MPREDC", SUPPLY);
        assertTrue(waitFor(() -> tokenBalance(yesId).compareTo(SUPPLY) >= 0
                && tokenBalance(aId).compareTo(SUPPLY) >= 0 && tokenBalance(bId).compareTo(SUPPLY) >= 0, 60),
                "operator should hold the full supply of all three outcomes");

        long resolutionTimeSec = System.currentTimeMillis() / 1000 + 7 * 24 * 3600;
        createMultiOutcomeContract(contractKey, contractId, outcomes, resolutionTimeSec);
        Token contract = waitForToken(contractId, 60);
        assertNotNull(contract, "multi-outcome contract token should exist");
        assertEquals(String.join(",", outcomes), contractValue(contract, "outcomeTokenids"),
                "contract should declare the ordered outcome list");

        // create: escrow S of every outcome into the vault
        Map<String, BigInteger> createBurns = new LinkedHashMap<>();
        for (String outcome : outcomes) createBurns.put(outcome, SUPPLY);
        awaitFeeSpendable();
        w.payContractMulti(null, createBurns, yesId, SUPPLY, null, null, contractId, "{\"action\":\"create\"}");
        assertTrue(waitFor(() -> outcomes.stream().allMatch(o -> {
            try {
                return tokenBalance(o).signum() == 0;
            } catch (Exception e) {
                return false;
            }
        }), 90), "create should burn the full supply of every outcome into the vault");

        // split: burn C collateral -> vault pays C of EACH outcome
        awaitFeeSpendable();
        w.payContractMulti(null, singletonBurn(NetworkParameters.BIGT_AI_TOKENID_STRING, SPLIT_AMOUNT),
                NetworkParameters.BIGT_AI_TOKENID_STRING, SPLIT_AMOUNT, null, null, contractId,
                "{\"action\":\"split\"}");
        assertTrue(waitFor(() -> outcomes.stream().allMatch(o -> {
            try {
                return tokenBalance(o).compareTo(SPLIT_AMOUNT) >= 0;
            } catch (Exception e) {
                return false;
            }
        }), 90), "split should pay out every outcome from the vault");
        for (String outcome : outcomes) {
            assertEquals(SPLIT_AMOUNT, tokenBalance(outcome), "outcome balance after split");
        }

        // merge: burn C of every outcome (a complete set) -> vault pays C collateral
        BigInteger bcBeforeMerge = totalBc();
        Map<String, BigInteger> mergeBurns = new LinkedHashMap<>();
        for (String outcome : outcomes) mergeBurns.put(outcome, SPLIT_AMOUNT);
        awaitFeeSpendable();
        w.payContractMulti(null, mergeBurns, yesId, SPLIT_AMOUNT, null, null, contractId, "{\"action\":\"merge\"}");
        assertTrue(waitFor(() -> outcomes.stream().allMatch(o -> {
            try {
                return tokenBalance(o).signum() == 0;
            } catch (Exception e) {
                return false;
            }
        }), 90), "merge should burn the complete set back into the vault");
        BigInteger mergeTarget = bcBeforeMerge.add(SPLIT_AMOUNT).subtract(BigInteger.valueOf(5000));
        assertTrue(waitFor(() -> totalBc().compareTo(mergeTarget) >= 0, 90),
                "merge should return the collateral (balance " + totalBc() + " vs before " + bcBeforeMerge + ")");
        log.info("multi-outcome merge confirmed: collateral returned (bc {} -> {})", bcBeforeMerge, totalBc());
    }

    private static String contractValue(Token token, String key) {
        if (token == null || token.getTokenKeyValues() == null) return null;
        for (KeyValue kv : token.getTokenKeyValues().getKeyvalues()) {
            if (key.equals(kv.getKey())) return kv.getValue();
        }
        return null;
    }

    private void createFixedSupplyToken(PQKey issuer, String tokenId, String name, BigInteger supply)
            throws Exception {
        Token existing = getToken(tokenId);
        if (existing != null) {
            log.info("reusing token {} ({})", name, tokenId);
            return;
        }
        awaitFeeSpendable();
        // increment=false -> tokenstop=true: fixed supply, no re-issuance.
        Block block = createToken(issuer, name, 0, "", "prediction test token", supply, false, null,
                TokenType.token.ordinal(), tokenId, wallet);
        assertNotNull(block, "createToken should return a block for " + name);
        wallet.multiSign(tokenId, wallet.walletKeys(null).get(0), aesKey);
        log.info("token {} created (supply {}, tokenstop)", name, supply);
    }

    private void createPredictionContract(PQKey issuer, String contractId, String yesId, String noId,
            long resolutionTimeSec) throws Exception {
        createPredictionContract(issuer, contractId, yesId, noId, resolutionTimeSec, false);
    }

    private void createPredictionContract(PQKey issuer, String contractId, String yesId, String noId,
            long resolutionTimeSec, boolean staked) throws Exception {
        if (getToken(contractId) != null) {
            log.info("reusing contract token {}", contractId);
            return;
        }
        TokenKeyValues tokenKeyValues = new TokenKeyValues();
        addKv(tokenKeyValues, "classname", "net.bigtai.server.service.PredictionContract");
        addKv(tokenKeyValues, "S", SUPPLY.toString());
        addKv(tokenKeyValues, "collateralTokenid", NetworkParameters.BIGT_AI_TOKENID_STRING);
        addKv(tokenKeyValues, "yesTokenid", yesId);
        addKv(tokenKeyValues, "noTokenid", noId);
        addKv(tokenKeyValues, "question", "will the prediction IT pass?");
        addKv(tokenKeyValues, "resolutionTimeSec", String.valueOf(resolutionTimeSec));
        addKv(tokenKeyValues, "disputeWindowSec", "300");
        addKv(tokenKeyValues, "autoInvalidSec", "86400");
        addKv(tokenKeyValues, "disputeBond", "0");
        if (staked) {
            // phase 4: permissionless optimistic oracle — no committee
            addKv(tokenKeyValues, "oracle", "staked");
            addKv(tokenKeyValues, "proposalBond", "1000");
            addKv(tokenKeyValues, "voteWindowSec", "300");
        } else {
            addKv(tokenKeyValues, "committee", committeeAddresses());
        }

        Token token = Token.buildSimpleTokenInfo(true, net.bigtai.core.Sha256Hash.ZERO_HASH, contractId,
                "PREDICT", "prediction market contract", 1, 0, BigInteger.ZERO, true, tokenKeyValues, null, "", "",
                TokenType.contract.ordinal(), 0, "", "");
        List<net.bigtai.core.MultiSignAddress> addresses = new ArrayList<>();
        addresses.add(new net.bigtai.core.MultiSignAddress(contractId, "", issuer.getPublicKeyAsHex()));
        awaitFeeSpendable();
        Block block = wallet.createToken(issuer, "", false, token, addresses, issuer.getPubKey(),
                new net.bigtai.core.MemoInfo("coinbase"));
        assertNotNull(block, "contract token creation should return a block");
        wallet.multiSign(contractId, wallet.walletKeys(null).get(0), aesKey);
        log.info("prediction contract token created: {} (oracle={})", contractId, staked ? "staked" : "committee");
    }

    private void createMultiOutcomeContract(PQKey issuer, String contractId, List<String> outcomes,
            long resolutionTimeSec) throws Exception {
        if (getToken(contractId) != null) {
            log.info("reusing contract token {}", contractId);
            return;
        }
        TokenKeyValues tokenKeyValues = new TokenKeyValues();
        addKv(tokenKeyValues, "classname", "net.bigtai.server.service.PredictionContract");
        addKv(tokenKeyValues, "S", SUPPLY.toString());
        addKv(tokenKeyValues, "collateralTokenid", NetworkParameters.BIGT_AI_TOKENID_STRING);
        addKv(tokenKeyValues, "outcomeTokenids", String.join(",", outcomes));
        addKv(tokenKeyValues, "question", "which multi-outcome IT wins?");
        addKv(tokenKeyValues, "resolutionTimeSec", String.valueOf(resolutionTimeSec));
        addKv(tokenKeyValues, "disputeWindowSec", "300");
        addKv(tokenKeyValues, "autoInvalidSec", "86400");
        addKv(tokenKeyValues, "disputeBond", "0");
        addKv(tokenKeyValues, "committee", committeeAddresses());

        Token token = Token.buildSimpleTokenInfo(true, net.bigtai.core.Sha256Hash.ZERO_HASH, contractId,
                "MPREDICT", "multi-outcome prediction market contract", 1, 0, BigInteger.ZERO, true, tokenKeyValues,
                null, "", "", TokenType.contract.ordinal(), 0, "", "");
        List<net.bigtai.core.MultiSignAddress> addresses = new ArrayList<>();
        addresses.add(new net.bigtai.core.MultiSignAddress(contractId, "", issuer.getPublicKeyAsHex()));
        awaitFeeSpendable();
        Block block = wallet.createToken(issuer, "", false, token, addresses, issuer.getPubKey(),
                new net.bigtai.core.MemoInfo("coinbase"));
        assertNotNull(block, "multi-outcome contract token creation should return a block");
        wallet.multiSign(contractId, wallet.walletKeys(null).get(0), aesKey);
        log.info("multi-outcome prediction contract token created: {} ({} outcomes)", contractId, outcomes.size());
    }

    private static void addKv(TokenKeyValues kvs, String key, String value) {
        KeyValue kv = new KeyValue();
        kv.setKey(key);
        kv.setValue(value);
        kvs.addKeyvalue(kv);
    }

    private static Map<String, BigInteger> singletonBurn(String tokenid, BigInteger amount) {
        Map<String, BigInteger> m = new LinkedHashMap<>();
        m.put(tokenid, amount);
        return m;
    }

    private Token getToken(String idcom) throws Exception {
        try {
            return wallet.checkTokenId(idcom);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Every submission pays its fee by spending the wallet's BIG output and
     * receiving the change back. On the deployed chain a block (and therefore
     * that change) lands seconds later, so the next submission must wait for a
     * spendable BIG output — feeTransaction otherwise sees 0 candidates and
     * fails with {@code InsufficientMoney}. The local harness masks this with
     * ~100 ms micro-batches.
     */
    private void awaitFeeSpendable() throws Exception {
        assertTrue(waitFor(() -> wallet.calculateAllSpendCandidates(null, false).stream()
                .anyMatch(o -> Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, o.getUTXO().getTokenidBuf())), 60),
                "wallet has no spendable BIG output for the fee (the previous change is still unconfirmed)");
    }

    /**
     * {@code payContractMulti} hands ONE coin snapshot to both the burn tx and
     * its fee tx, and {@code Wallet.feeTransaction} skips the outpoint the burn
     * just spent — so the fee must come from a DIFFERENT BIG output. The local
     * harness mints the test wallet many outputs; on a deployed chain the wallet
     * is funded by a bridge peg-in, which mints exactly ONE. Split it into
     * {@link #MIN_FEE_OUTPUTS} outputs once (no-op afterwards), otherwise the
     * split/merge steps fail with {@code InsufficientMoney ... outputs size= 1}.
     */
    private void ensureFeeOutputs() throws Exception {
        BigInteger fee = Coin.FEE_DEFAULT.getValue();
        for (int attempt = 0; attempt < 30; attempt++) {
            List<FreeStandingTransactionOutput> bigs = new ArrayList<>();
            for (FreeStandingTransactionOutput o : wallet.calculateAllSpendCandidates(null, false)) {
                if (Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, o.getUTXO().getTokenidBuf()))
                    bigs.add(o);
            }
            if (bigs.size() >= MIN_FEE_OUTPUTS) return;
            if (bigs.isEmpty()) {
                log.warn("no BIG output to split — the wallet is unfunded on this chain");
                return;
            }
            FreeStandingTransactionOutput src = bigs.get(0);
            for (FreeStandingTransactionOutput o : bigs) {
                if (o.getUTXO().getValue().getValue()
                        .compareTo(src.getUTXO().getValue().getValue()) > 0) src = o;
            }
            int n = MIN_FEE_OUTPUTS;
            BigInteger part = src.getValue().getValue()
                    .subtract(fee.multiply(BigInteger.valueOf(n)))
                    .divide(BigInteger.valueOf(n));
            if (part.compareTo(fee.multiply(BigInteger.valueOf(4))) <= 0) {
                log.warn("BIG output too small to split ({} sat) — leaving it as is", src.getValue());
                return;
            }
            Transaction tx = new Transaction(networkParameters);
            tx.setVersion(PQConstants.TX_PQ_VERSION);
            tx.addInput(src.getUTXO().getBlockHash(), src);
            tx.getInputs().get(0).getOutpoint().connectedOutput = src;
            PQKey self = wallet.walletKeys(null).get(0);
            for (int i = 0; i < n; i++) {
                tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx,
                        new Coin(part, NetworkParameters.BIGT_AI_TOKENID), self));
            }
            wallet.signTransaction(tx, null);
            wallet.submitTransaction(tx);
            log.info("splitting one BIG output ({} sat) into {} fee outputs of {} sat",
                    src.getValue().getValue(), n, part);
            Thread.sleep(5000);
        }
        log.warn("could not confirm enough BIG fee outputs — the suite may fail on a shared burn+fee snapshot");
    }

    private BigInteger tokenBalance(String tokenId) throws Exception {
        byte[] token = Utils.HEX.decode(tokenId);
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : getBalance(false, wallet.walletKeys(null))) {
            if (Arrays.equals(token, u.getValue().getTokenid()))
                sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    private BigInteger totalBc() throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : getBalance(false, wallet.walletKeys(null))) {
            if (Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, u.getValue().getTokenid()))
                sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    private Token waitForToken(String tokenId, int attempts) throws Exception {
        for (int i = 0; i < attempts; i++) {
            Token t = getToken(tokenId);
            if (t != null) return t;
            Thread.sleep(2000);
        }
        return null;
    }

    @FunctionalInterface
    private interface Check {
        boolean ok() throws Exception;
    }

    private boolean waitFor(Check check, int attempts) throws Exception {
        for (int i = 0; i < attempts; i++) {
            if (check.ok()) return true;
            Thread.sleep(2000);
        }
        return false;
    }
}
