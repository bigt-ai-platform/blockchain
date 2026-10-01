import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import net.bigtangle.core.Address;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.ValidatorKeyStore;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.utils.OkHttp3Util;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

/**
 * SendFromKeystore — submit ONE real signed transfer (MainNet) from a
 * password-protected validator keystore to a target pubkey hash.
 *
 * <p>The seed is decrypted in memory by {@link ValidatorKeyStore} and never
 * reaches argv/env (pass.md §1), so this is the safe way for
 * {@code helper/prod/fund-test-wallets.sh} to seed the Remote*IT test wallets
 * from a funded validator account when they are missing from the genesis CSV.
 *
 * <p>Usage: SendFromKeystore &lt;keystoreJson&gt; &lt;passwordFile&gt;
 * &lt;toPubKeyHashHex&gt; &lt;amountSat&gt; &lt;apiUrl&gt; [workDir]
 */
public class SendFromKeystore {
    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println(
                    "Usage: SendFromKeystore <keystoreJson> <passwordFile> <toPubKeyHashHex> <amountSat> <apiUrl> [workDir]");
            System.exit(1);
        }
        NetworkParameters params = MainNetParams.get();
        char[] password = Files.readString(Path.of(args[1])).trim().toCharArray();
        PQKey key;
        try {
            byte[] seed = ValidatorKeyStore.read(Path.of(args[0]), password);
            try {
                key = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
            } finally {
                java.util.Arrays.fill(seed, (byte) 0);
            }
        } finally {
            java.util.Arrays.fill(password, '\0');
        }

        String workDir = args.length > 5 ? args[5] : "/tmp/bigtangle-fund-wallet";
        Wallet wallet = Wallet.fromKeys(params, key, workDir);
        String url = args[4].endsWith("/") ? args[4] : args[4] + "/";
        wallet.setServerURL(url);

        List<FreeStandingTransactionOutput> cands = wallet.calculateAllSpendCandidates(null, false);
        if (cands.isEmpty()) {
            System.err.println("NO_CANDIDATES: no confirmed spendable outputs for " + key.toAddress(params)
                    + " on " + url);
            System.exit(2);
        }

        Address to = Address.fromHash160(params, Utils.HEX.decode(args[2].trim()));
        HashMap<String, BigInteger> give = new HashMap<>();
        give.put(to.toBase58(), BigInteger.valueOf(Long.parseLong(args[3])));
        Transaction tx = wallet.payToListTransaction(null, give, NetworkParameters.BIGTANGLE_TOKENID,
                "fund-test-wallets", Collections.singletonList(cands.get(0)));
        if (tx == null) {
            System.err.println("TX_BUILD_FAILED");
            System.exit(3);
        }

        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream dos = new java.io.DataOutputStream(baos);
        byte[] b = tx.bitcoinSerialize();
        dos.writeInt(b.length);
        dos.write(b);
        dos.close();
        OkHttp3Util.post(url + "submitTransactions", baos.toByteArray());
        System.out.println("TXID=" + tx.getHashAsString());
        System.out.println("FROM=" + key.toAddress(params));
        System.out.println("SRC_HASH=" + Utils.HEX.encode(key.getPubKeyHash()));
        System.out.println("TO=" + to.toBase58());
        System.out.println("AMOUNT=" + args[3]);
    }
}
