import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Address;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.KeyBundle;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.params.MainNetParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.GetBalancesResponse;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

/**
 * SocialFundTool — fund the L1 SOCIAL chain from an exported PQ wallet
 * (v1.json style) and make the l1-social-server pair validators.
 *
 * <p>Chain model: L1-social (chainId "SOCIAL") does NOT mint bc in genesis
 * (genesisMintsBIG=false). BIG reaches it only via a vault peg-in: the funding
 * wallet locks a whole confirmed L0 UTXO to the vault script (single-key mode:
 * P2PKH to the vault pubkey) for chainId SOCIAL and beneficiary = the same
 * wallet's pubkey hash; the l1-social node's PegInWatcherService mints the
 * wrapped amount 1:1 on the SOCIAL store, after which the node can stakeDeposit
 * + activateValidator.
 *
 * <p>Phases (argv[1]):
 * <ul>
 * <li>preflight   <sat>            read-only: print wallet/address, confirmed
 *                                  spendable bc UTXOs, total, and whether an
 *                                  exact <sat> UTXO exists (abort code 2 if the
 *                                  wallet is unusable / not funded).</li>
 * <li>split       <sat>            ensure an exact <sat> self-UTXO exists
 *                                  (self-transfer if only larger UTXOs exist).</li>
 * <li>pegin       <sat>            lock the exact <sat> UTXO to the vault for
 *                                  chainId SOCIAL (beneficiary = wallet pubkey).</li>
 * <li>stake       <sat>            wait for the SOCIAL node(s) to mint, then
 *                                  stakeDeposit + activateValidator on each URL
 *                                  in SOCIAL_URLS (needs API_KEY).</li>
 * </ul>
 *
 * <p>Env: L0_URL (default https://eu1.bigtangle.org), SOCIAL_URLS (space list,
 * default https://socialeu1.bigtangle.org https://socialeu2.bigtangle.org),
 * API_KEY (X-Api-Key for stake/activate).
 *
 * <p>Runs as a single-file java source against the unpacked layer0 exec jar
 * (see prod-social-fund.sh).
 */
public class SocialFundTool {
    private static final String CHAIN_ID = System.getenv("CHAIN_ID") == null || System.getenv("CHAIN_ID").isEmpty()
            ? "SOCIAL" : System.getenv("CHAIN_ID");
    private static final BigInteger SAT_PER_BIG = BigInteger.TEN.pow(
            NetworkParameters.BIGT_AI_DECIMAL); // 1 BIG = 10^6 sat

    private final NetworkParameters params;
    private final PQKey key;
    private final Address addr;
    private final String pubkeyHex;

    private SocialFundTool(NetworkParameters params, PQKey key, Address addr) {
        this.params = params;
        this.key = key;
        this.addr = addr;
        this.pubkeyHex = Utils.HEX.encode(key.getPubKey());
    }

