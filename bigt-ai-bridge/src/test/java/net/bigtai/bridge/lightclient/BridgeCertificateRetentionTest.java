package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 2 (2026-12-26 review): saved certificates used to be loaded in full on
 * every proof request and appended forever. Proof building must read only a
 * bounded number of certificate rows, and retention must keep a usable path
 * from the trusted state while deleting unrelated historical rows.
 */
class BridgeCertificateRetentionTest {

    @Test
    void pruningKeepsTheUsablePathAndDeletesUnrelatedCertificates() throws Exception {
        Fixture f = new Fixture(20, 50000);
        f.seedTrustedState(0, f.cp[0]);
        int deleted = BridgeProofService.pruneSavedCertificates("L0", f.params, f.proxy());
        assertTrue(deleted >= 50000,
                "unrelated historical certificates must be deleted (deleted " + deleted + ")");
        assertEquals(20, f.certificateCount(),
                "only the furthest advancing path from the trusted state is retained");
        assertTrue(f.hasPath(0, 20), "the retained path must reach the latest epoch");
    }

    @Test
    void catchUpBeyond512EpochsKeepsTheWholeGenesisPathEvenWithoutOwnBootstrap()
            throws Exception {
        // Production stores own-chain certificates and has no light-client
        // bootstrap for its own chain. Retention must still keep the complete
        // path from the genesis link rather than the newest 512 hops.
        Fixture f = new Fixture(600, 0);
        int deleted = BridgeProofService.pruneSavedCertificates("L0", f.params, f.proxy());
        assertEquals(0, deleted, "a complete genesis path must not be pruned");
        assertEquals(600, f.certificateCount(),
                "all 600 links from genesis must be retained for catch-up");
        assertTrue(f.hasPath(0, 600), "the path must still start at epoch 0 and reach 600");

        // Even with a trusted state far ahead, the genesis path survives.
        Fixture seeded = new Fixture(600, 0);
        seeded.seedTrustedState(599, seeded.cp[599]);
        BridgeProofService.pruneSavedCertificates("L0", seeded.params, seeded.proxy());
        assertEquals(600, seeded.certificateCount());
        assertTrue(seeded.hasPath(0, 600));
    }

    @Test
    void withoutAnyUsablePathPruningKeepsOnlyTheNewestBoundedRows() throws Exception {
        // Disconnected rows (no genesis-rooted path and no trusted state) cannot
        // form a catch-up chain, so retention stays bounded to the newest rows.
        Fixture f = new Fixture(0, 5000);
        int deleted = BridgeProofService.pruneSavedCertificates("L0", f.params, f.proxy());
        assertEquals(5000 - BridgeProofService.MAX_RETAINED_CERTIFICATES, deleted,
                "an unusable certificate set must stay bounded");
        assertEquals(BridgeProofService.MAX_RETAINED_CERTIFICATES, f.certificateCount());
        assertTrue(f.certificateEpochs().contains(5999L),
                "the newest certificate must be retained");
        assertTrue(!f.certificateEpochs().contains(1000L),
                "the oldest certificate must be pruned when no path exists");
    }

    @Test
    void proofBuildingReadsBoundedRowsAndNoFullCertificateTable() throws Exception {
        // Includes the finality link 20 -> 21, so epoch 20 can be finalized.
        Fixture f = new Fixture(21, 5000);
        f.seedTrustedState(0, f.cp[0]);
        BridgeProofService.pruneSavedCertificates("L0", f.params, f.proxy());
        f.resetCounters();
        BridgeProofService.FurthestChain chain = BridgeProofService
                .buildFurthestCertificateChain("L0", 0, f.cp[0], 20, f.params, f.proxy(),
                        BridgeProofService.MAX_CERTIFICATE_CHAIN_BYTES);
        assertEquals(20, chain.getFinalizedEpoch());
        assertTrue(f.rowsLoadedByBoundedQueries <= BridgeProofService.MAX_CERTIFICATE_ROWS_PER_REQUEST,
                "a proof request must load at most a fixed number of certificate rows (loaded "
                        + f.rowsLoadedByBoundedQueries + ")");
        assertEquals(0, f.unboundedPrefixScans,
                "proof building must not call the unbounded certificate table scan");
    }

