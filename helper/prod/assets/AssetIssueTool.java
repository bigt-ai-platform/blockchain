import java.io.File;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtangle.core.Address;
import net.bigtangle.core.Coin;
import net.bigtangle.core.KeyValue;
import net.bigtangle.core.MemoInfo;
import net.bigtangle.core.MultiSignAddress;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.StablecoinPolicyMode;
import net.bigtangle.core.Token;
import net.bigtangle.core.TokenInfo;
import net.bigtangle.core.TokenKeyValues;
import net.bigtangle.core.TokenType;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Utils;
import net.bigtangle.layer1.params.OrderMatchL1Params;
import net.bigtangle.layer1.params.OrderMatchL1TestParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.response.TokenIndexResponse;
import net.bigtangle.utils.Json;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

/**
 * AssetIssueTool — issue and govern the four tradable tokens on the L1 order
 * chain (HKD, USD, XAU, ETH-custodial), per
 * {@code ../wallet/docs/external-assets-order-trade.md}.
 *
 * <p>Everything happens on the L1 order chain. L0 is never touched: production
 * {@code Layer0Params} does not allow {@code BLOCKTYPE_TOKEN_CREATION}, while
 * {@code OrderMatchL1Params} does, and {@code signToken} gates on that set.
 *
 * <p>Token creation and policy publication both spend a BIG fee output, and an
 * L1 chain mints no BIG at genesis, so the issuer wallet must first be funded
 * by a vault peg-in ({@code helper/prod/prod-social-fund.sh pegin} with the
 * order chain id). {@code preflight} refuses to continue without that.
 *
 * <p>Usage:
 * <pre>
 *   AssetIssueTool &lt;wallet&gt; preflight
 *   AssetIssueTool &lt;wallet&gt; create &lt;symbol&gt; &lt;name&gt; &lt;decimals&gt; &lt;amountRaw&gt; &lt;type&gt; [k=v,...]
 *   AssetIssueTool &lt;wallet&gt; sign   &lt;tokenid&gt;
 *   AssetIssueTool &lt;wallet&gt; policy &lt;tokenid&gt; &lt;ALLOWLIST|DENYLIST&gt; &lt;version&gt; &lt;addressesFile&gt;
 *   AssetIssueTool &lt;wallet&gt; show   &lt;tokenid&gt;
 * </pre>
 *
 * <p>Env: {@code L1_URL} (required), {@code SERVER_NET} (Mainnet|Test, default
 * Mainnet), {@code ISSUER_SIGNERS} (CSV of authorized public keys; defaults to
 * this wallet's key), {@code ISSUER_M} (signature threshold, default 1),
 * {@code VALIDATOR_KEYSTORE_PASSWORD_FILE} for an encrypted keystore.
 *
 * <p>Prints {@code ASSET=symbol}, {@code TOKENID=...}, {@code TOKEN_BLOCK=...}
 * on success so a wrapper script or an operator log can capture them.
 */
public class AssetIssueTool {

    private final NetworkParameters params;
    private final PQKey key;
    private final Wallet wallet;
    private final String url;

    private AssetIssueTool(NetworkParameters params, PQKey key, Wallet wallet, String url) {
        this.params = params;
        this.key = key;
        this.wallet = wallet;
        this.url = url;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            usage();
            System.exit(2);
        }
        String walletPath = args[0];
        String command = args[1];
        String l1Url = env("L1_URL", "");
        if (l1Url.isEmpty()) {
            die("L1_URL is required (e.g. https://ordereu1.bigtangle.org)");
        }
        if (!l1Url.endsWith("/")) l1Url = l1Url + "/";

