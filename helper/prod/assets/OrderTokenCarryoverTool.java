import java.io.File;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.DataClassName;
import net.bigtai.core.Key;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.PQKey;
import net.bigtai.core.PermissionDomainname;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.Utils;
import net.bigtai.crypto.ValidatorKeyStore;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.exception.NoTokenException;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetTokensResponse;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.wallet.Wallet;

/**
 * OrderTokenCarryoverTool — recreate every confirmed non-BIG token creation and
 * its exact unspent-output distribution on a freshly reset L1 ORDER chain.
 *
 * <p>The reset itself is done by {@code prod-order-reset.sh} through
 * {@code prod-order.sh reset} (which carries the BIG ledger into the new
 * genesis). This tool runs:
 * <ul>
 *   <li>{@code preflight <snapshotDir>} — validate keys, domains, signers and
 *       fee funding against the OLD chain before anything is destroyed;</li>
 *   <li>{@code carryover <snapshotDir>} — build and submit one fully signed
 *       TOKEN_CREATION block per token (parents before children), wait for each
 *       to confirm, and report the new token block hash.</li>
 * </ul>
 *
 * Snapshot files are pipe-delimited files written from the OLD node's
 * PostgreSQL {@code tokens}, {@code blocks}, {@code multisignaddress} and
 * {@code outputs} tables (see {@code prod-order-reset.sh}).
 *
 * Env:
 *   L1_URL                       ORDER API base (old chain for preflight, new
 *                                chain for carryover)
 *   SERVER_NET                   Mainnet (default) | Test
 *   RESET_SIGNER_KEYS            CSV of key specs: wallet.json or
 *                                keystore.json[:passwordFile]; may contain
 *                                multiple PQ keys. Must cover every token's
 *                                tokenid key, every domain authority and one
 *                                fee key (unless RESET_FEE_KEY is separate).
 *   RESET_FEE_KEY                optional key spec for the BIG fee wallet
 *                                (default: keys from RESET_SIGNER_KEYS)
 *   NEW_GENESIS_HASH             new ORDER genesis hash (or new_genesis.txt in
 *                                the snapshot directory)
 *   RESET_TOKEN_CONFIRM_TIMEOUT_SEC  per-token confirmation wait (default 1800)
 */
public class OrderTokenCarryoverTool {

    private static final long FEE_SAT = Coin.FEE_DEFAULT.getValue().longValueExact();
    private static final int MAX_BLOCK_BYTES = NetworkParameters.MAX_DEFAULT_BLOCK_SIZE;

    private final NetworkParameters params;
    private final Path snapshotDir;
    private final String url;
    private final Map<String, PQKey> keysByPub = new LinkedHashMap<>();
    private final List<PQKey> feeKeys = new ArrayList<>();
    private final String newGenesisHash;

