package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Block;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C5 (latest review): anchor block validity is derived from the block's own
 * branch, not the node's mutable light-client current row; a failed branch
 * read is a deferrable store failure, never a permanent Invalid verdict.
 */
class AnchorServiceBranchStateTest {

    private static AnchorService service(TestParams params) throws Exception {
        AnchorService service = new AnchorService();
        Field f = AnchorService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    private static BlockStoreInterface branchStore(TestParams params, Block branch,
            Map<String, byte[]> pos, boolean failReads) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                AnchorServiceBranchStateTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("get".equals(name)) {
                        if (failReads) {
                            throw new BlockStoreException("branch read failure");
                        }
                        Sha256Hash requested = (Sha256Hash) args[0];
                        return requested.equals(branch.getHash()) ? branch : null;
                    }
                    if ("getPosState".equals(name)) {
                        return pos.get(args[0] + "\u0000" + args[1]);
                    }
                    if ("getPosStateByServicePrefix".equals(name)) {
                        return java.util.Collections.emptyMap();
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
    void differentLocalBridgeStateReachesTheSameBranchVerdict() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("branch-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("branch-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("branch-cp2".getBytes());
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(cp2));
        params.setBridgeBootstrapStates(Map.of("ordermatch",
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        LayerAnchor anchor = anchor(params, validator, set, cp0, cp1, cp2, root1, root2);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        // Node A has no local bridge state; node B is far ahead locally.
        Map<String, byte[]> posA = new HashMap<>();
        Map<String, byte[]> posB = new HashMap<>();
        BridgeLightClientState ahead = new BridgeLightClientState("ordermatch", 9,
                Sha256Hash.of("other-branch-cp9".getBytes()),
                Sha256Hash.of("other-branch-root".getBytes()), set);
        posB.put(BridgeLightClientStore.SERVICE + "\u0000"
                + BridgeLightClientStore.currentKey("ordermatch"),
                BridgeLightClientStore.encode(ahead));

        AnchorService service = service(params);
        service.validateNewAnchor(anchor, genesis.getHash(),
                branchStore(params, genesis, posA, false));
        service.validateNewAnchor(anchor, genesis.getHash(),
                branchStore(params, genesis, posB, false));

        // A failed branch read must not be classified as deterministic Invalid.
        BlockStoreException failure = assertThrows(BlockStoreException.class,
                () -> service.validateNewAnchor(anchor, genesis.getHash(),
                        branchStore(params, genesis, posA, true)));
        assertFalse(failure instanceof BlockInvalidException,
                "a store read failure must defer instead of failing the block");
        assertTrue(failure.getMessage() != null);
    }

    @Test
    void anchorHeightMustEqualProvenCheckpointEpochTimesSlots() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("height-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("height-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("height-cp2".getBytes());
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(cp2));
        params.setBridgeBootstrapStates(Map.of("ordermatch",
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        LayerAnchor anchor = anchor(params, validator, set, cp0, cp1, cp2, root1, root2);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        AnchorService service = service(params);
        service.validateNewAnchor(anchor, genesis.getHash(),
                branchStore(params, genesis, new HashMap<>(), false));

        long wrongHeight = anchor.getL1Height() + 1;
        anchor.setL1Height(wrongHeight);
        anchor.setEventId("ordermatch:" + wrongHeight);
        BlockInvalidException failure = assertThrows(BlockInvalidException.class,
                () -> service.validateNewAnchor(anchor, genesis.getHash(),
                        branchStore(params, genesis, new HashMap<>(), false)),
                "C3: l1Height must be checkpointEpoch * slotsPerEpoch, not an arbitrary conflict key");
        assertTrue(String.valueOf(failure.getMessage()).contains("does not match checkpoint epoch"),
                "the rejection must be the height binding rule: " + failure.getMessage());
    }

    private static LayerAnchor anchor(TestParams params, PQKey validator,
            ValidatorSetSnapshot set, Sha256Hash cp0, Sha256Hash cp1, Sha256Hash cp2,
            Sha256Hash root1, Sha256Hash root2) throws Exception {
        Sha256Hash d1 = BridgeCheckpointDigest.signingDigest("ordermatch", 0, cp0, 1, cp1,
                set.getHash(), root1);
        BridgeCheckpointCertificate c1 = new BridgeCheckpointCertificate("ordermatch", 0, cp0,
                1, cp1, set.getHash(), root1, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(d1).serialize())));
        Sha256Hash d2 = BridgeCheckpointDigest.signingDigest("ordermatch", 1, cp1, 2, cp2,
                set.getHash(), root2);
        BridgeCheckpointCertificate c2 = new BridgeCheckpointCertificate("ordermatch", 1, cp1,
                2, cp2, set.getHash(), root2, set,
                List.of(new BridgeCheckpointCertificate.Signature(validator.getPubKey(),
                        validator.sign(d2).serialize())));
        LayerAnchor anchor = new LayerAnchor("ordermatch", "ordermatch:32", cp1, 32, root1,
                null, MerkleProof.buildProofFor(List.of(cp1), cp1), null);
        anchor.setCheckpointEpoch(1);
        anchor.setCertificates(List.of(c1, c2));
        return anchor;
    }
}