        NetworkParameters params = "Test".equalsIgnoreCase(env("SERVER_NET", "Mainnet"))
                ? new OrderMatchL1TestParams()
                : new OrderMatchL1Params();
        try {
            PQKey key = loadKey(walletPath);
            Wallet wallet = Wallet.fromKeys(params, key, l1Url);
            AssetIssueTool tool = new AssetIssueTool(params, key, wallet, l1Url);
            tool.run(args, command);
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if ("1".equals(env("DEBUG", "0"))) e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private void run(String[] args, String command) throws Exception {
        switch (command) {
            case "preflight" -> preflight();
            case "create" -> {
                requireArgs(args, 7);
                create(args[2], args[3], Integer.parseInt(args[4]), new BigInteger(args[5]),
                        args[6], args.length > 7 ? args[7] : "");
            }
            case "sign" -> {
                requireArgs(args, 3);
                sign(args[2]);
            }
            case "mint" -> {
                requireArgs(args, 4);
                mint(args[2], new BigInteger(args[3]));
            }
            case "policy" -> {
                requireArgs(args, 6);
                policy(args[2], args[3], Long.parseLong(args[4]), Path.of(args[5]));
            }
            case "show" -> {
                requireArgs(args, 3);
                show(args[2]);
            }
            default -> {
                usage();
                System.exit(2);
            }
        }
    }

    // ---- commands -----------------------------------------------------------

    private void preflight() throws Exception {
        String address = Address.fromHash160(params, key.getPubKeyHash()).toBase58();
        String pubkeyHex = key.getPublicKeyAsHex();
        System.out.println("CHAIN_ID=" + params.getChainId());
        System.out.println("L1_URL=" + url);
        System.out.println("ISSUER_ADDRESS=" + address);
        System.out.println("ISSUER_PUBKEY=" + pubkeyHex);

        BigInteger big = spendableBig();
        System.out.println("BIG_SPENDABLE=" + big);
        if (big.compareTo(Coin.FEE_DEFAULT.getValue()) < 0) {
            System.out.println("PREFLIGHT=BLOCKED");
            System.out.println("HINT=fund this wallet on the order chain with a vault peg-in; token"
                    + " creation and policy blocks both pay a BIG fee");
            System.exit(3);
        }
        if (!allowsTokenCreation()) {
            System.out.println("PREFLIGHT=BLOCKED");
            System.out.println("HINT=this chain does not allow BLOCKTYPE_TOKEN_CREATION");
            System.exit(3);
        }
        System.out.println("PREFLIGHT=OK");
    }

    private void create(String symbol, String name, int decimals, BigInteger amountRaw,
            String typeName, String keyvaluesCsv) throws Exception {
        if (decimals != 6) {
            die("decimals must be 6 for every listed asset (one constant, design §3.1)");
        }
        if (amountRaw.signum() < 0) die("amount must be >= 0 (0 = mint on reserve credit)");
        TokenType type = parseType(typeName);
        String tokenid = key.getPublicKeyAsHex();

        try {
            wallet.checkTokenId(tokenid);
            die("token " + shortId(tokenid) + " already exists on " + params.getChainId()
                    + " — reissuance is a different operation");
        } catch (Exception notFound) {
            // expected: the token does not exist yet
        }

        List<MultiSignAddress> signers = signerAddresses(tokenid);
        int threshold = threshold();
        if (threshold > signers.size()) {
            die("ISSUER_M=" + threshold + " exceeds the " + signers.size() + " configured signer(s)");
        }
        if (spendableBig().compareTo(Coin.FEE_DEFAULT.getValue()) < 0) {
            die("no spendable BIG for the creation fee — run: " + "AssetIssueTool <wallet> preflight");
        }

        TokenIndexResponse index = tokenIndex(tokenid);
        Token token = Token.buildSimpleTokenInfo(true, index.getBlockhash(), tokenid, symbol, name,
                threshold, index.getTokenindex(), amountRaw, false, decimals,
                UtilGeneseBlock.createGenesis(params).getHashAsString());
        token.setTokentype(type.ordinal());
        TokenKeyValues kv = parseKeyValues(keyvaluesCsv, symbol, decimals);
        if (kv != null) token.setTokenKeyValues(kv);

        TokenInfo info = new TokenInfo();
        info.setToken(token);
        info.setMultiSignAddresses(signers);

        wallet.saveToken(info, new Coin(amountRaw, tokenid), key, null, key.getPubKey(),
                new MemoInfo("asset-issue"));

        System.out.println("ASSET=" + symbol);
        System.out.println("TOKENID=" + tokenid);
        System.out.println("TOKEN_INDEX=" + index.getTokenindex());
        System.out.println("SIGNNUMBER=" + threshold);
        System.out.println("SIGNERS=" + signers.size());
        System.out.println("MULTISIGN=REQUIRED");
        System.out.println("NEXT=run `sign " + tokenid + "` until getTokenSignByTokenid is empty"
                + " (the chain domain key signs in addition to the issuer key)");
    }

    private void sign(String tokenid) throws Exception {
        Token token = wallet.checkTokenId(tokenid);
        System.out.println("TOKENID=" + tokenid);
        System.out.println("SIGNNUMBER=" + token.getSignnumber());
        // One signature round per invocation; run from each custodian wallet.
        net.bigtangle.core.Block block = wallet.multiSign(tokenid, key, null);
        if (block == null) {
            System.out.println("MULTISIGN=PENDING_OR_COMPLETE");
            System.out.println("HINT=no pending multi-sign for this key — either this key already"
                    + " signed or the threshold is met");
        } else {
            System.out.println("MULTISIGN=SUBMITTED");
            System.out.println("BLOCK=" + block.getHashAsString());
        }
    }

    /**
     * Reissuance: mint more of an existing token to this wallet. Distribution to
     * holders is a normal transfer; keeping mint and transfer separate means the
     * issuer signature never targets a third-party address.
     */
    private void mint(String tokenid, BigInteger amountRaw) throws Exception {
        if (amountRaw.signum() <= 0) die("mint amount must be > 0");
        Token existing = wallet.checkTokenId(tokenid);
        if (existing.isTokenstop()) {
            die("token " + shortId(tokenid) + " is stopped (tokenstop=true) — unminting is not supported");
        }
        if (spendableBig().compareTo(Coin.FEE_DEFAULT.getValue()) < 0) {
            die("no spendable BIG for the mint fee — run: AssetIssueTool <wallet> preflight");
        }
        TokenIndexResponse index = tokenIndex(tokenid);
        int threshold = existing.getSignnumber() > 0 ? existing.getSignnumber() : threshold();

        Token token = Token.buildSimpleTokenInfo(true, index.getBlockhash(), tokenid,
                existing.getTokenname(), existing.getDescription(), threshold,
                index.getTokenindex(), amountRaw, false, existing.getDecimals(),
                UtilGeneseBlock.createGenesis(params).getHashAsString());
        token.setTokentype(existing.getTokentype());
        if (existing.getTokenKeyValues() != null) {
            token.setTokenKeyValues(existing.getTokenKeyValues());
        }

        TokenInfo info = new TokenInfo();
        info.setToken(token);
        info.setMultiSignAddresses(signerAddresses(tokenid));
        wallet.saveToken(info, new Coin(amountRaw, tokenid), key, null, key.getPubKey(),
                new MemoInfo("asset-mint"));

        System.out.println("TOKENID=" + tokenid);
        System.out.println("MINTED=" + amountRaw);
        System.out.println("TOKEN_INDEX=" + index.getTokenindex());
        if (threshold > 1) {
            System.out.println("MULTISIGN=REQUIRED");
            System.out.println("NEXT=run `sign " + tokenid + "` until getTokenSignByTokenid is empty"
                + " (the chain domain key signs in addition to the issuer key)");
        }
    }

    private void policy(String tokenid, String modeName, long version, Path entriesFile) throws Exception {
        Token token = wallet.checkTokenId(tokenid);
        Sha256Hash tokenBlockHash = token.getBlockHash();
        if (tokenBlockHash == null) {
            die("token " + shortId(tokenid) + " has no block hash yet (not confirmed?)");
        }
        StablecoinPolicyMode mode = StablecoinPolicyMode.valueOf(modeName.trim().toUpperCase());
        List<byte[]> entries = new ArrayList<>();
        for (String line : Files.readAllLines(entriesFile, StandardCharsets.UTF_8)) {
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("#")) continue;
            entries.add(StablecoinPolicy.addressHash(value));
        }
        entries.sort(Arrays::compareUnsigned);

        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setTokenBlockHash(tokenBlockHash);
        policy.setPolicyversion(version);
        policy.setModeEnum(mode);
        policy.setEntries(entries);
        policy.setListRoot(StablecoinPolicy.computeListRoot(entries));

        Transaction tx = wallet.createStablecoinPolicyTransaction(policy, key, null, params.getChainId());
        wallet.submitTransaction(tx);

        System.out.println("TOKENID=" + tokenid);
        System.out.println("POLICY_VERSION=" + version);
        System.out.println("POLICY_MODE=" + mode);
        System.out.println("POLICY_ENTRIES=" + entries.size());
        System.out.println("POLICY_LIST_ROOT=" + Utils.HEX.encode(policy.getListRoot().getBytes()));
        System.out.println("POLICY_TX=" + tx.getHashAsString());
    }

