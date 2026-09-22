package net.bigtangle.crypto;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import net.bigtangle.core.Address;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Utils;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.utils.Json;
import org.bouncycastle.crypto.params.KeyParameter;

/**
 * Password-protected keystore file for a single validator seed (see pass.md).
 *
 * <p>Envelope (JSON, version 1): scrypt KDF parameters + AES-256-CBC IV in the
 * clear, the raw seed bytes encrypted, and the derived pubkey/address in the
 * clear. The plaintext pubkey is load-bearing: AES-CBC has no integrity tag,
 * so after decryption the loader re-derives the pubkey and compares it in
 * constant time — a wrong password (or a tampered file) can never silently
 * yield a different key.</p>
 *
 * <p>Callers pass the password as {@code char[]} and this class zeroes it
 * once the AES key is derived. Never accept a password as a CLI argument or
 * environment variable value — read it from a console prompt or a file.</p>
 */
public final class ValidatorKeyStore {

    public static final int VERSION = 1;

    /** scrypt work factor for newly written files (~32 MiB, fast on servers). */
    public static final int SCRYPT_N = 32768;
    public static final int SCRYPT_R = 8;
    public static final int SCRYPT_P = 1;

    private ValidatorKeyStore() {
    }

    /**
     * Encrypts {@code seed} (32-byte ML-DSA or 64-byte dual, the bytes
     * {@link PQKey#fromPrivateKeyHex} accepts as hex) under {@code password}
     * and writes the JSON envelope to {@code file} (created mode 600 on
     * POSIX filesystems when the file is new).
     */
    public static void write(Path file, byte[] seed, char[] password) throws Exception {
        if (seed == null || (seed.length != 32 && seed.length != 64)) {
            throw new IllegalArgumentException("seed must be 32 or 64 bytes, got " + (seed == null ? 0 : seed.length));
        }
        PQKey key = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
        byte[] salt = KeyCrypterScrypt.randomSalt();
        KeyCrypterScrypt crypter = new KeyCrypterScrypt(new ScryptParameters(salt, SCRYPT_N, SCRYPT_R, SCRYPT_P));
        KeyParameter aesKey = derive(crypter, password);
        EncryptedData enc;
        try {
            enc = crypter.encrypt(seed, aesKey);
        } finally {
            zero(aesKey.getKey());
        }
        Map<String, Object> kdf = new LinkedHashMap<>();
        kdf.put("name", "scrypt");
        kdf.put("salt", Utils.HEX.encode(salt));
        kdf.put("n", SCRYPT_N);
        kdf.put("r", SCRYPT_R);
        kdf.put("p", SCRYPT_P);
        Map<String, Object> cipher = new LinkedHashMap<>();
        cipher.put("name", "aes-256-cbc");
        cipher.put("iv", Utils.HEX.encode(enc.initialisationVector));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("version", VERSION);
        envelope.put("keyType", "PQ-SEED");
        envelope.put("pubkey", Utils.HEX.encode(key.getPubKey()));
        envelope.put("address",
                Address.fromHash160(MainNetParams.get(), key.getPubKeyHash()).toBase58());
        envelope.put("kdf", kdf);
        envelope.put("cipher", cipher);
        envelope.put("data", Utils.HEX.encode(enc.encryptedBytes));
        byte[] json = Json.jsonmapper().writeValueAsBytes(envelope);
        if (Files.notExists(file)) {
            Files.createFile(file);
            try {
                Set<PosixFilePermission> perms = EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE);
                Files.setPosixFilePermissions(file, perms);
            } catch (UnsupportedOperationException e) {
                // Non-POSIX filesystem (e.g. Windows): leave default ACLs.
            }
        }
        Files.write(file, json);
    }

    /**
     * Decrypts {@code file} with {@code password} and returns the raw seed
     * bytes. Throws {@link KeyCrypterException} on a wrong password, a
     * tampered envelope, or an unsupported version — the wrong-password and
     * tamper cases are deliberately indistinguishable.
     */
    @SuppressWarnings("unchecked")
    public static byte[] read(Path file, char[] password) throws Exception {
        Map<String, Object> envelope;
        try {
            envelope = Json.jsonmapper().readValue(Files.readAllBytes(file), Map.class);
        } catch (Exception e) {
            throw new KeyCrypterException("unreadable keystore file: " + file);
        }
        if (!Integer.valueOf(VERSION).equals(number(envelope.get("version")))
                || !"PQ-SEED".equals(envelope.get("keyType"))) {
            throw new KeyCrypterException("unsupported keystore (want version " + VERSION + " / PQ-SEED)");
        }
        String pubkeyHex = string(envelope.get("pubkey"));
        Map<String, Object> kdf = section(envelope, "kdf");
        Map<String, Object> cipher = section(envelope, "cipher");
        if (!"scrypt".equals(kdf.get("name")) || !"aes-256-cbc".equals(cipher.get("name"))) {
            throw new KeyCrypterException("unsupported kdf/cipher in keystore");
        }
        byte[] salt = Utils.HEX.decode(string(kdf.get("salt")));
        int n = number(kdf.get("n")), r = number(kdf.get("r")), p = number(kdf.get("p"));
        byte[] iv = Utils.HEX.decode(string(cipher.get("iv")));
        byte[] data = Utils.HEX.decode(string(envelope.get("data")));
        KeyCrypterScrypt crypter = new KeyCrypterScrypt(new ScryptParameters(salt, n, r, p));
        KeyParameter aesKey = derive(crypter, password);
        byte[] seed;
        try {
            seed = crypter.decrypt(new EncryptedData(iv, data), aesKey);
        } catch (KeyCrypterException e) {
            throw new KeyCrypterException("cannot decrypt keystore (wrong password?)");
        } finally {
            zero(aesKey.getKey());
        }
        // Deterministic check: AES-CBC has no integrity tag, so a wrong
        // password can occasionally yield garbage with valid padding. Only a
        // seed that re-derives the envelope pubkey is accepted.
        try {
            if (seed == null || (seed.length != 32 && seed.length != 64)) {
                throw new KeyCrypterException("cannot decrypt keystore (wrong password?)");
            }
            byte[] actual = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed)).getPubKey();
            if (!MessageDigest.isEqual(actual, Utils.HEX.decode(pubkeyHex))) {
                throw new KeyCrypterException("cannot decrypt keystore (wrong password?)");
            }
        } catch (IllegalArgumentException e) {
            throw new KeyCrypterException("cannot decrypt keystore (wrong password?)");
        }
        return seed;
    }

    /** Reads the plaintext identity fields without the password (for monitoring/whistleblower paths). */
    @SuppressWarnings("unchecked")
    public static Map<String, String> readIdentity(Path file) throws Exception {
        Map<String, Object> envelope;
        try {
            envelope = Json.jsonmapper().readValue(Files.readAllBytes(file), Map.class);
        } catch (Exception e) {
            throw new KeyCrypterException("unreadable keystore file: " + file);
        }
        if (!Integer.valueOf(VERSION).equals(number(envelope.get("version")))) {
            throw new KeyCrypterException("unsupported keystore version");
        }
        Map<String, String> identity = new LinkedHashMap<>();
        identity.put("pubkey", string(envelope.get("pubkey")));
        identity.put("address", string(envelope.get("address")));
        if (identity.get("pubkey").isEmpty()) {
            throw new KeyCrypterException("keystore has no pubkey identity");
        }
        return identity;
    }

    private static KeyParameter derive(KeyCrypterScrypt crypter, char[] password) throws KeyCrypterException {
        // deriveKey copies the password internally via convertToByteArray; the
        // caller's array is zeroed by the caller-facing methods below.
        KeyParameter aesKey = crypter.deriveKey(new String(password));
        zero(password);
        return aesKey;
    }

    private static void zero(char[] chars) {
        if (chars != null) {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static void zero(byte[] bytes) {
        if (bytes != null) {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> envelope, String name) throws KeyCrypterException {
        Object section = envelope.get(name);
        if (!(section instanceof Map)) {
            throw new KeyCrypterException("keystore missing section: " + name);
        }
        return (Map<String, Object>) section;
    }

    private static String string(Object value) throws KeyCrypterException {
        if (!(value instanceof String)) {
            throw new KeyCrypterException("keystore has invalid field type");
        }
        return (String) value;
    }

    private static int number(Object value) throws KeyCrypterException {
        if (!(value instanceof Number)) {
            throw new KeyCrypterException("keystore has invalid numeric field");
        }
        return ((Number) value).intValue();
    }

    /** Reads a password without echo: console prompt, else a file path from {@code envFileVar}. Never a CLI arg. */
    public static char[] readPassword(String prompt, String envFileVar) throws Exception {
        java.io.Console console = System.console();
        if (console != null) {
            char[] password = console.readPassword("%s", prompt);
            if (password != null && password.length > 0) {
                return password;
            }
            // fall through to the file when the prompt is skipped empty
        }
        String fileVar = System.getenv(envFileVar);
        if (fileVar != null && !fileVar.isEmpty()) {
            String contents = Files.readString(Path.of(fileVar.trim()), StandardCharsets.UTF_8).trim();
            if (!contents.isEmpty()) {
                return contents.toCharArray();
            }
        }
        throw new IllegalStateException(
                "no password: interactive prompt unavailable/empty and " + envFileVar + " unset or empty");
    }
}