    private OrderTokenCarryoverTool(NetworkParameters params, Path snapshotDir, String url, String newGenesisHash) {
        this.params = params;
        this.snapshotDir = snapshotDir;
        this.url = url; // normalized to end with '/'
        this.newGenesisHash = newGenesisHash == null ? "" : newGenesisHash.trim().toLowerCase();
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            usage();
            System.exit(2);
        }
        Path dir = Path.of(args[0]);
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
            if (!Files.isDirectory(dir)) {
                die("snapshot directory not found: " + dir);
            }
            String newGenesis = env("NEW_GENESIS_HASH", "");
            if (newGenesis.isEmpty()) {
                Path nf = dir.resolve("new_genesis.txt");
                if (Files.isRegularFile(nf)) {
                    newGenesis = Files.readString(nf, StandardCharsets.UTF_8).trim();
                }
            }
            OrderTokenCarryoverTool tool = new OrderTokenCarryoverTool(params, dir, l1Url, newGenesis);
            tool.loadSignerKeys();
            switch (command) {
                case "preflight" -> tool.preflight();
                case "carryover" -> tool.carryover();
                default -> {
                    usage();
                    System.exit(2);
                }
            }
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if ("1".equals(env("DEBUG", "0"))) {
                e.printStackTrace(System.err);
            }
            System.exit(1);
        }
    }

    private static void usage() {
        System.err.println("usage: OrderTokenCarryoverTool <snapshotDir> <preflight|carryover>");
        System.err.println("  env: L1_URL, SERVER_NET, RESET_SIGNER_KEYS, RESET_FEE_KEY,");
        System.err.println("       NEW_GENESIS_HASH, RESET_TOKEN_CONFIRM_TIMEOUT_SEC");
    }

    // ── snapshot parsing ─────────────────────────────────────────────────

    private static final class UtxoRow {
        String tokenid;
        String address;
        byte[] script;
        byte[] valueBytes;
        BigInteger amount;
        String key;
    }

    private static final class TokenRecord {
        String tokenid;
        String oldBlockHash;
        long oldTokenIndex;
        Block oldBlock;
        TokenInfo oldInfo;
        Token oldToken;
        List<MultiSignAddress> snapshotSigners = new ArrayList<>();
    }

    private static final class TokenPlan {
        TokenRecord rec;
        List<UtxoRow> utxos = new ArrayList<>();
        BigInteger total = BigInteger.ZERO;
        List<MultiSignAddress> newSigners = new ArrayList<>();
        List<PQKey> signKeys = new ArrayList<>();
        String parentTokenid; // null = root domain
    }

    private static final class Snapshot {
        String oldGenesisHash = "";
        Map<String, TokenRecord> tokens = new LinkedHashMap<>();
        Map<String, String> oldBlockToTokenid = new HashMap<>();
        Map<String, List<MultiSignAddress>> multisignByBlock = new HashMap<>();
        List<UtxoRow> utxos = new ArrayList<>();
    }

    private Snapshot readSnapshot() throws Exception {
        Snapshot s = new Snapshot();
        Path gen = snapshotDir.resolve("genesis.txt");
        if (!Files.isRegularFile(gen)) {
            throw new IllegalStateException("missing " + gen);
        }
        s.oldGenesisHash = Files.readString(gen, StandardCharsets.UTF_8).trim().toLowerCase();
        if (s.oldGenesisHash.isEmpty()) {
            throw new IllegalStateException("empty old genesis hash in " + gen);
        }

        Path tb = snapshotDir.resolve("token_blocks.tsv");
        if (Files.isRegularFile(tb)) {
            for (String line : Files.readAllLines(tb, StandardCharsets.UTF_8)) {
                if (line.trim().isEmpty()) continue;
                String[] p = split(line, 2);
                s.oldBlockToTokenid.put(p[1].toLowerCase(), p[0]);
            }
        }

        Path ma = snapshotDir.resolve("multisignaddress.tsv");
        if (Files.isRegularFile(ma)) {
            for (String line : Files.readAllLines(ma, StandardCharsets.UTF_8)) {
                if (line.trim().isEmpty()) continue;
                String[] p = split(line, 6);
                String tokenid = p[0];
                String blockhash = p[1].toLowerCase();
                MultiSignAddress m = new MultiSignAddress(tokenid, p[2], p[3], parseInt(p[5], 0));
                m.setPosIndex(parseInt(p[4], 0));
                s.multisignByBlock.computeIfAbsent(blockhash, k -> new ArrayList<>()).add(m);
            }
        }

        Path tf = snapshotDir.resolve("tokens.tsv");
        if (!Files.isRegularFile(tf)) {
            throw new IllegalStateException("missing " + tf);
        }
        for (String line : Files.readAllLines(tf, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty()) continue;
            String[] p = split(line, 4);
            TokenRecord rec = new TokenRecord();
            rec.tokenid = p[0];
            rec.oldBlockHash = p[1].toLowerCase();
            rec.oldTokenIndex = Long.parseLong(p[2].trim());
            rec.oldBlock = params.getDefaultSerializer().makeBlock(Utils.HEX.decode(p[3].trim()));
            if (rec.oldBlock.getTransactions() == null || rec.oldBlock.getTransactions().isEmpty()) {
                throw new IllegalStateException("token block has no transactions: " + rec.tokenid);
            }
            Transaction tx0 = rec.oldBlock.getTransactions().get(0);
            if (tx0.getData() == null) {
                throw new IllegalStateException("token block tx0 has no data: " + rec.tokenid);
            }
            rec.oldInfo = new TokenInfo().parse(tx0.getData());
            rec.oldToken = rec.oldInfo.getToken();
            if (rec.oldToken == null || !rec.tokenid.equals(rec.oldToken.getTokenid())) {
                throw new IllegalStateException("token snapshot tokenid mismatch for block " + rec.oldBlockHash);
            }
            rec.snapshotSigners.addAll(s.multisignByBlock.getOrDefault(rec.oldBlockHash, List.of()));
            s.tokens.put(rec.tokenid, rec);
            s.oldBlockToTokenid.put(rec.oldBlockHash, rec.tokenid);
        }

        Path uf = snapshotDir.resolve("token_utxos.tsv");
        if (Files.isRegularFile(uf)) {
            for (String line : Files.readAllLines(uf, StandardCharsets.UTF_8)) {
                if (line.trim().isEmpty()) continue;
                String[] p = split(line, 4);
                UtxoRow u = new UtxoRow();
                u.tokenid = p[0];
                u.address = p[1];
                u.script = Utils.HEX.decode(p[2].trim());
                u.valueBytes = Utils.HEX.decode(p[3].trim());
                u.amount = new BigInteger(u.valueBytes);
                if (u.amount.signum() < 0) {
                    throw new IllegalStateException("negative coinvalue for token " + u.tokenid);
                }
                u.key = u.tokenid + "|" + p[2].trim().toLowerCase() + "|" + p[3].trim().toLowerCase();
                s.utxos.add(u);
                if (!s.tokens.containsKey(u.tokenid)) {
                    throw new IllegalStateException("unspent output for token " + u.tokenid
                            + " but no confirmed token creation metadata was snapshotted");
                }
            }
        }
        return s;
    }

    private static String[] split(String line, int expected) {
        // Keep trailing empty fields; token block hex is the last field.
        String[] p = line.split("\\|", expected);
        if (p.length != expected) {
            // Some files (tokens.tsv) may have a huge last field; split with
            // limit keeps the rest in the last element.
            throw new IllegalStateException("malformed snapshot row (want " + expected
                    + " fields, got " + p.length + "): " + (line.length() > 120 ? line.substring(0, 120) + "..." : line));
        }
        for (int i = 0; i < expected; i++) {
            if (p[i] == null) p[i] = "";
        }
        return p;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    // ── keys ────────────────────────────────────────────────────────────

    private void loadSignerKeys() throws Exception {
        String csv = env("RESET_SIGNER_KEYS", "");
        if (csv.trim().isEmpty()) {
            throw new IllegalStateException("RESET_SIGNER_KEYS is required (CSV of wallet/keystore[:passfile] specs)");
        }
        List<PQKey> loaded = new ArrayList<>();
        for (String raw : csv.split(",")) {
            String spec = raw.trim();
            if (!spec.isEmpty()) {
                loaded.addAll(loadKeysFromSpec(spec));
            }
        }
        if (loaded.isEmpty()) {
            throw new IllegalStateException("RESET_SIGNER_KEYS produced no PQ keys");
        }
        for (PQKey k : loaded) {
            keysByPub.put(k.getPublicKeyAsHex().toLowerCase(), k);
        }
        System.out.println("SIGNERS=" + keysByPub.size());

        String feeCsv = env("RESET_FEE_KEY", "");
        List<PQKey> feeLoaded = new ArrayList<>();
        if (!feeCsv.trim().isEmpty()) {
            for (String raw : feeCsv.split(",")) {
                String spec = raw.trim();
                if (!spec.isEmpty()) feeLoaded.addAll(loadKeysFromSpec(spec));
            }
        }
        if (feeLoaded.isEmpty()) {
            feeLoaded.addAll(loaded);
        }
        feeKeys.addAll(feeLoaded);
    }

    private static List<PQKey> loadKeysFromSpec(String rawSpec) throws Exception {
        String spec = rawSpec.trim();
        String path = spec;
        String passFile = "";
        int idx = spec.lastIndexOf(':');
        if (idx > 0 && !spec.startsWith("/")) {
            // relative path with :passfile is ambiguous; prefer explicit
            // absolute paths in production. Handle FILE:PASSFILE.
            path = spec.substring(0, idx);
            passFile = spec.substring(idx + 1);
        } else if (idx > 0 && spec.startsWith("/")) {
            int first = spec.indexOf(':');
            if (first > 0) {
                path = spec.substring(0, first);
                passFile = spec.substring(first + 1);
            }
        }
        File file = new File(path);
        if (!file.isFile()) {
            throw new IllegalStateException("key file not found: " + path);
        }
        ObjectMapper mapper = Json.jsonmapper();
        Map<?, ?> root = mapper.readValue(file, Map.class);
        List<PQKey> out = new ArrayList<>();
        if (root.containsKey("cipher") && root.containsKey("kdf")) {
            char[] password;
            if (!passFile.isEmpty()) {
                Path pf = Path.of(passFile);
                if (!Files.isRegularFile(pf)) {
                    throw new IllegalStateException("key password file not found: " + passFile);
                }
                password = Files.readString(pf, StandardCharsets.UTF_8).trim().toCharArray();
            } else {
                password = ValidatorKeyStore.readPassword("Keystore password: ",
                        "VALIDATOR_KEYSTORE_PASSWORD_FILE");
            }
            byte[] seed = ValidatorKeyStore.read(Path.of(path), password);
            try {
                out.add(PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed)));
            } finally {
                Arrays.fill(seed, (byte) 0);
                Arrays.fill(password, '\0');
            }
            return out;
        }
        Object keysObj = root.get("keys");
        if (keysObj instanceof List<?> list) {
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> km)) continue;
                String keyType = String.valueOf(km.get("keyType"));
                if (!"PQ".equals(keyType)) continue;
                Object pkObj = km.get("privateKey");
                String privateKey = pkObj == null ? null : String.valueOf(pkObj);
                Object seedObj = km.get("seed");
                String seed = seedObj == null ? null : String.valueOf(seedObj);
                // Wallet JSON carries the 32/64-byte seed in "seed" and a
                // serialized full key in "privateKey"; PQKey.fromPrivateKeyHex
                // accepts the 64/128-hex seed form. Prefer seed when privateKey
                // is not directly a seed.
                String material = seed != null && (seed.length() == 64 || seed.length() == 128)
                        ? seed : privateKey;
                if (material == null || material.isEmpty() || "null".equals(material)) continue;
                try {
                    out.add(PQKey.fromPrivateKeyHex(material));
                } catch (IllegalArgumentException badPrivate) {
                    if (seed != null && (seed.length() == 64 || seed.length() == 128)) {
                        out.add(PQKey.fromPrivateKeyHex(seed));
                    } else {
                        throw badPrivate;
                    }
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("no PQ private key found in " + path);
        }
        return out;
    }

    // ── planning / preflight ────────────────────────────────────────────

    private List<TokenPlan> buildPlans(Snapshot snap) throws Exception {
        List<TokenPlan> plans = new ArrayList<>();
        for (TokenRecord rec : snap.tokens.values()) {
            TokenPlan p = new TokenPlan();
            p.rec = rec;
            p.utxos = new ArrayList<>();
            p.total = BigInteger.ZERO;
            for (UtxoRow u : snap.utxos) {
                if (u.tokenid.equals(rec.tokenid)) {
                    p.utxos.add(u);
                    p.total = p.total.add(u.amount);
                }
            }
            plans.add(p);
        }

        // Resolve each token's domain parent token, if it is not the root
        // genesis domain. The snapshot's token_blocks mapping covers all
        // historical issuance blocks, not only the latest one.
        Map<String, TokenPlan> byToken = new LinkedHashMap<>();
        for (TokenPlan p : plans) byToken.put(p.rec.tokenid, p);
        String oldGenesis = snap.oldGenesisHash.toLowerCase();
        for (TokenPlan p : plans) {
            String domainHash = p.rec.oldToken.getDomainNameBlockHash();
            if (domainHash == null || domainHash.trim().isEmpty()
                    || domainHash.equalsIgnoreCase(oldGenesis)) {
                p.parentTokenid = null;
            } else {
                String parent = snap.oldBlockToTokenid.get(domainHash.toLowerCase());
                if (parent == null || !byToken.containsKey(parent)) {
                    throw new IllegalStateException("token " + shortId(p.rec.tokenid)
                            + " references domain block " + domainHash
                            + " that is not in the confirmed token snapshot");
                }
                p.parentTokenid = parent;
            }
        }

        // Topological order: parent domain token before every child.
        List<TokenPlan> ordered = new ArrayList<>();
        Map<String, Integer> state = new HashMap<>(); // 0 unvisited, 1 visiting, 2 done
        for (TokenPlan p : plans) {
            visit(p, byToken, state, ordered);
        }

        // Build signer sets and validate key coverage.
        Set<String> rootDomainKeys = new HashSet<>();
        for (PermissionDomainname pd : params.getPermissionDomainnameList()) {
            if (pd != null && pd.getPubKeyHex() != null) {
                rootDomainKeys.add(pd.getPubKeyHex().toLowerCase());
            }
        }
        for (TokenPlan p : ordered) {
            // Permissioned addresses: snapshot rows first; fall back to the
            // tokeninfo list embedded in the old block.
            List<MultiSignAddress> signers = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (MultiSignAddress m : p.rec.snapshotSigners) {
                if (m.getPubKeyHex() == null || m.getPubKeyHex().isEmpty()) continue;
                String pk = m.getPubKeyHex().toLowerCase();
                if (seen.add(pk)) {
                    MultiSignAddress c = new MultiSignAddress(p.rec.tokenid, m.getAddress(),
                            m.getPubKeyHex(), m.getTokenHolder());
                    c.setPosIndex(m.getPosIndex());
                    signers.add(c);
                }
            }
            if (p.rec.oldInfo.getMultiSignAddresses() != null) {
                for (MultiSignAddress m : p.rec.oldInfo.getMultiSignAddresses()) {
                    if (m.getPubKeyHex() == null || m.getPubKeyHex().isEmpty()) continue;
                    String pk = m.getPubKeyHex().toLowerCase();
                    if (seen.add(pk)) {
                        MultiSignAddress c = new MultiSignAddress(p.rec.tokenid, m.getAddress(),
                                m.getPubKeyHex(), m.getTokenHolder());
                        c.setPosIndex(m.getPosIndex());
                        signers.add(c);
                    }
                }
            }
            // tokenid signature is mandatory for index 0 and is filtered
            // against this list.
            if (seen.add(p.rec.tokenid.toLowerCase())) {
                signers.add(new MultiSignAddress(p.rec.tokenid, "", p.rec.tokenid, 1));
                System.out.println("WARN token " + shortId(p.rec.tokenid)
                        + ": tokenid was missing from its multisign list; added");
            }
            p.newSigners = signers;
            int signnumber = p.rec.oldToken.getSignnumber();
            if (signnumber < 1 && rootDomainKeys.isEmpty()) {
                signnumber = 1;
            }
            if (signnumber < 1) signnumber = 1;
            if (signnumber > signers.size()) {
                throw new IllegalStateException("token " + shortId(p.rec.tokenid)
                        + " signnumber " + signnumber + " exceeds " + signers.size()
                        + " preserved multisign addresses");
            }

            // Domain authority pubkeys: root permission list for root-domain
            // tokens, otherwise the parent domain token's multisign set.
            Set<String> domainKeys = new LinkedHashSet<>();
            if (p.parentTokenid == null) {
                domainKeys.addAll(rootDomainKeys);
            } else {
                TokenPlan parent = byToken.get(p.parentTokenid);
                if (parent == null) {
                    throw new IllegalStateException("missing parent plan for " + shortId(p.parentTokenid));
                }
                for (MultiSignAddress m : parent.newSigners) {
                    if (m.getPubKeyHex() != null) {
                        domainKeys.add(m.getPubKeyHex().toLowerCase());
                    }
                }
            }

            PQKey tokenKey = keysByPub.get(p.rec.tokenid.toLowerCase());
            if (tokenKey == null) {
                throw new IllegalStateException("no signer key for tokenid " + shortId(p.rec.tokenid)
                        + " — supply its issuer key in RESET_SIGNER_KEYS");
            }
            Set<String> tokenSignerPubkeys = new HashSet<>();
            for (MultiSignAddress m : signers) tokenSignerPubkeys.add(m.getPubKeyHex().toLowerCase());

            List<PQKey> signKeys = new ArrayList<>();
            Set<String> added = new LinkedHashSet<>();
            addKeyIfPresent(signKeys, added, p.rec.tokenid.toLowerCase(), tokenKey);
            // Include every loaded key that is permissioned for the token or
            // for its domain authority. The tokenid key plus one domain key is
            // the minimum; extra valid signatures are harmless.
            for (String pk : tokenSignerPubkeys) {
                PQKey k = keysByPub.get(pk);
                if (k != null) addKeyIfPresent(signKeys, added, pk, k);
            }
            for (String pk : domainKeys) {
                PQKey k = keysByPub.get(pk);
                if (k != null) addKeyIfPresent(signKeys, added, pk, k);
            }
            boolean hasDomain = false;
            for (String pk : domainKeys) {
                if (keysByPub.containsKey(pk)) {
                    hasDomain = true;
                    break;
                }
            }
            if (!hasDomain) {
                String need = domainKeys.isEmpty() ? "(empty root domain key list)"
                        : shortId(domainKeys.iterator().next());
                throw new IllegalStateException("no domain-authority signer for token "
                        + shortId(p.rec.tokenid) + " (need one of " + domainKeys.size()
                        + " key(s), e.g. " + need + ")"
                        + (p.parentTokenid == null
                                ? " — root domain permission key is not in RESET_SIGNER_KEYS"
                                : " — parent domain " + shortId(p.parentTokenid)) );
            }
            p.signKeys = signKeys;
        }
        return ordered;
    }

    private static void addKeyIfPresent(List<PQKey> out, Set<String> added, String pk, PQKey key) {
        if (key != null && added.add(pk)) out.add(key);
    }

    private void visit(TokenPlan p, Map<String, TokenPlan> byToken, Map<String, Integer> state,
            List<TokenPlan> ordered) {
        int st = state.getOrDefault(p.rec.tokenid, 0);
        if (st == 2) return;
        if (st == 1) {
            throw new IllegalStateException("cyclic token domain dependency at " + shortId(p.rec.tokenid));
        }
        state.put(p.rec.tokenid, 1);
        if (p.parentTokenid != null) {
            TokenPlan parent = byToken.get(p.parentTokenid);
            if (parent != null) visit(parent, byToken, state, ordered);
        }
        state.put(p.rec.tokenid, 2);
        ordered.add(p);
    }

    private void preflight() throws Exception {
        Snapshot snap = readSnapshot();
        List<TokenPlan> plans = buildPlans(snap);
        int utxos = snap.utxos.size();
        System.out.println("OLD_GENESIS=" + snap.oldGenesisHash);
        System.out.println("TOKENS=" + plans.size());
        System.out.println("TOKEN_UTXOS=" + utxos);
        if (plans.isEmpty()) {
            System.out.println("PREFLIGHT=OK (no token carryover needed)");
            return;
        }
        for (TokenPlan p : plans) {
            System.out.println("PLAN token=" + shortId(p.rec.tokenid)
                    + " name=" + p.rec.oldToken.getTokenname()
                    + " oldIndex=" + p.rec.oldTokenIndex
                    + " outputs=" + p.utxos.size()
                    + " amount=" + p.total
                    + " parent=" + (p.parentTokenid == null ? "root" : shortId(p.parentTokenid))
                    + " signers=" + p.newSigners.size()
                    + " keys=" + p.signKeys.size());
        }
        long fees = Math.multiplyExact(FEE_SAT, plans.size());
        System.out.println("FEES_REQUIRED=" + fees);
        if (!url.isEmpty()) {
            PQKey feeKey = chooseFeeKey(fees, url);
            System.out.println("FEE_KEY=" + shortId(feeKey.getPublicKeyAsHex()));
        }
        System.out.println("PREFLIGHT=OK");
    }

    private PQKey chooseFeeKey(long fees, String apiUrl) throws Exception {
        if (feeKeys.isEmpty()) {
            throw new IllegalStateException("no fee key configured (RESET_FEE_KEY or RESET_SIGNER_KEYS)");
        }
        BigInteger need = BigInteger.valueOf(fees);
        StringBuilder report = new StringBuilder();
        for (PQKey k : feeKeys) {
            BigInteger have = spendableBig(k, apiUrl);
            report.append(shortId(k.getPublicKeyAsHex())).append("=").append(have).append(" ");
            if (have.compareTo(need) >= 0) {
                System.out.println("FEE_BALANCE=" + have + " need=" + need + " key="
                        + shortId(k.getPublicKeyAsHex()));
                return k;
            }
        }
        throw new IllegalStateException("no fee key on " + apiUrl + " has " + need
                + " sat of confirmed non-multisig BIG (balances: " + report.toString().trim() + ")");
    }

    private BigInteger spendableBig(PQKey key, String apiUrl) throws Exception {
        Wallet w = Wallet.fromKeys(params, key, apiUrl);
        BigInteger total = BigInteger.ZERO;
        for (FreeStandingTransactionOutput o : w.calculateAllSpendCandidates(null, false)) {
            if (o.getValue().isBIG()) {
                total = total.add(o.getValue().getValue());
            }
        }
        return total;
    }

    // ── carryover ───────────────────────────────────────────────────────

    private void carryover() throws Exception {
        if (newGenesisHash.isEmpty()) {
            throw new IllegalStateException("NEW_GENESIS_HASH (or new_genesis.txt in snapshot) is required");
        }
        Snapshot snap = readSnapshot();
        List<TokenPlan> plans = buildPlans(snap);
        if (plans.isEmpty()) {
            System.out.println("CARRYOVER=NOTHING_TO_DO");
            return;
        }
        long fees = Math.multiplyExact(FEE_SAT, plans.size());
        PQKey feeKey = chooseFeeKey(fees, url);
        Wallet feeWallet = Wallet.fromKeys(params, feeKey, url);
        feeWallet.setFee(false); // we pass an explicit fee transaction ourselves
        Set<String> usedFeeOutpoints = new HashSet<>();

        Map<String, String> newBlockByToken = new HashMap<>();
        for (TokenPlan p : plans) {
            String newDomainHash;
            if (p.parentTokenid == null) {
                newDomainHash = newGenesisHash;
            } else {
                String parentNew = newBlockByToken.get(p.parentTokenid);
                if (parentNew == null || parentNew.isEmpty()) {
                    throw new IllegalStateException("parent token " + shortId(p.parentTokenid)
                            + " has no new block hash yet");
                }
                newDomainHash = parentNew;
            }

            // Idempotency: a partially completed prior carryover may already
            // have created and confirmed this token.
            Token existing = findConfirmedToken(feeWallet, p.rec.tokenid, p.total);
            if (existing != null) {
                newBlockByToken.put(p.rec.tokenid, existing.getBlockHashHex());
                System.out.println("SKIP token=" + shortId(p.rec.tokenid)
                        + " already exists at block=" + existing.getBlockHashHex());
                continue;
            }

            Block block = buildTokenBlock(p, newDomainHash);
            byte[] blockBytes = block.bitcoinSerialize();
            if (blockBytes.length > MAX_BLOCK_BYTES) {
                throw new IllegalStateException("token " + shortId(p.rec.tokenid)
                        + " creation block would be " + blockBytes.length
                        + " bytes > " + MAX_BLOCK_BYTES
                        + " (too many UTXOs for one TOKEN_CREATION block)");
            }
            Transaction feeTx = buildFeeTransaction(feeWallet, usedFeeOutpoints);
            block.addTransaction(feeTx);
            blockBytes = block.bitcoinSerialize();
            if (blockBytes.length > MAX_BLOCK_BYTES) {
                throw new IllegalStateException("token " + shortId(p.rec.tokenid)
                        + " creation block with fee tx is " + blockBytes.length
                        + " bytes > " + MAX_BLOCK_BYTES);
            }

            System.out.println("SUBMIT token=" + shortId(p.rec.tokenid)
                    + " name=" + p.rec.oldToken.getTokenname()
                    + " outputs=" + p.utxos.size() + " amount=" + p.total
                    + " bytes=" + blockBytes.length);
            OkHttp3Util.post(url + ReqCmd.signToken.name(), blockBytes);
            Token confirmed = waitForToken(feeWallet, p.rec.tokenid, p.total);
            if (confirmed == null || !confirmed.isConfirmed()) {
                throw new IllegalStateException("token " + shortId(p.rec.tokenid)
                        + " did not confirm within " + confirmTimeoutSec() + "s");
            }
            newBlockByToken.put(p.rec.tokenid, confirmed.getBlockHashHex());
            System.out.println("TOKEN_RECREATED token=" + shortId(p.rec.tokenid)
                    + " block=" + confirmed.getBlockHashHex()
                    + " index=" + confirmed.getTokenindex()
                    + " amount=" + p.total);
        }
        System.out.println("CARRYOVER=OK tokens=" + plans.size());
    }

    private Block buildTokenBlock(TokenPlan p, String newDomainHash) throws Exception {
        Token token = p.rec.oldToken;
        token.setTokenindex(0);
        token.setPrevblockhash(null);
        token.setAmount(p.total);
        token.setDomainNameBlockHash(newDomainHash);
        token.setBlockHash(Sha256Hash.ZERO_HASH);
        if (token.getSignnumber() < 1) token.setSignnumber(1);
        if (token.getSignnumber() > p.newSigners.size()) {
            throw new IllegalStateException("token " + shortId(p.rec.tokenid)
                    + " signnumber " + token.getSignnumber() + " > " + p.newSigners.size());
        }
        TokenInfo info = new TokenInfo();
        info.setToken(token);
        info.setMultiSignAddresses(p.newSigners);

        ActivityCounter counter = new ActivityCounter();
        Transaction tx = new Transaction(params);
        tx.setDataClassName(DataClassName.TOKEN.name());
        tx.setData(info.toByteArray());
        tx.setMemo(new MemoInfo("order-reset-token-carryover"));
        ScriptBuilder inputBuilder = new ScriptBuilder();
        inputBuilder.data(new byte[] { (byte) counter.next(), (byte) (counter.value >> 8) });
        tx.addInput(TransactionInput.fromScriptBytes(params, tx, inputBuilder.build().getProgram()));
        for (UtxoRow u : p.utxos) {
            tx.addOutput(new TransactionOutput(params, tx, new Coin(u.amount, p.rec.tokenid), u.script));
        }
        if (p.utxos.isEmpty()) {
            // A token with zero current supply still needs a tx0 output so the
            // coinbase serialization is well formed; use a zero-value output.
            byte[] pub = Utils.HEX.decode(p.rec.tokenid);
            byte[] script = ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pub)).getProgram();
            tx.addOutput(new TransactionOutput(params, tx,
                    new Coin(BigInteger.ZERO, p.rec.tokenid), script));
        }

        Sha256Hash sighash = tx.getHash();
        List<MultiSignBy> sigs = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (PQKey k : p.signKeys) {
            String pk = k.getPublicKeyAsHex().toLowerCase();
            if (!seen.add(pk)) continue;
            SignatureBundle bundle = k.sign(sighash);
            MultiSignBy ms = new MultiSignBy();
            ms.setTokenid(p.rec.tokenid);
            ms.setTokenindex(0);
            ms.setAddress(k.toAddress(params).toBase58());
            ms.setPublickey(k.getPublicKeyAsHex());
            ms.setSignature(Utils.HEX.encode(bundle.serialize()));
            sigs.add(ms);
        }
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(MultiSignByRequest.create(sigs)));

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private static final class ActivityCounter {
        int value;
        int next() {
            return value++;
        }
    }

    private Transaction buildFeeTransaction(Wallet wallet, Set<String> usedFeeOutpoints) throws Exception {
        List<FreeStandingTransactionOutput> candidates = wallet.calculateAllSpendCandidates(null, false);
        List<FreeStandingTransactionOutput> available = new ArrayList<>();
        for (FreeStandingTransactionOutput o : candidates) {
            String key = outpointKey(o.getUTXO());
            if (!usedFeeOutpoints.contains(key)) {
                available.add(o);
            }
        }
        Transaction fee = wallet.feeTransaction(null, available);
        for (TransactionInput in : fee.getInputs()) {
            TransactionOutPoint op = in.getOutpoint();
            if (op != null && op.getTxHash() != null) {
                usedFeeOutpoints.add(op.getTxHash().toString() + ":" + op.getIndex());
            }
        }
        return fee;
    }

    private static String outpointKey(net.bigtai.core.UTXO u) {
        return u.getTxHash().toString() + ":" + u.getIndex();
    }

    private Token findConfirmedToken(Wallet wallet, String tokenid, BigInteger expectedAmount) throws Exception {
        GetTokensResponse resp;
        try {
            Token t = wallet.checkTokenId(tokenid);
            if (t != null && t.isConfirmed() && t.getTokenindex() == 0) {
                if (t.getAmount() == null || !t.getAmount().equals(expectedAmount)) {
                    throw new IllegalStateException("existing token " + shortId(tokenid)
                            + " has amount " + t.getAmount() + ", expected " + expectedAmount);
                }
                return t;
            }
            return null;
        } catch (NoTokenException notFound) {
            return null;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            // checkTokenId parses the response; some versions signal absence
            // with an empty response rather than NoTokenException.
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("NoToken") || msg.contains("no token") || msg.contains("NoData")) {
                return null;
            }
            throw e;
        }
    }

    private Token waitForToken(Wallet wallet, String tokenid, BigInteger expectedAmount) throws Exception {
        long timeout = confirmTimeoutSec();
        long deadline = System.currentTimeMillis() + timeout * 1000L;
        long nextLog = System.currentTimeMillis() + 30_000L;
        Token last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                Token t = wallet.checkTokenId(tokenid);
                last = t;
                if (t != null && t.getTokenindex() == 0) {
                    if (t.getAmount() == null || !t.getAmount().equals(expectedAmount)) {
                        throw new IllegalStateException("new token " + shortId(tokenid)
                                + " amount " + t.getAmount() + " != expected " + expectedAmount);
                    }
                    if (t.isConfirmed()) {
                        return t;
                    }
                }
            } catch (NoTokenException notFound) {
                // signToken may have saved a pending multisign instead of a
                // block if a signature check failed.
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                String msg = String.valueOf(e.getMessage());
                if (!(msg.contains("NoToken") || msg.contains("no token") || msg.contains("NoData"))) {
                    System.out.println("WAIT_WARN token=" + shortId(tokenid) + " " + msg);
                }
            }
            if (System.currentTimeMillis() >= nextLog) {
                System.out.println("WAIT token=" + shortId(tokenid)
                        + " state=" + (last == null ? "not-found" : ("index=" + last.getTokenindex()
                                + " confirmed=" + last.isConfirmed()))
                        + " remainingSec=" + ((deadline - System.currentTimeMillis()) / 1000));
                nextLog = System.currentTimeMillis() + 30_000L;
            }
            Thread.sleep(5_000L);
        }
        if (last != null && !last.isConfirmed()) {
            return last;
        }
        return null;
    }

    private static long confirmTimeoutSec() {
        try {
            return Math.max(30, Long.parseLong(env("RESET_TOKEN_CONFIRM_TIMEOUT_SEC", "1800")));
        } catch (Exception e) {
            return 1800;
        }
    }

    private static String shortId(String s) {
        if (s == null) return "null";
        return s.length() <= 12 ? s : s.substring(0, 12) + "…";
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? fallback : v;
    }

    private static void die(String message) {
        System.err.println("FAIL: " + message);
        System.exit(1);
    }
}
