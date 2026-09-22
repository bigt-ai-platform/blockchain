/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtangle.tools;

import java.security.SecureRandom;

import net.bigtangle.core.Address;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.ValidatorKeyStore;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;

/**
 * Command-line helper to produce validator credentials for a PoS node.
 *
 * <pre>
 *   ValidatorKeyTool generate              -> random 32-byte ML-DSA seed
 *   ValidatorKeyTool pubkey &lt;seedHex&gt;      -> derive pubkey/address from a seed
 *   ValidatorKeyTool encrypt &lt;seedHex&gt; &lt;outFile&gt;
 *                                            -> password-protected keystore file (see pass.md)
 *   ValidatorKeyTool check &lt;keystoreFile&gt;   -> verify decryption + pubkey match
 * </pre>
 *
 * <p>The keystore password is NEVER a CLI argument: it comes from an
 * interactive console prompt, or from the file named by
 * {@code VALIDATOR_KEYSTORE_PASSWORD_FILE} when no console exists.</p>
 *
 * Run from a packaged exec jar, e.g.
 * {@code java -cp layer0-server-0.6.0-exec.jar net.bigtangle.tools.ValidatorKeyTool generate}.
 */
public class ValidatorKeyTool {

    public static void main(String[] args) throws Exception {
        NetworkParameters params = MainNetParams.get();
        if (args.length >= 1 && "generate".equals(args[0])) {
            byte[] seed = new byte[32];
            new SecureRandom().nextBytes(seed);
            print(params, seed);
        } else if (args.length >= 2 && "pubkey".equals(args[0])) {
            print(params, Utils.HEX.decode(args[1].trim()));
        } else if (args.length >= 3 && "encrypt".equals(args[0])) {
            byte[] seed = Utils.HEX.decode(args[1].trim());
            // Validate before touching the password: rejects malformed seeds early.
            PQKey key = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
            char[] password = ValidatorKeyStore.readPassword(
                    "Keystore password: ", "VALIDATOR_KEYSTORE_PASSWORD_FILE");
            try {
                ValidatorKeyStore.write(java.nio.file.Path.of(args[2]), seed, password);
            } finally {
                java.util.Arrays.fill(seed, (byte) 0);
            }
            System.out.println("WROTE=" + args[2]);
            System.out.println("VALIDATOR_PUBKEY=" + Utils.HEX.encode(key.getPubKey()));
            System.out.println("ADDRESS="
                    + Address.fromHash160(params, key.getPubKeyHash()).toBase58());
        } else if (args.length >= 2 && "check".equals(args[0])) {
            char[] password = ValidatorKeyStore.readPassword(
                    "Keystore password: ", "VALIDATOR_KEYSTORE_PASSWORD_FILE");
            byte[] seed = ValidatorKeyStore.read(java.nio.file.Path.of(args[1]), password);
            try {
                // Prints identity only, never the seed: check proves the file
                // decrypts and matches its envelope.
                PQKey key = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
                System.out.println("OK=" + args[1]);
                System.out.println("VALIDATOR_PUBKEY=" + Utils.HEX.encode(key.getPubKey()));
                System.out.println("ADDRESS="
                        + Address.fromHash160(params, key.getPubKeyHash()).toBase58());
            } finally {
                java.util.Arrays.fill(seed, (byte) 0);
            }
        } else {
            System.err.println(
                    "Usage: ValidatorKeyTool generate | pubkey <seedHex (64 or 128 hex)> | encrypt <seedHex> <outFile> | check <keystoreFile>");
            System.exit(1);
        }
    }

    private static void print(NetworkParameters params, byte[] seed) {
        PQKey key = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
        String address = Address.fromHash160(params, key.getPubKeyHash()).toBase58();
        System.out.println("POS_VALIDATOR_KEY=" + Utils.HEX.encode(seed));
        System.out.println("VALIDATOR_PUBKEY=" + Utils.HEX.encode(key.getPubKey()));
        System.out.println("PUBKEY_HASH=" + Utils.HEX.encode(key.getPubKeyHash()));
        System.out.println("ADDRESS=" + address);
    }
}