    private void show(String tokenid) throws Exception {
        Token token = wallet.checkTokenId(tokenid);
        System.out.println("TOKENID=" + token.getTokenid());
        System.out.println("NAME=" + token.getTokenname());
        System.out.println("DECIMALS=" + token.getDecimals());
        System.out.println("AMOUNT=" + token.getAmount());
        System.out.println("SIGNNUMBER=" + token.getSignnumber());
        System.out.println("STOPPED=" + token.isTokenstop());
        System.out.println("TYPE=" + token.getTokentype());
        System.out.println("BLOCK=" + (token.getBlockHash() == null ? "-" : token.getBlockHash().toString()));
        TokenKeyValues kv = token.getTokenKeyValues();
        if (kv != null && kv.getKeyvalues() != null) {
            for (KeyValue entry : kv.getKeyvalues()) {
                System.out.println("KV." + entry.getKey() + "=" + entry.getValue());
            }
        }
    }

    // ---- helpers ------------------------------------------------------------

    private boolean allowsTokenCreation() {
        return params.getAllowedBlockTypes().contains(net.bigtangle.core.BlockType.BLOCKTYPE_TOKEN_CREATION);
    }

    private BigInteger spendableBig() throws Exception {
        BigInteger total = BigInteger.ZERO;
        List<FreeStandingTransactionOutput> candidates = wallet.calculateAllSpendCandidates(null, false);
        if (candidates == null) return total;
        for (FreeStandingTransactionOutput out : candidates) {
            if (out.getUTXO() == null || out.getUTXO().getTokenidBuf() == null) continue;
            if (Arrays.equals(NetworkParameters.BIGTANGLE_TOKENID, out.getUTXO().getTokenidBuf())) {
                total = total.add(out.getValue().getValue());
            }
        }
        return total;
    }