    // ---- JSON wallet load ----------------------------------------------------
    @SuppressWarnings("unchecked")
    private static SocialFundTool loadWallet(String walletJson, NetworkParameters params) throws Exception {
        ObjectMapper m = Json.jsonmapper();
        Map<String, Object> root = m.readValue(new java.io.File(walletJson), Map.class);
        if (root.containsKey("cipher") && root.containsKey("kdf")) {
            // Encrypted validator keystore (pass.md); password from VALIDATOR_KEYSTORE_PASSWORD_FILE.
            char[] password = net.bigtai.crypto.ValidatorKeyStore.readPassword(
                    "Keystore password: ", "VALIDATOR_KEYSTORE_PASSWORD_FILE");
            byte[] seed = net.bigtai.crypto.ValidatorKeyStore.read(java.nio.file.Path.of(walletJson), password);
            try {
                PQKey key = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
                return new SocialFundTool(params, key, Address.fromHash160(params, key.getPubKeyHash()));
            } finally {
                java.util.Arrays.fill(seed, (byte) 0);
                java.util.Arrays.fill(password, '\0');
            }
        }
        List<Map<String, Object>> keys = (List<Map<String, Object>>) root.get("keys");
        if (keys == null || keys.isEmpty()) {
            throw new IllegalArgumentException("wallet has no keys[]");
        }
        Map<String, Object> k = keys.get(0);
        String keyType = String.valueOf(k.get("keyType"));
        if (!"PQ".equals(keyType)) {
            throw new IllegalArgumentException("unsupported keyType " + keyType + " (only PQ wallets)");
        }
        byte[] pubPrefixed = Utils.HEX.decode(String.valueOf(k.get("pubkey")));
        byte[] bundleBytes = pubPrefixed.length > 0 && (pubPrefixed[0] & 0xFF) == 0x05
                ? java.util.Arrays.copyOfRange(pubPrefixed, 1, pubPrefixed.length)
                : pubPrefixed;
        KeyBundle bundle = KeyBundle.deserialize(bundleBytes);
        byte[] priv = Utils.HEX.decode(String.valueOf(k.get("privateKey")));
        // privateKey = [u32 mlLen][mlPriv][u32 slhLen][slhPriv] (encodePrivateKeys)
        int mlLen = ((priv[0] & 0xFF) << 24) | ((priv[1] & 0xFF) << 16)
                | ((priv[2] & 0xFF) << 8) | (priv[3] & 0xFF);
        byte[] mlPriv = java.util.Arrays.copyOfRange(priv, 4, 4 + mlLen);
        int off = 4 + mlLen;
        int slhLen = ((priv[off] & 0xFF) << 24) | ((priv[off + 1] & 0xFF) << 16)
                | ((priv[off + 2] & 0xFF) << 8) | (priv[off + 3] & 0xFF);
        byte[] slhPriv = off + 4 + slhLen <= priv.length
                ? java.util.Arrays.copyOfRange(priv, off + 4, off + 4 + slhLen) : null;
        PQKey key = PQKey.fromPrivateKeyBundle(mlPriv, slhPriv, bundle);
        Address addr = Address.fromHash160(params, key.getPubKeyHash());
        return new SocialFundTool(params, key, addr);
    }

    // ---- L0 API ---------------------------------------------------------------
    private String l0Url() {
        String u = System.getenv("L0_URL");
        return (u == null || u.isEmpty() ? "https://eu1.bigtangle.org" : u).replaceAll("/+$", "") + "/";
    }

    private List<String> socialUrls() {
        String u = System.getenv("SOCIAL_URLS");
        String d = "https://socialeu1.bigtangle.org https://socialeu2.bigtangle.org";
        List<String> out = new ArrayList<>();
        for (String s : (u == null || u.isEmpty() ? d : u).trim().split("\\s+")) {
            if (!s.isEmpty()) out.add(s.replaceAll("/+$", ""));
        }
        return out;
    }

    private String apiKey() {
        return System.getenv("API_KEY") == null ? "" : System.getenv("API_KEY");
    }

    private List<UTXO> spendableBc() throws Exception {
        ObjectMapper m = Json.jsonmapper();
        byte[] resp = OkHttp3Util.postString(l0Url() + "getBalances",
                m.writeValueAsString(List.of(Utils.HEX.encode(key.getPubKeyHash()))));
        GetBalancesResponse bal = m.readValue(resp, GetBalancesResponse.class);
        List<UTXO> out = new ArrayList<>();
        for (UTXO u : bal.getOutputs()) {
            if (u == null || u.getValue() == null || u.isSpent() || !u.isConfirmed()) continue;
            if (java.util.Arrays.equals(u.getValue().getTokenid(), NetworkParameters.BIGT_AI_TOKENID)) {
                out.add(u);
            }
        }
        return out;
    }

    private UTXO exactUtxo(List<UTXO> utxos, BigInteger sat) {
        for (UTXO u : utxos) {
            if (u.getValue().getValue().compareTo(sat) == 0) return u;
        }
        return null;
    }

