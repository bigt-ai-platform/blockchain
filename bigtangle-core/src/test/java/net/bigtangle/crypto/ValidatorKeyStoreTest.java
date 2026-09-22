package net.bigtangle.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;

import net.bigtangle.core.PQKey;
import net.bigtangle.core.Utils;
import net.bigtangle.utils.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ValidatorKeyStoreTest {

    private static byte[] randomSeed(int length) {
        byte[] seed = new byte[length];
        new SecureRandom().nextBytes(seed);
        return seed;
    }

    @Test
    void roundtrip32ByteSeed(@TempDir Path dir) throws Exception {
        byte[] seed = randomSeed(32);
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, seed, "correct horse".toCharArray());
        byte[] recovered = ValidatorKeyStore.read(file, "correct horse".toCharArray());
        assertArrayEquals(seed, recovered);
    }

    @Test
    void roundtrip64ByteDualSeed(@TempDir Path dir) throws Exception {
        byte[] seed = randomSeed(64);
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, seed, "another password".toCharArray());
        assertArrayEquals(seed, ValidatorKeyStore.read(file, "another password".toCharArray()));
    }

    @Test
    void wrongPasswordFails(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, randomSeed(32), "right".toCharArray());
        assertThrows(KeyCrypterException.class, () -> ValidatorKeyStore.read(file, "wrong".toCharArray()));
    }

    @Test
    void tamperedCiphertextFails(@TempDir Path dir) throws Exception {
        byte[] seed = randomSeed(32);
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, seed, "password".toCharArray());
        @SuppressWarnings("unchecked")
        Map<String, Object> envelope = Json.jsonmapper().readValue(Files.readAllBytes(file), Map.class);
        String data = (String) envelope.get("data");
        char last = data.charAt(data.length() - 1);
        envelope.put("data", data.substring(0, data.length() - 1) + (last == '0' ? '1' : '0'));
        Files.write(file, Json.jsonmapper().writeValueAsBytes(envelope));
        assertThrows(KeyCrypterException.class, () -> ValidatorKeyStore.read(file, "password".toCharArray()));
    }

    @Test
    void tamperedPubkeyFails(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, randomSeed(32), "password".toCharArray());
        @SuppressWarnings("unchecked")
        Map<String, Object> envelope = Json.jsonmapper().readValue(Files.readAllBytes(file), Map.class);
        String pubkey = (String) envelope.get("pubkey");
        envelope.put("pubkey", pubkey.substring(0, pubkey.length() - 1) + (pubkey.endsWith("0") ? "1" : "0"));
        Files.write(file, Json.jsonmapper().writeValueAsBytes(envelope));
        assertThrows(KeyCrypterException.class, () -> ValidatorKeyStore.read(file, "password".toCharArray()));
    }

    @Test
    void identityReadableWithoutPassword(@TempDir Path dir) throws Exception {
        byte[] seed = randomSeed(32);
        String expected = Utils.HEX.encode(PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed)).getPubKey());
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, seed, "password".toCharArray());
        Map<String, String> identity = ValidatorKeyStore.readIdentity(file);
        assertEquals(expected, identity.get("pubkey"));
    }

    @Test
    void rejectsBadEnvelope(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("validator-keystore.json");
        Files.writeString(file, "{\"version\": 999}");
        assertThrows(KeyCrypterException.class, () -> ValidatorKeyStore.read(file, "password".toCharArray()));
        Files.writeString(file, "not json");
        assertThrows(KeyCrypterException.class, () -> ValidatorKeyStore.read(file, "password".toCharArray()));
    }

    @Test
    void rejectsBadSeedLength(@TempDir Path dir) {
        Path file = dir.resolve("validator-keystore.json");
        assertThrows(IllegalArgumentException.class,
                () -> ValidatorKeyStore.write(file, new byte[16], "password".toCharArray()));
    }

    @Test
    void newFileIsOwnerOnly(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("validator-keystore.json");
        ValidatorKeyStore.write(file, randomSeed(32), "password".toCharArray());
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
            assertTrue(perms.contains(PosixFilePermission.OWNER_READ));
            assertTrue(perms.contains(PosixFilePermission.OWNER_WRITE));
            assertEquals(2, perms.size());
        } catch (UnsupportedOperationException e) {
            // Non-POSIX filesystem: nothing to assert.
        }
    }
}
