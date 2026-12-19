package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Store read failures during the formal pass are missing chain state, not an
 * Invalid verdict on this node only. Covers the generic handler path plus the
 * EXIT and SLASHING formal checks that used to swallow BlockStoreException into
 * FailState.
 */
class StoreReadFailureDefersSolidityTest {

    @Test
    void aHandlerStoreFailureDuringFormalChecksDefers() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setHeight(1);
        block.invalidateTransactionHashes();

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER, new BlockTypeHandler() {
            @Override
            public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
                throw new BlockStoreException("injected formal store failure");
            }
        });
        BlockStoreInterface store = proxy("formal-store-failure", false);

        SolidityState state = check.checkFormalBlockSolidity(block, false, store);
        assertEquals(SolidityState.State.MissingCalculation, state.getState(),
                "a formal handler store failure must defer, not become Invalid");
    }

    @Test
    void aWrappedDeterministicBlockInvalidIsNotDowngradedToADefault() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setHeight(1);
        block.invalidateTransactionHashes();

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER, new BlockTypeHandler() {
            @Override
            public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
                throw new BlockStoreException(
                        new net.bigtai.exception.BlockInvalidException("deterministic invalid"));
            }
        });

        SolidityState state = check.checkFormalBlockSolidity(block, false,
                proxy("wrapped-invalid", false));
        assertEquals(SolidityState.State.Invalid, state.getState(),
                "a wrapped BlockInvalidException remains a deterministic Invalid verdict");
    }

    @Test
    void anExitParentReadFailureDefers() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey key = PQKey.createNew();
        Block exit = Block.createBlock(params, genesis, genesis);
        exit.setBlockType(BlockType.BLOCKTYPE_EXIT);
        exit.setHeight(1);
        Map<String, Object> data = new HashMap<>();
        data.put("pubkey", Utils.HEX.encode(key.getPubKey()));
        Sha256Hash message = Sha256Hash.of(StakeService.buildExitMessage(key.getPubKey(), 0L, params));
        data.put("signature", Utils.HEX.encode(key.sign(message).serialize()));
        data.put("nonce", 0L);
        net.bigtai.core.Transaction tx = new net.bigtai.core.Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        exit.addTransaction(tx);
        exit.invalidateTransactionHashes();

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                mock(net.bigtai.server.service.CacheBlockService.class), Json.jsonmapper());
        SolidityState state = check.checkSolidity(exit, false,
                proxy("exit-store-failure", false), true, false);
        assertEquals(SolidityState.State.MissingPredecessor, state.getState(),
                "a parent read failure while validating EXIT must defer, not become Invalid");
    }

    @Test
    void aSlashingApplicabilityReadFailureDefers() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey key = PQKey.createNew();
        long slot = AttestationData.assignedSlot(key.getPubKey(), 1L, spe);
        AttestationData a1 = vote(key, params, slot, "head-a");
        AttestationData a2 = vote(key, params, slot, "head-b");
        Block slashing = Block.createBlock(params, genesis, genesis);
        slashing.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        slashing.setHeight(1);
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        net.bigtai.core.Transaction tx = new net.bigtai.core.Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        slashing.addTransaction(tx);
        slashing.invalidateTransactionHashes();

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null,
                Json.jsonmapper());
        SolidityState state = check.checkFormalBlockSolidity(slashing, false,
                proxy("slash-store-failure", true));
        assertEquals(SolidityState.State.MissingPredecessor, state.getState(),
                "an applicability read failure while validating SLASHING must defer, not become Invalid");
    }

    private static AttestationData vote(PQKey key, NetworkParameters params, long slot, String head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(0L);
        a.setTargetEpoch(1L);
        a.setSourceCheckpoint(Sha256Hash.of("source".getBytes(StandardCharsets.UTF_8)));
        a.setTargetCheckpoint(Sha256Hash.of("target".getBytes(StandardCharsets.UTF_8)));
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private static BlockStoreInterface proxy(String name, boolean failGetParams) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                StoreReadFailureDefersSolidityTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            throw new BlockStoreException("injected store read failure");
                        case "getParams":
                            if (failGetParams) {
                                throw new BlockStoreException("injected params read failure");
                            }
                            return TestParams.get();
                        case "getPosState":
                            return null;
                        case "isBlockPruned":
                            return false;
                        case "toString":
                            return name;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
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
                            if (method.getReturnType() == java.util.List.class) {
                                return new java.util.ArrayList<>();
                            }
                            if (method.getReturnType() == java.util.Set.class) {
                                return new java.util.HashSet<>();
                            }
                            if (method.getReturnType() == java.util.Map.class) {
                                return new java.util.HashMap<>();
                            }
                            return null;
                    }
                });
    }
}