    private static final class Fixture {
        final TestParams params = new TestParams();
        final String chainId = "L0";
        final Sha256Hash[] cp;
        final Sha256Hash[] root;
        final ValidatorSetSnapshot set;
        final PQKey signer = PQKey.createNew();
        final List<BridgeCheckpointCertificate> certs = new java.util.ArrayList<>();
        final Map<String, byte[]> pos = new LinkedHashMap<>();
        int rowsLoadedByBoundedQueries;
        int unboundedPrefixScans;

        Fixture(int pathEpochs, int extraCertificates) {
            params.setBridgeLightClientEnabled(true);
            set = ValidatorSetSnapshot.of(List.of(
                    new ValidatorSetSnapshot.Validator(signer.getPubKey(), BigInteger.TEN)));
            int total = Math.max(pathEpochs, extraCertificates) + 2;
            cp = new Sha256Hash[total];
            root = new Sha256Hash[total];
            for (int i = 0; i < total; i++) {
                cp[i] = Sha256Hash.of(("retention-cp-" + i).getBytes());
                root[i] = Sha256Hash.of(("retention-root-" + i).getBytes());
            }
            for (int i = 0; i < pathEpochs; i++) {
                BridgeCheckpointCertificate cert = cert(i, cp[i], i + 1, cp[i + 1], root[i + 1]);
                certs.add(cert);
                putCertificate(certificateRowKey(cert), cert.toByteArray());
            }
            for (int i = 0; i < extraCertificates; i++) {
                long target = 1000L + i;
                Sha256Hash sourceHash = Sha256Hash.of(("extra-src-" + i).getBytes());
                Sha256Hash targetHash = Sha256Hash.of(("extra-dst-" + i).getBytes());
                putCertificate("link_L0:" + target + ":" + sourceHash + ":" + (target + 1) + ":"
                        + targetHash, new byte[] { 1 });
            }
        }

        private void putCertificate(String key, byte[] value) {
            pos.put(BridgeProofService.CERTIFICATE_SERVICE + "\u0000" + key, value);
        }