    // ---- phases ----------------------------------------------------------------
    private void preflight(BigInteger sat) throws Exception {
        System.out.println("ADDRESS=" + addr.toBase58());
        System.out.println("PUBKEY=" + pubkeyHex);
        System.out.println("VAULT_ADDR=" + addr.toBase58() + " (single-key vault = wallet pubkey)");
        System.out.println("L0=" + l0Url());
        System.out.println("TARGET_SAT=" + sat);
        List<UTXO> utxos = spendableBc();
        BigInteger total = BigInteger.ZERO;
        for (UTXO u : utxos) {
            total = total.add(u.getValue().getValue());
        }
        System.out.println("CONFIRMED_BC_UTXOS=" + utxos.size());
        System.out.println("CONFIRMED_BC_TOTAL_SAT=" + total);
        System.out.println("EXACT_UTXO=" + (exactUtxo(utxos, sat) != null ? "yes" : "no"));
        System.out.println("SUITABLE=" + (utxos.isEmpty() ? "NO" : (exactUtxo(utxos, sat) != null ? "EXACT" : "SPLIT")));
        if (utxos.isEmpty() || total.compareTo(sat) < 0) {
            System.err.println("ABORT: wallet has no confirmed spendable bc >= target on " + l0Url());
            System.exit(2);
        }
    }

    /** Ensure a confirmed UTXO of exactly `sat` exists at the wallet address. */
    private void split(BigInteger sat) throws Exception {
        List<UTXO> utxos = spendableBc();
        if (exactUtxo(utxos, sat) != null) {
            System.out.println("EXACT_UTXO_ALREADY_PRESENT");
            return;
        }
        UTXO source = null;
        for (UTXO u : utxos) { // largest first
            if (u.getValue().getValue().compareTo(sat) > 0) {
                if (source == null || u.getValue().getValue().compareTo(source.getValue().getValue()) > 0) {
                    source = u;
                }
            }
        }
        if (source == null) {
            System.err.println("ABORT: no UTXO larger than target to split");
            System.exit(2);
        }
        BigInteger fee = Coin.FEE_DEFAULT.getValue();
        BigInteger change = source.getValue().getValue().subtract(sat).subtract(fee);
        if (change.signum() < 0) {
            System.err.println("ABORT: cannot afford fee on split (need UTXO > target + fee)");
            System.exit(2);
        }
        Transaction tx = new Transaction(params);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        TransactionInput in = tx.addInput(source.getBlockHash(), source.getTxHash(), source.getIndex(),
                source.getScript() == null ? new Script(new byte[0]) : source.getScript());
        tx.addOutput(new Coin(sat, NetworkParameters.BIGT_AI_TOKENID), addr);
        tx.addOutput(new Coin(change, NetworkParameters.BIGT_AI_TOKENID), addr);
        signInput(tx, in, source.getScript(), 0);
        submit(tx);
        System.out.println("SPLIT_TXID=" + tx.getHashAsString());
    }

    private UTXO waitExact(BigInteger sat, int tries) throws Exception {
        for (int i = 0; i < tries; i++) {
            UTXO u = exactUtxo(spendableBc(), sat);
            if (u != null) return u;
            Thread.sleep(3000);
        }
        return null;
    }