    private TokenIndexResponse tokenIndex(String tokenid) throws Exception {
        HashMap<String, String> param = new HashMap<>();
        param.put("tokenid", tokenid);
        byte[] resp = OkHttp3Util.postString(url + ReqCmd.getTokenIndex.name(),
                Json.jsonmapper().writeValueAsString(param));
        return Json.jsonmapper().readValue(resp, TokenIndexResponse.class);
    }

    private List<MultiSignAddress> signerAddresses(String tokenid) {
        String csv = env("ISSUER_SIGNERS", key.getPublicKeyAsHex());
        List<MultiSignAddress> out = new ArrayList<>();
        for (String raw : csv.split(",")) {
            String hex = raw.trim();
            if (hex.isEmpty()) continue;
            out.add(new MultiSignAddress(tokenid, "", hex));
        }
        if (out.isEmpty()) die("ISSUER_SIGNERS is empty");
        return out;
    }

    private int threshold() {
        String raw = env("ISSUER_M", "1");
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            die("ISSUER_M must be an integer, got: " + raw);
            return 1;
        }
        if (value < 1) die("ISSUER_M must be >= 1");
        return value;
    }

    private TokenType parseType(String raw) {
        try {
            return TokenType.valueOf(raw.trim().toLowerCase());
        } catch (Exception e) {
            die("unknown token type '" + raw + "' (use currency, token, market …)");
            return TokenType.token;
        }
    }

    /** "k=v,k=v" plus the asset.* defaults; returns null when nothing to set. */
    private TokenKeyValues parseKeyValues(String csv, String symbol, int decimals) {
        List<KeyValue> pairs = new ArrayList<>();
        KeyValue assetClass = kv("asset.class", "token");
        pairs.add(assetClass);
        pairs.add(kv("asset.symbol", symbol));
        pairs.add(kv("asset.decimals", Integer.toString(decimals)));
        if (csv != null && !csv.isBlank()) {
            for (String raw : csv.split(",")) {
                String pair = raw.trim();
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                if (eq <= 0) die("keyvalue '" + pair + "' must be key=value");
                pairs.add(kv(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim()));
            }
        }
        TokenKeyValues out = new TokenKeyValues();
        for (KeyValue entry : pairs) out.addKeyvalue(entry);
        return out;
    }

    private static KeyValue kv(String name, String value) {
        KeyValue entry = new KeyValue();
        entry.setKey(name);
        entry.setValue(value);
        return entry;
    }

    @SuppressWarnings("unchecked")
    private static PQKey loadKey(String path) throws Exception {
        ObjectMapper mapper = Json.jsonmapper();
        Map<String, Object> root = mapper.readValue(new File(path), Map.class);
        if (root.containsKey("cipher") && root.containsKey("kdf")) {
            char[] password = net.bigtangle.crypto.ValidatorKeyStore.readPassword(
                    "Keystore password: ", "VALIDATOR_KEYSTORE_PASSWORD_FILE");
            byte[] seed = net.bigtangle.crypto.ValidatorKeyStore.read(Path.of(path), password);
            try {
                return PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
            } finally {
                Arrays.fill(seed, (byte) 0);
                Arrays.fill(password, '\0');
            }
        }
        Object keys = root.get("keys");
        if (!(keys instanceof List<?>) || ((List<?>) keys).isEmpty()) {
            die("wallet has no keys[]: " + path);
        }
        List<?> list = (List<?>) keys;
        Map<?, ?> first = (Map<?, ?>) list.get(0);
        String keyType = String.valueOf(first.get("keyType"));
        if (!"PQ".equals(keyType)) {
            die("unsupported keyType " + keyType + " (only PQ wallets can issue tokens)");
        }
        String privateKey = String.valueOf(first.get("privateKey"));
        if (privateKey == null || privateKey.isEmpty() || "null".equals(privateKey)) {
            die("wallet key has no privateKey — issue from an unlocked/plain wallet file");
        }
        return PQKey.fromPrivateKeyHex(privateKey);
    }

    private static String shortId(String tokenid) {
        return tokenid.length() <= 12 ? tokenid : tokenid.substring(0, 12) + "…";
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void requireArgs(String[] args, int count) {
        if (args.length < count) {
            usage();
            System.exit(2);
        }
    }

    private static void die(String message) {
        System.err.println("ERROR: " + message);
        System.exit(1);
    }

    private static void usage() {
        System.err.println("usage: AssetIssueTool <wallet> <command> [args]");
        System.err.println("  preflight");
        System.err.println("  create <symbol> <name> <decimals> <amountRaw> <type> [k=v,...]");
        System.err.println("  sign   <tokenid>");
        System.err.println("  mint   <tokenid> <amountRaw>");
        System.err.println("  policy <tokenid> <ALLOWLIST|DENYLIST> <version> <addressesFile>");
        System.err.println("  show   <tokenid>");
    }
}