        BridgeCheckpointCertificate cert(long sourceEpoch, Sha256Hash sourceCheckpoint,
                long targetEpoch, Sha256Hash targetCheckpoint, Sha256Hash confirmedRoot) {
            Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, sourceEpoch,
                    sourceCheckpoint, targetEpoch, targetCheckpoint, set.getHash(), confirmedRoot);
            return new BridgeCheckpointCertificate(chainId, sourceEpoch, sourceCheckpoint,
                    targetEpoch, targetCheckpoint, set.getHash(), confirmedRoot, set,
                    List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                            signer.sign(digest).serialize())));
        }

        String certificateRowKey(BridgeCheckpointCertificate cert) {
            return "link_" + chainId + ":" + cert.getPreviousEpoch() + ":"
                    + cert.getPreviousCheckpointHash() + ":" + cert.getEpoch() + ":"
                    + cert.getBlockHash();
        }

        void seedTrustedState(long epoch, Sha256Hash checkpoint) {
            BridgeLightClientState state = new BridgeLightClientState(chainId, epoch, checkpoint,
                    root[(int) epoch], set);
            pos.put(BridgeLightClientStore.SERVICE + "\u0000" + BridgeLightClientStore
                    .currentKey(chainId), BridgeLightClientStore.encode(state));
        }

        void resetCounters() {
            rowsLoadedByBoundedQueries = 0;
            unboundedPrefixScans = 0;
        }

        int certificateCount() {
            int count = 0;
            for (String key : pos.keySet()) {
                if (certificateKeyPart(key) != null) {
                    count++;
                }
            }
            return count;
        }

        List<Long> certificateEpochs() {
            List<Long> epochs = new java.util.ArrayList<>();
            for (String key : pos.keySet()) {
                String certKey = certificateKeyPart(key);
                if (certKey == null) {
                    continue;
                }
                String[] parts = certKey.substring(("link_" + chainId + ":").length())
                        .split(":", 4);
                epochs.add(Long.parseLong(parts[2]));
            }
            return epochs;
        }

        boolean hasPath(int from, int to) {
            return pos.keySet().stream().anyMatch(key -> {
                String certKey = certificateKeyPart(key);
                return certKey != null && certKey.startsWith(
                        "link_" + chainId + ":" + from + ":");
            }) && pos.keySet().stream().anyMatch(key -> {
                String certKey = certificateKeyPart(key);
                return certKey != null && certKey.startsWith(
                        "link_" + chainId + ":" + (to - 1) + ":");
            });
        }

        private String certificateKeyPart(String fullKey) {
            int sep = fullKey.indexOf('\u0000');
            if (sep < 0 || !BridgeProofService.CERTIFICATE_SERVICE.equals(
                    fullKey.substring(0, sep))) {
                return null;
            }
            String key = fullKey.substring(sep + 1);
            return key.startsWith("link_" + chainId + ":") ? key : null;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "getPosState": {
                                String key = args[0] + "\u0000" + args[1];
                                return pos.get(key);
                            }
                            case "savePosState": {
                                byte[] value = (byte[]) args[2];
                                pos.put(args[0] + "\u0000" + args[1],
                                        value == null ? null
                                                : java.util.Arrays.copyOf(value, value.length));
                                return null;
                            }
                            case "deletePosState": {
                                pos.remove(args[0] + "\u0000" + args[1]);
                                return null;
                            }
                            case "getPosStateKeysByServicePrefix": {
                                String service = (String) args[0];
                                String prefix = (String) args[1];
                                java.util.Set<String> out = new java.util.HashSet<>();
                                for (String full : pos.keySet()) {
                                    int sep = full.indexOf('\u0000');
                                    if (sep > 0 && full.substring(0, sep).equals(service)
                                            && full.substring(sep + 1).startsWith(prefix)) {
                                        out.add(full.substring(sep + 1));
                                    }
                                }
                                return out;
                            }
                            case "getPosStateByServicePrefix": {
                                String service = (String) args[0];
                                String prefix = (String) args[1];
                                if (BridgeProofService.CERTIFICATE_SERVICE.equals(service)) {
                                    unboundedPrefixScans++;
                                }
                                Map<String, byte[]> out = new HashMap<>();
                                for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                                    int sep = e.getKey().indexOf('\u0000');
                                    if (sep > 0 && e.getKey().substring(0, sep).equals(service)
                                            && e.getKey().substring(sep + 1).startsWith(prefix)) {
                                        out.put(e.getKey().substring(sep + 1), e.getValue());
                                    }
                                }
                                return out;
                            }
                            case "getPosStateByServicePrefixLimit": {
                                String service = (String) args[0];
                                String prefix = (String) args[1];
                                int limit = (Integer) args[2];
                                List<String> matching = new java.util.ArrayList<>();
                                for (String full : pos.keySet()) {
                                    int sep = full.indexOf('\u0000');
                                    if (sep > 0 && full.substring(0, sep).equals(service)
                                            && full.substring(sep + 1).startsWith(prefix)) {
                                        matching.add(full);
                                    }
                                }
                                matching.sort(String::compareTo);
                                Map<String, byte[]> out = new LinkedHashMap<>();
                                for (String full : matching) {
                                    if (out.size() >= limit) {
                                        break;
                                    }
                                    int sep = full.indexOf('\u0000');
                                    out.put(full.substring(sep + 1), pos.get(full));
                                    if (BridgeProofService.CERTIFICATE_SERVICE.equals(service)) {
                                        rowsLoadedByBoundedQueries++;
                                    }
                                }
                                return out;
                            }
                            case "getParams":
                                return params;
                            default:
                                if (method.getReturnType() == boolean.class) {
                                    return false;
                                }
                                if (method.getReturnType() == long.class) {
                                    return -1L;
                                }
                                if (method.getReturnType() == int.class) {
                                    return 0;
                                }
                                return null;
                        }
                    });
        }
    }
}