    private void pegin(BigInteger sat) throws Exception {
        UTXO source = waitExact(sat, 40);
        if (source == null) {
            System.err.println("ABORT: exact " + sat + " UTXO never confirmed (run split first / wait longer)");
            System.exit(2);
        }
        // Beneficiary of the L1 mint defaults to the wallet itself (v1 pubkey).
        // BENEFICIARY_PUBKEY overrides it (e.g. a SOCIAL validator seed pubkey).
        PQKey beneficiary = key;
        String b = System.getenv("BENEFICIARY_PUBKEY");
        if (b != null && !b.isEmpty()) {
            beneficiary = PQKey.fromPublicOnly(Utils.HEX.decode(b));
            System.out.println("BENEFICIARY="
                    + Address.fromHash160(params, Utils.sha256hash160(beneficiary.getPubKey())).toBase58());
        }
        // Single-key vault script == P2PKH to the wallet pubkey (wallet == vault).
        Transaction tx = new Transaction(params);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(Address.fromHash160(params,
                Utils.sha256hash160(beneficiary.getPubKey())).getHash160());
        tx.setDataClassName("PegInInfo");
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", CHAIN_ID)));
        tx.addInput(source.getBlockHash(), new net.bigtai.wallet.FreeStandingTransactionOutput(params, source));
        tx.getInputs().get(0).getOutpoint().connectedOutput =
                new net.bigtai.wallet.FreeStandingTransactionOutput(params, source);
        Script vault = l0VaultScript();
        if (vault != null) {
            System.out.println("VAULT_SCRIPT=" + Utils.HEX.encode(vault.getProgram()).substring(0, 24) + "... (from L0 getBridgeInfo)");
            tx.addOutput(new net.bigtai.core.TransactionOutput(params, tx, source.getValue(), vault.getProgram()));
        } else {
            tx.addOutput(source.getValue(), addr); // legacy: wallet == vault
        }
        signInput(tx, tx.getInputs().get(0), source.getScript(), 0);
        byte[] resp = OkHttp3Util.post(l0Url() + "processPegIn", tx.bitcoinSerialize());
        System.out.println("PEGIN_RESP=" + new String(resp, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' '));
        System.out.println("PEGIN_TXID=" + tx.getHashAsString());
        System.out.println("PEGIN_AMOUNT_SAT=" + source.getValue().getValue());
    }

    /** The bridge vault script: single-key P2PKH from VAULT_PUBKEY, else L0 getBridgeInfo, else null. */
    @SuppressWarnings("unchecked")
    private Script l0VaultScript() {
        String vaultPub = System.getenv("VAULT_PUBKEY");
        if (vaultPub != null && !vaultPub.isEmpty()) {
            return ScriptBuilder.createOutputScript(
                    Address.fromHash160(params, Utils.sha256hash160(Utils.HEX.decode(vaultPub.trim()))));
        }
        try {
            byte[] resp = OkHttp3Util.postString(l0Url() + "getBridgeInfo", "{}");
            Map<String, Object> info = Json.jsonmapper().readValue(resp, Map.class);
            Object hex = info.get("vaultScriptHex");
            return hex == null ? null : new Script(Utils.HEX.decode(String.valueOf(hex)));
        } catch (Exception e) {
            return null;
        }
    }

    /** Send `sat` to a base58 address (plain L0 transfer), change back to self. */
    private void give(String toB58, BigInteger sat) throws Exception {
        List<UTXO> utxos = spendableBc();
        BigInteger fee = Coin.FEE_DEFAULT.getValue();
        UTXO src = null;
        for (UTXO u : utxos) {
            BigInteger need = sat.add(fee);
            if (u.getValue().getValue().compareTo(need) >= 0
                    && (src == null || u.getValue().getValue().compareTo(src.getValue().getValue()) < 0)) {
                src = u; // smallest sufficient UTXO
            }
        }
        if (src == null) {
            System.err.println("ABORT: no UTXO >= amount+fee to send from");
            System.exit(2);
        }
        BigInteger change = src.getValue().getValue().subtract(sat).subtract(fee);
        Address to = Address.fromBase58(params, toB58);
        Transaction tx = new Transaction(params);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        TransactionInput in = tx.addInput(src.getBlockHash(), src.getTxHash(), src.getIndex(),
                src.getScript() == null ? new Script(new byte[0]) : src.getScript());
        tx.addOutput(new Coin(sat, NetworkParameters.BIGT_AI_TOKENID), to);
        if (change.signum() > 0) {
            tx.addOutput(new Coin(change, NetworkParameters.BIGT_AI_TOKENID), addr);
        }
        signInput(tx, in, src.getScript(), 0);
        submit(tx);
        System.out.println("GIVE_TXID=" + tx.getHashAsString());
        System.out.println("GIVE_TO=" + toB58 + " SAT=" + sat);
    }

