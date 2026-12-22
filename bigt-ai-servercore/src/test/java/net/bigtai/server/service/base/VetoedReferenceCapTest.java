package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * C1: the ordered pre-confirm veto must run before the per-cycle reference
 * cap. More than 40 vetoed candidates ranked ahead of one valid candidate must
 * not consume all 40 slots; the honest proposal still selects the valid
 * candidate, and the proposal verdict is identical to the verifier's.
 */
class VetoedReferenceCapTest {

    private static final long BEACON = 100L;

    private static final class VetoingHandler implements BlockTypeHandler {
        @Override
        public boolean checkPreConfirm(SolidityContext ctx) {
            byte[] data = ctx.block().getTransactions().get(0).getData();
            return data != null && !new String(data, StandardCharsets.UTF_8).startsWith("veto");
        }
    }

    @Test
    void moreThanFortyVetoedCandidatesAheadOfAValidCandidateDoNotStarveIt() throws Exception {
        TestParams params = new TestParams();
        ServiceVerifyReward base = new ServiceVerifyReward(null, params, null, null);
        base.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, new VetoingHandler());

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Map<Sha256Hash, Long> heights = new HashMap<>();
        Set<Sha256Hash> candidates = new HashSet<>();
        for (int i = 0; i < 45; i++) {
            Block vetoed = block(params, "veto-" + i, 0L, i, true);
            blocks.put(vetoed.getHash(), vetoed);
            heights.put(vetoed.getHash(), 0L);
            candidates.add(vetoed.getHash());
        }
        Block valid = block(params, "valid", 1L, 100, true);
        blocks.put(valid.getHash(), valid);
        heights.put(valid.getHash(), 1L);
        candidates.add(valid.getHash());
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
        heights.put(genesis.getHash(), 0L);

        BlockStoreInterface store = store(params, blocks, heights);
        Sha256Hash branchAnchor = genesis.getHash();

        SettlementReferences.BeaconSettlement proposal = SettlementReferences.resolveForProposal(
                candidates, false, BEACON, branchAnchor, store, base, null);

        assertEquals(List.of(valid.getHash()), proposal.selectedReferences(),
                "the valid candidate behind 45 vetoed ones is still selected");
        assertEquals(Set.of(valid.getHash()), proposal.verdict().accepted());
        assertEquals(BigInteger.valueOf(50), proposal.verdict().feeSurplus(valid.getHash()),
                "the proposal pays the valid candidate's fee surplus");

        SettlementReferences.BeaconSettlement verifier = SettlementReferences.resolveForBeacon(
                Set.of(valid.getHash()), false, BEACON, branchAnchor, store, base, null);
        assertEquals(proposal.verdict().accepted(), verifier.verdict().accepted(),
                "proposer and verifier derive the same accepted set");
        assertEquals(proposal.verdict().feeSurplus(valid.getHash()),
                verifier.verdict().feeSurplus(valid.getHash()),
                "proposer and verifier derive the same fee surplus");
    }

    private Block block(NetworkParameters params, String data, long height, int discriminator,
            boolean withFee) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_USERDATA.name(), 1_700_000_000L + discriminator, 0L);
        block.setTime(1_700_000_000L + discriminator);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setData(data.getBytes(StandardCharsets.UTF_8));
        if (withFee) {
            tx.addInput(Sha256Hash.of(("source-" + discriminator).getBytes(StandardCharsets.UTF_8)),
                    Sha256Hash.of(("source-tx-" + discriminator).getBytes(StandardCharsets.UTF_8)),
                    0L, new Script(new byte[0]));
            tx.addOutput(new Coin(BigInteger.valueOf(50), NetworkParameters.BIGT_AI_TOKENID),
                    new Script(new byte[] { 0x51 }));
        }
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private BlockStoreInterface store(NetworkParameters params, Map<Sha256Hash, Block> blocks,
            Map<Sha256Hash, Long> heights) {
        Map<String, UTXO> outputs = new HashMap<>();
        for (Block b : blocks.values()) {
            for (Transaction tx : b.getTransactions()) {
                for (net.bigtai.core.TransactionInput in : tx.getInputs()) {
                    net.bigtai.core.TransactionOutPoint op = in.getOutpoint();
                    UTXO utxo = new UTXO();
                    utxo.setBlockHash(op.getBlockHash());
                    utxo.setHash(op.getTxHash());
                    utxo.setIndex(op.getIndex());
                    utxo.setValue(new Coin(BigInteger.valueOf(100),
                            NetworkParameters.BIGT_AI_TOKENID));
                    utxo.setScript(new Script(new byte[] { 0x51 }));
                    outputs.put(op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex(), utxo);
                }
            }
        }
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            switch (name) {
                case "toString":
                    return "VetoCapStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "getParams":
                    return params;
                case "get":
                    return blocks.get((Sha256Hash) args[0]);
                case "getBlockWrap": {
                    Sha256Hash hash = (Sha256Hash) args[0];
                    Block b = blocks.get(hash);
                    if (b == null) {
                        return null;
                    }
                    long height = heights.getOrDefault(hash, 0L);
                    return new BlockWrap(b, BlockEvaluation.build(hash, height, -1, 0, 0, 0, false),
                            params);
                }
                case "getBlockEvaluationsByhashs": {
                    Sha256Hash hash = (Sha256Hash) args[0];
                    if (!blocks.containsKey(hash)) {
                        return null;
                    }
                    return BlockEvaluation.build(hash, heights.getOrDefault(hash, 0L), -1, 0, 0, 0,
                            false);
                }
                case "getTransactionOutput": {
                    String key = args[0] + ":" + args[1] + ":" + args[2];
                    return outputs.get(key);
                }
                case "getPosState":
                    return null;
                case "getRewardChainLength":
                    return -1L;
                default:
                    break;
            }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) {
                return false;
            }
            if (type == long.class) {
                return -1L;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == List.class) {
                return new ArrayList<>();
            }
            if (type == Set.class) {
                return new HashSet<>();
            }
            if (type == Map.class) {
                return new HashMap<>();
            }
            return null;
        };
        return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, handler);
    }
}
