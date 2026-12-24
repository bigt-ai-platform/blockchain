package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C2/C3 (latest review): the furthest-fitting chain search advances from the
 * trusted epoch in budget-sized steps instead of failing whenever the whole
 * gap does not fit one proof.
 */
class BridgeFurthestChainTest {

    private static ValidatorSetSnapshot.Validator entry(PQKey key, long weight) {
        return new ValidatorSetSnapshot.Validator(key.getPubKey(), BigInteger.valueOf(weight));
    }

    private static BridgeCheckpointCertificate cert(String chainId, long prevEpoch,
            Sha256Hash prevCheckpoint, long epoch, Sha256Hash checkpoint, Sha256Hash root,
            ValidatorSetSnapshot set, PQKey signer) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, prevEpoch,
                prevCheckpoint, epoch, checkpoint, set.getHash(), root);
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevCheckpoint, epoch,
                checkpoint, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                        signer.sign(digest).serialize())));
    }

    private static BlockStoreInterface certificateStore(
            Map<String, BridgeCheckpointCertificate> certs) {
        Map<String, byte[]> rows = new HashMap<>();
        for (BridgeCheckpointCertificate cert : certs.values()) {
            String key = "link_L0:" + cert.getPreviousEpoch() + ":"
                    + cert.getPreviousCheckpointHash() + ":" + cert.getEpoch() + ":"
                    + cert.getBlockHash();
            rows.put(key, cert.toByteArray());
        }
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BridgeFurthestChainTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("getPosStateByServicePrefix".equals(method.getName())) {
                        String service = (String) args[0];
                        String prefix = (String) args[1];
                        if (!BridgeProofService.CERTIFICATE_SERVICE.equals(service)) {
                            return Collections.emptyMap();
                        }
                        Map<String, byte[]> out = new HashMap<>();
                        for (Map.Entry<String, byte[]> entry : rows.entrySet()) {
                            if (entry.getKey().startsWith(prefix)) {
                                out.put(entry.getKey(), entry.getValue());
                            }
                        }
                        return out;
                    }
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
                });
    }

    @Test
    void picksTheFurthestFinalizedCheckpointThatFitsTheBudget() throws Exception {
        PQKey signer = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(signer, 10)));
        TestParams params = new TestParams();
        int epochs = 9;
        Sha256Hash[] cp = new Sha256Hash[epochs + 1];
        Sha256Hash[] root = new Sha256Hash[epochs + 1];
        for (int i = 0; i <= epochs; i++) {
            cp[i] = Sha256Hash.of(("furthest-cp-" + i).getBytes());
            root[i] = Sha256Hash.of(("furthest-root-" + i).getBytes());
        }
        Map<String, BridgeCheckpointCertificate> saved = new HashMap<>();
        List<BridgeCheckpointCertificate> ordered = new ArrayList<>();
        for (int i = 0; i < epochs; i++) {
            BridgeCheckpointCertificate cert = cert("L0", i, cp[i], i + 1, cp[i + 1],
                    root[i + 1], set, signer);
            saved.put(cert.getPreviousEpoch() + ":" + cert.getBlockHash(), cert);
            ordered.add(cert);
        }
        BlockStoreInterface store = certificateStore(saved);
        int certBytes = ordered.get(0).toByteArray().length + 4;
        // Room for exactly three certificates: two hops plus one finality link.
        int budget = certBytes * 3;
        BridgeProofService.FurthestChain chain = BridgeProofService
                .buildFurthestCertificateChain("L0", 0, cp[0], epochs, params, store, budget);
        assertEquals(2, chain.getFinalizedEpoch(),
                "the furthest checkpoint finalized within a 3-certificate budget is epoch 2");
        assertEquals(cp[2], chain.getFinalizedCheckpoint());
        assertEquals(3, chain.getCertificates().size());
        assertEquals(3, chain.getCertificates().get(2).getEpoch());

        // Finalizing the current trusted checkpoint itself is allowed: this is
        // the "checkpoint epoch equals the latest state epoch" anchor case.
        BridgeProofService.FurthestChain current = BridgeProofService
                .buildFurthestCertificateChain("L0", 0, cp[0], 0, params, store, budget);
        assertEquals(0, current.getFinalizedEpoch());
        assertEquals(1, current.getCertificates().size());

        assertThrows(BridgeLightClientException.class,
                () -> BridgeProofService.buildFurthestCertificateChain("L0", 0, cp[0], epochs,
                        params, store, certBytes - 1));
    }
}