    /**
     * Destroy one output on `url` by paying its full value to OP_RETURN (fee-free
     * chains only). Not a peg-out: L0 releases only on anchor-embedded burns.
     */
    private void burn(String url, String blockHash, int index, String memo) throws Exception {
        ObjectMapper m = Json.jsonmapper();
        String base = url.replaceAll("/+$", "") + "/";
        byte[] resp = OkHttp3Util.postString(base + "getBalances",
                m.writeValueAsString(List.of(Utils.HEX.encode(key.getPubKeyHash()))));
        UTXO src = null;
        for (UTXO u : m.readValue(resp, GetBalancesResponse.class).getOutputs()) {
            if (u != null && !u.isSpent() && u.isConfirmed() && u.getIndex() == index
                    && u.getBlockHash().toString().equals(blockHash)) {
                src = u;
            }
        }
        if (src == null) {
            System.err.println("ABORT: no unspent confirmed output " + blockHash + ":" + index + " for " + addr);
            System.exit(2);
        }
        Transaction tx = new Transaction(params);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        TransactionInput in = tx.addInput(src.getBlockHash(), src.getTxHash(), src.getIndex(),
                src.getScript() == null ? new Script(new byte[0]) : src.getScript());
        tx.addOutput(new net.bigtai.core.TransactionOutput(params, tx, src.getValue(),
                ScriptBuilder.createOpReturnScript(memo.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getProgram()));
        signInput(tx, in, src.getScript(), 0);
        submit(base, tx);
        System.out.println("BURN_TXID=" + tx.getHashAsString() + " SAT=" + src.getValue().getValue());
    }

    /**
     * Wait until {@code pubkeyHex} holds {@code sat} BIG on {@code url}, without
     * staking. Used by the ORDER reset init-setup: it proves the L0 peg-in was
     * minted on the fresh L1 before the operator stakes the validators.
     */
    private void waitmint(String url, String pubkeyHex, BigInteger sat, int timeoutSec) throws Exception {
        ObjectMapper m = Json.jsonmapper();
        String base = url.replaceAll("/+$", "") + "/";
        String hashHex = Utils.HEX.encode(Utils.sha256hash160(Utils.HEX.decode(pubkeyHex)));
        System.out.println("WAITMINT pubkeyHash=" + hashHex + " sat=" + sat + " on " + base);
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutSec) * 1000L;
        while (System.currentTimeMillis() < deadline) {
            byte[] resp = OkHttp3Util.postString(base + "getBalances", m.writeValueAsString(List.of(hashHex)));
            GetBalancesResponse bal = m.readValue(resp, GetBalancesResponse.class);
            BigInteger total = BigInteger.ZERO;
            for (UTXO x : bal.getOutputs()) {
                if (x == null || x.getValue() == null || x.isSpent() || !x.isConfirmed()) continue;
                if (java.util.Arrays.equals(x.getValue().getTokenid(), NetworkParameters.BIGT_AI_TOKENID)) {
                    total = total.add(x.getValue().getValue());
                }
            }
            System.out.println("  balance_sat=" + total);
            if (total.compareTo(sat) >= 0) {
                System.out.println("MINTED_SAT=" + total);
                return;
            }
            Thread.sleep(4000);
        }
        System.err.println("ABORT: " + hashHex + " never reached " + sat + " sat on " + base
                + " within " + timeoutSec + "s — check bridge.active + vault pubkey + anchor.l0Url on the ORDER nodes");
        System.exit(3);
    }

