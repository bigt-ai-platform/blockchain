package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C5 (2026-12-26 review): a fresh light client configured with a recent
 * non-zero-epoch recovery bootstrap must verify a proof starting at that
 * checkpoint. The bootstrap keeps the documented zero confirmed-block root;
 * proofs finalize a later epoch, never the bootstrap epoch itself.
 */
public class BridgeCheckpointBootstrapRecoveryTest {

    private static BlockStoreInterface posStore(Map<String, byte[]> pos) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BridgeCheckpointBootstrapRecoveryTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosState":
                            return pos.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] value = (byte[]) args[2];
                            pos.put(args[0] + "\u0000" + args[1], value == null ? null
                                    : java.util.Arrays.copyOf(value, value.length));
                            return null;
                        }
                        case "deletePosState":
                            pos.remove(args[0] + "\u0000" + args[1]);
                            return null;
                        case "getPosStateByServicePrefix":
                            return new HashMap<String, byte[]>();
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

    @Test
    public void freshLightClientWithNonZeroBootstrapVerifiesAProofStartingThere()
            throws Exception {
        long bootstrapEpoch = 5L;
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cpBootstrap = Sha256Hash.of("recovery-checkpoint-5".getBytes());
        String spec = bootstrapEpoch + ":" + cpBootstrap + ":"
                + Utils.HEX.encode(set.toByteArray());
        assertEquals(3, spec.split(":", 3).length);
        params.setBridgeBootstrapStates(Map.of("L0", spec));

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);

        BridgeLightClientState boot = BridgeLightClientStore.bootstrap(params, "L0");
        assertEquals(bootstrapEpoch, boot.getEpoch());
        assertEquals(cpBootstrap, boot.getCheckpointHash());
        assertEquals(Sha256Hash.ZERO_HASH, boot.getConfirmedBlocksRoot(),
                "a recovery bootstrap keeps the documented zero-root semantics");
        assertEquals(set.getHash(), boot.getValidatorSet().getHash());

        Sha256Hash cp6 = Sha256Hash.of("recovery-checkpoint-6".getBytes());
        Sha256Hash cp7 = Sha256Hash.of("recovery-checkpoint-7".getBytes());
        Sha256Hash root6 = Sha256Hash.of("recovery-root-6".getBytes());
        Sha256Hash root7 = Sha256Hash.of("recovery-root-7".getBytes());
        BridgeCheckpointCertificate c56 = cert("L0", bootstrapEpoch, cpBootstrap, 6, cp6,
                root6, set, validator);
        BridgeCheckpointCertificate c67 = cert("L0", 6, cp6, 7, cp7, root7, set, validator);

        // A proof starting at the recovery checkpoint and finalizing epoch 6
        // verifies against a fresh (empty) light client.
        BridgeLightClientState target = BridgeLightClientStore.verifyFinalizedChain("L0",
                List.of(c56, c67), 6, cp6, root6, params, store);
        assertEquals(7, target.getEpoch());
        assertEquals(cp7, target.getCheckpointHash());

        // The same rule used by L1 mint/update validation, from branch bootstrap
        // states alone, reaches the same verdict.
        BridgeLightClientState fromStates = BridgeLightClientStore.verifyFinalizedFromStates(
                "L0", List.of(boot), List.of(c56, c67), 6, cp6, root6, params);
        assertEquals(7, fromStates.getEpoch());

        // A proof cannot finalize the bootstrap epoch itself: the bootstrap's
        // confirmed-block root is ZERO_HASH, so a non-zero finalized root fails.
        BridgeLightClientException failed = assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedChain("L0", List.of(c56),
                        bootstrapEpoch, cpBootstrap, root6, params, store));
        assertTrue(failed.getMessage().contains("confirmed-block root"),
                "the zero-root bootstrap must reject finalization at its own epoch: "
                        + failed.getMessage());
    }
}
