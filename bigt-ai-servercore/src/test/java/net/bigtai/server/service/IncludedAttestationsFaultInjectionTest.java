package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-5/R5/R8 (2026-12-04 review): a hole in the confirmed-chain walk must not
 * become a partial vote set, and a partial set must never be cached.
 *
 * <p>The old {@code collectIncludedAttestations} swallowed every exception,
 * returned the attestations collected so far, and {@code includedAttestations}
 * memoized that partial map against the confirmed tip. Finality, the inactivity
 * leak and the epoch-reward split then computed a verdict from a set that was
 * missing exactly the votes the node had not replayed yet — a node-local
 * "invalid" and a divergent reward split.
 */
class IncludedAttestationsFaultInjectionTest {

    @Test
    void aHoleInTheWalkIsRetryableAndThePartialSetIsNotCached() throws Exception {
        NetworkParameters params = TestParams.get();
        FakeStore store = new FakeStore();
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(params).getHash();
        store.add(genesis, UtilGeneseBlock.createGenesis(params), 0L);
        store.addBeacon("b1", 1, genesis);
        Sha256Hash tip = store.addBeacon("b2", 2, store.last());

        // First read of the middle block fails, as a DB blip would.
        store.failOnGet.add(store.blockHash("b1"));
        BlockStoreInterface p = store.proxy();

        assertThrows(TransientCheckException.class,
                () -> CasperService.includedAttestations(p, params.getSlotsPerEpoch()),
                "a missing row inside the window is missing chain data, not the end of the window");

        // The blip clears: the same call must now return the complete walk. If
        // the failed attempt had been memoized, this would keep answering the
        // partial (empty) set for the same tip.
        store.failOnGet.clear();
        Map<String, net.bigtai.core.AttestationData> complete =
                CasperService.includedAttestations(p, params.getSlotsPerEpoch());
        assertNotNull(complete);
        assertTrue(store.getCalls >= 3,
                "the retry must actually re-walk the chain instead of serving a cached partial map");

        // A second call is served from the memo (one walk per confirmed tip).
        int before = store.getCalls;
        CasperService.includedAttestations(p, params.getSlotsPerEpoch());
        assertEquals(before, store.getCalls, "a complete walk may be memoized");
        assertEquals(tip, store.maxConfirmed.getBlockHash());
    }

    @Test
    void aPrunedBoundaryIsALegitimateStop() throws Exception {
        NetworkParameters params = TestParams.get();
        FakeStore store = new FakeStore();
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(params).getHash();
        store.add(genesis, UtilGeneseBlock.createGenesis(params), 0L);
        store.addBeacon("b1", 1, genesis);
        store.addBeacon("b2", 2, store.last());
        store.pruned.add(store.blockHash("b1"));

        Map<String, net.bigtai.core.AttestationData> included =
                CasperService.includedAttestations(store.proxy(), params.getSlotsPerEpoch());
        assertNotNull(included, "a pruned chain is a complete answer up to the prune boundary");
    }

    // ---- fixture -------------------------------------------------------------

    private static final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> lengths = new HashMap<>();
        final Set<Sha256Hash> failOnGet = new HashSet<>();
        final Set<Sha256Hash> pruned = new HashSet<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<Sha256Hash, String> seeds = new HashMap<>();
        TXReward maxConfirmed;
        int getCalls;

        Sha256Hash blockHash(String seed) {
            for (Map.Entry<Sha256Hash, String> e : seeds.entrySet()) {
                if (e.getValue().equals(seed)) {
                    return e.getKey();
                }
            }
            throw new IllegalArgumentException(seed);
        }

        Sha256Hash last() {
            return maxConfirmed.getBlockHash();
        }

        void add(Sha256Hash hash, Block block, long chainlength) {
            blocks.put(hash, block);
            lengths.put(hash, chainlength);
            seeds.put(hash, "genesis");
            confirmed.add(hash);
        }

        Sha256Hash addBeacon(String seed, long chainlength, Sha256Hash prev) throws Exception {
            NetworkParameters params = TestParams.get();
            Block b = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            Transaction tx = new Transaction(params);
            tx.setDataClassName("RewardInfo");
            tx.setData(new RewardInfo(prev, new HashSet<>(), chainlength).toByteArray());
            b.addTransaction(tx);
            Sha256Hash hash = b.getHash();
            blocks.put(hash, b);
            lengths.put(hash, chainlength);
            seeds.put(hash, seed);
            confirmed.add(hash);
            maxConfirmed = new TXReward(hash, true, false, prev, null, chainlength);
            return hash;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getMaxConfirmedReward":
                    return maxConfirmed;
                case "get": {
                    getCalls++;
                    Sha256Hash hash = (Sha256Hash) args[0];
                    if (pruned.contains(hash)) {
                        return null;
                    }
                    if (failOnGet.contains(hash)) {
                        throw new BlockStoreException("injected read failure");
                    }
                    return blocks.get(hash);
                }
                case "isBlockPruned":
                    return pruned.contains((Sha256Hash) args[0]);
                case "getRewardConfirmed":
                    return confirmed.contains((Sha256Hash) args[0]);
                case "getRewardChainLength":
                    return lengths.getOrDefault((Sha256Hash) args[0], -1L);
                case "getPosStateByService":
                    return new HashMap<String, byte[]>();
                case "getPosStateKeysByServicePrefix":
                    return new HashSet<String>();
                case "getPosState":
                    return null;
                case "savePosState":
                case "deletePosState":
                    return null;
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Set.class) {
                        return new HashSet<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