    /** Wait for `pubkeyHex` to hold >= sat on `url`, then stakeDeposit + activateValidator. */
    private void stakenode(String url, String pubkeyHex, BigInteger sat) throws Exception {
        ObjectMapper m = Json.jsonmapper();
        String base = url.replaceAll("/+$", "") + "/";
        byte[] rawPub = Utils.HEX.decode(pubkeyHex);
        String hashHex = Utils.HEX.encode(Utils.sha256hash160(rawPub));
        String pubkeyHashAddr = Address.fromHash160(params, Utils.sha256hash160(rawPub)).toBase58();
        System.out.println("STAKING pubkeyHash=" + hashHex + " (" + pubkeyHashAddr + ") on " + base);
        if (apiKey().isEmpty()) {
            System.err.println("ABORT: API_KEY not set");
            System.exit(3);
        }
        boolean funded = false;
        for (int i = 0; i < 80; i++) {
            byte[] resp = OkHttp3Util.postString(base + "getBalances",
                    m.writeValueAsString(List.of(hashHex)));
            GetBalancesResponse bal = m.readValue(resp, GetBalancesResponse.class);
            BigInteger total = BigInteger.ZERO;
            for (UTXO x : bal.getOutputs()) {
                if (x == null || x.getValue() == null || x.isSpent() || !x.isConfirmed()) continue;
                if (java.util.Arrays.equals(x.getValue().getTokenid(), NetworkParameters.BIGT_AI_TOKENID)) {
                    total = total.add(x.getValue().getValue());
                }
            }
            System.out.println("  balance_sat=" + total);
            if (total.compareTo(sat) >= 0) { funded = true; break; }
            Thread.sleep(4000);
        }
        if (!funded) {
            System.err.println("ABORT: " + pubkeyHashAddr + " never reached " + sat + " sat on " + base);
            System.exit(3);
        }
        byte[] s = postJsonKey(base + "stakeDeposit",
                m.writeValueAsString(Map.of("pubkey", pubkeyHex, "amount", sat.toString())), apiKey());
        System.out.println("  stakeDeposit -> " + new String(s, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' '));
        byte[] a = postJsonKey(base + "activateValidator",
                m.writeValueAsString(Map.of("pubkey", pubkeyHex, "epoch", 0)), apiKey());
        System.out.println("  activateValidator -> " + new String(a, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' '));
        Thread.sleep(5000);
        byte[] v = OkHttp3Util.postString(base + "getValidators", "{}");
        System.out.println("  getValidators -> "
                + new String(v, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' '));
    }

    private void stake(BigInteger sat) throws Exception {
        ObjectMapper m = Json.jsonmapper();
        List<String> urls = socialUrls();
        // Wait for the SOCIAL node(s) to mint the wrapped peg-in to the beneficiary.
        System.out.println("waiting for L1 SOCIAL mint of " + sat + " sat ...");
        boolean minted = false;
        for (int i = 0; i < 80; i++) {
            for (String u : urls) {
                byte[] resp = OkHttp3Util.postString(u + "/getBalances",
                        m.writeValueAsString(List.of(Utils.HEX.encode(key.getPubKeyHash()))));
                GetBalancesResponse bal = m.readValue(resp, GetBalancesResponse.class);
                BigInteger total = BigInteger.ZERO;
                for (UTXO x : bal.getOutputs()) {
                    if (x == null || x.getValue() == null || x.isSpent() || !x.isConfirmed()) continue;
                    if (java.util.Arrays.equals(x.getValue().getTokenid(), NetworkParameters.BIGT_AI_TOKENID)) {
                        total = total.add(x.getValue().getValue());
                    }
                }
                System.out.println("  L1 " + u + " balance_sat=" + total);
                if (total.compareTo(sat) >= 0) minted = true;
            }
            if (minted) break;
            Thread.sleep(4000);
        }
        if (!minted) {
            System.err.println("ABORT: L1 SOCIAL never minted " + sat
                    + " sat — check bridge.active + vault pubkey + anchor.l0Url on the socialeu nodes");
            System.exit(3);
        }
        if (apiKey().isEmpty()) {
            System.err.println("ABORT: API_KEY not set (required for stakeDeposit/activateValidator)");
            System.exit(3);
        }
        for (String u : urls) {
            String stakeBody = m.writeValueAsString(Map.of("pubkey", pubkeyHex, "amount", sat.toString()));
            byte[] resp = postJsonKey(u + "/stakeDeposit", stakeBody, apiKey());
            System.out.println("  " + u + " stakeDeposit -> "
                    + new String(resp, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' '));
            String actBody = m.writeValueAsString(Map.of("pubkey", pubkeyHex, "epoch", 0));
            byte[] resp2 = postJsonKey(u + "/activateValidator", actBody, apiKey());
            System.out.println("  " + u + " activateValidator -> "
                    + new String(resp2, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' '));
        }
        Thread.sleep(5000);
        for (String u : urls) {
            byte[] v = OkHttp3Util.postString(u + "/getValidators", "{}");
            System.out.println("  " + u + " getValidators -> "
                    + new String(v, java.nio.charset.StandardCharsets.UTF_8).replace('\n', ' ').substring(0, Math.min(500, v.length)));
        }
    }

