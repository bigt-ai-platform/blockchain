package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * C4: a non-BlockStoreException read failure in the slashing applicability
 * helpers is missing chain state, not a deterministic "does not apply"
 * verdict. Both the direct helpers and the reference pre-confirm path must
 * defer (TransientCheckException).
 */
class SlashingApplicabilityReadFailureTest {

    private final TestParams params = TestParams.get();

    @Test
    void genericAncestryReadFailureDefersInBothHelpersAndReferenceValidation() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey key = PQKey.createNew();
        Block slashing = slashingBlock(genesis, key);
        Sha256Hash anchor = Sha256Hash.of("branch-anchor".getBytes(StandardCharsets.UTF_8));

        BlockStoreInterface failing = failingStore(slashing);
        assertThrows(TransientCheckException.class,
                () -> StakeService.slashingWouldApplyOnBranch(slashing, anchor, failing));
        assertThrows(TransientCheckException.class,
                () -> StakeService.slashingAppliesOnBranch(slashing, anchor, failing));
        assertThrows(TransientCheckException.class,
                () -> ReferenceVerdicts.preConfirmAllows(slashing, 10L, anchor, Set.of(), failing, null));
    }

    private Block slashingBlock(Block genesis, PQKey key) throws Exception {
        long spe = params.getSlotsPerEpoch();
        long slot = AttestationData.assignedSlot(key.getPubKey(), 1L, spe);
        AttestationData a1 = vote(key, slot, "head-a");
        AttestationData a2 = vote(key, slot, "head-b");
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(1);
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData vote(PQKey key, long slot, String head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(0L);
        a.setTargetEpoch(1L);
        a.setSourceCheckpoint(Sha256Hash.of("source".getBytes(StandardCharsets.UTF_8)));
        a.setTargetCheckpoint(Sha256Hash.of("target".getBytes(StandardCharsets.UTF_8)));
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        return a;
    }

    private BlockStoreInterface failingStore(Block slashing) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                SlashingApplicabilityReadFailureTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            if (slashing.getHash().equals(args[0])) {
                                return slashing;
                            }
                            return null;
                        case "getParams":
                            return params;
                        case "getRewardChainLength":
                            throw new IllegalStateException("injected generic ancestry read failure");
                        case "toString":
                            return "failing-slash-store";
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