    private void signInput(Transaction tx, TransactionInput in, Script spendScript, int index) throws Exception {
        if (spendScript == null) spendScript = new Script(new byte[0]);
        Sha256Hash sighash = tx.hashForSignature(index, spendScript.getProgram(),
                Transaction.SigHash.ALL, false);
        in.setScriptSig(ScriptBuilder.createInputScriptForPQ(key.sign(sighash), key));
    }

    private void submit(Transaction tx) throws Exception {
        submit(l0Url(), tx);
    }

    private void submit(String base, Transaction tx) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        byte[] b = tx.bitcoinSerialize();
        dos.writeInt(b.length);
        dos.write(b);
        dos.close();
        OkHttp3Util.post(base + "submitTransactions", baos.toByteArray());
    }

    /** POST JSON with the X-Api-Key header (sensitive endpoints read it, not accessToken). */
    private static byte[] postJsonKey(String url, String body, String apiKey) throws Exception {
        okhttp3.Request req = new okhttp3.Request.Builder().url(url)
                .post(okhttp3.RequestBody.create(okhttp3.MediaType.parse("application/json"), body))
                .addHeader("X-Api-Key", apiKey).build();
        okhttp3.Response r = new okhttp3.OkHttpClient().newCall(req).execute();
        try {
            if (!r.isSuccessful()) {
                throw new RuntimeException("HTTP " + r.code() + " on " + url);
            }
            return r.body().bytes();
        } finally {
            r.close();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: SocialFundTool <walletJson> <preflight|split|pegin|give|stakenode|stake|burn> [...]");
            System.err.println("  preflight/split/pegin/stake: <sat>");
            System.err.println("  give:  <toBase58> <sat>");
            System.err.println("  stakenode: <url> <pubkeyHex> <sat>");
            System.err.println("  waitmint: <url> <pubkeyHex> <sat> [timeoutSec]");
            System.err.println("  burn: <url> <blockHash> <index> <memo>");
            System.exit(1);
        }
        String wallet = args[0];
        String cmd = args[1];
        NetworkParameters params = MainNetParams.get();
        SocialFundTool t = loadWallet(wallet, params);
        switch (cmd) {
            case "preflight": t.preflight(new BigInteger(args[2])); break;
            case "split": t.split(new BigInteger(args[2])); break;
            case "pegin": t.pegin(new BigInteger(args[2])); break;
            case "give": t.give(args[2], new BigInteger(args[3])); break;
            case "stakenode": t.stakenode(args[2], args[3], new BigInteger(args[4])); break;
            case "waitmint": t.waitmint(args[2], args[3], new BigInteger(args[4]),
                    args.length > 5 ? Integer.parseInt(args[5]) : 1800); break;
            case "stake": t.stake(new BigInteger(args[2])); break;
            case "burn": t.burn(args[2], args[3], Integer.parseInt(args[4]), args[5]); break;
            default:
                System.err.println("unknown phase " + cmd);
                System.exit(1);
        }
    }
}
