package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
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
import net.bigtai.store.BlockStoreInterface;

/**
 * H5 (2026-12-01 review): a peer-announced anchor is adopted only when it is
 * verifiable against OUR chain.
 *
 * <p>{@code CasperService.adoptFinalizedAnchor} compared the peer hash with
 * {@code ensureCheckpoint(epoch)}. While the epoch boundary is not derivable
 * (the confirmed tip still sits on it), {@code ensureCheckpoint} returns a
 * TRANSIENT checkpoint carrying the PREVIOUS epoch's hash. A peer could
 * therefore claim {@code (epoch E, previous boundary)} and the node finalized
 * epoch E at a block that is not its boundary at all. A quorum of peers and an
 * anchor hash are both claims; only the chain-derived boundary is evidence.
 */
class AdoptAnchorTest {

    @Test
    void aPeerCannotFinalizeAnEpochWhoseBoundaryIsNotDerivable() throws Exception {
        Fixture f = new Fixture();
        long slots = f.params.getSlotsPerEpoch();
        f.chainTo(slots); // tip == epoch 1's boundary: boundary 1 is NOT derivable
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(f.params).getHash();
        assertFalse(f.casper.isCheckpointFinalized(1L), "precondition: epoch 1 is not finalized");

        boolean adopted = f.casper.adoptFinalizedAnchor(1L, genesis, f.store.proxy());

        assertFalse(adopted,
                "a peer anchor must not be adopted while our own epoch boundary is underivable");
        assertFalse(f.casper.isCheckpointFinalized(1L),
                "an unverifiable peer anchor must not move local finality");
    }

    @Test
    void anAnchorThatDiffersFromOurBoundaryIsNotAdopted() throws Exception {
        Fixture f = new Fixture();
        long slots = f.params.getSlotsPerEpoch();
        f.chainTo(slots + 1);
        Sha256Hash forged = Sha256Hash.of("forged-peer-anchor".getBytes());

        boolean adopted = f.casper.adoptFinalizedAnchor(1L, forged, f.store.proxy());

        assertFalse(adopted, "a hash that is not our epoch-1 boundary is not evidence");
        assertFalse(f.casper.isCheckpointFinalized(1L));
    }

    @Test
    void aVerifiableBoundaryWithLocalJustificationIsStillAdopted() throws Exception {
        Fixture f = new Fixture();
        long slots = f.params.getSlotsPerEpoch();
        f.chainTo(slots + 1);
        Sha256Hash expected = f.casper.epochBoundaryHash(1L, f.store.proxy());
        assertEquals(f.store.hashAt(slots), expected,
                "precondition: epoch 1's boundary is the chainlength-" + slots + " beacon");

        // FIN-3 (review 2026-12-05): a peer claim needs LOCAL justification too.
        f.casper.ensureCheckpoint(1L, f.store.proxy()).justified = true;

        boolean adopted = f.casper.adoptFinalizedAnchor(1L, expected, f.store.proxy());

        assertTrue(adopted, "a boundary this node can derive and locally justify is adoptable");
        assertTrue(f.casper.isCheckpointFinalized(1L));
        assertEquals(expected, f.casper.getLastFinalizedCheckpoint().getBlockHash());
    }

    /**
     * FIN-3 (review 2026-12-05): genesis is always justified, so the old
     * `justified.epoch > 0` exemption adopted any derivable peer claim with no
     * local evidence. A derivable boundary alone must not be enough.
     */
    @Test
    void aDerivableBoundaryWithoutLocalJustificationIsNotAdopted() throws Exception {
        Fixture f = new Fixture();
        long slots = f.params.getSlotsPerEpoch();
        f.chainTo(slots + 1);
        Sha256Hash expected = f.casper.epochBoundaryHash(1L, f.store.proxy());
        assertFalse(f.casper.adoptFinalizedAnchor(1L, expected, f.store.proxy()),
                "a peer claim with only genesis justified is not local evidence");
        assertFalse(f.casper.isCheckpointFinalized(1L));
    }

    /**
     * FIN-N12 (2026-12-16 review): age alone is not local finality evidence.
     * A deep anchor may be adopted only when the chain's own finality proof
     * covers that epoch.
     */
    @Test
    void aDeepAnchorWithoutChainFinalityIsNotAdopted() throws Exception {
        Fixture f = new Fixture();
        long slots = f.params.getSlotsPerEpoch();
        long epoch = CasperService.ATTESTATION_LOOKBACK_EPOCHS + 2L;
        f.chainTo(epoch * slots + 1L);
        Sha256Hash expected = f.casper.epochBoundaryHash(epoch, f.store.proxy());
        assertEquals(f.store.hashAt(epoch * slots), expected,
                "precondition: the deep epoch boundary is derivable");

        assertFalse(f.casper.adoptFinalizedAnchor(epoch, expected, f.store.proxy()),
                "a deep anchor needs a chain-derived finality proof");
        assertFalse(f.casper.isCheckpointFinalized(epoch));
    }

    // ---- fixture -------------------------------------------------------------

    private static final class Fixture {
        final NetworkParameters params = TestParams.get();
        final FakeChain store = new FakeChain(params);
        final CasperService casper = new CasperService();

        Fixture() throws Exception {
            set(casper, "networkParameters", params);
            Block genesisBlock = UtilGeneseBlock.createGenesis(params);
            store.add(genesisBlock.getHash(), genesisBlock, 0);
            // Genesis is the root of trust, as on a booted node. Use the
            // caching overload: the store overload returns an uncached transient
            // while the tip sits on the boundary, which is not local state.
            CasperService.Checkpoint genesis = casper.ensureCheckpoint(0L, genesisBlock.getHash());
            genesis.justified = true;
            genesis.finalized = true;
        }

        /** Builds a confirmed linear reward chain from the current tip to {@code chainlength}. */
        void chainTo(long chainlength) throws Exception {
            while (store.tipLength < chainlength) {
                long cl = store.tipLength + 1;
                Sha256Hash prev = store.tip;
                Block b = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                b.setTime(1_600_000_000L + cl);
                RewardInfo ri = new RewardInfo(prev, new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                store.add(b.getHash(), b, cl);
            }
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeChain implements InvocationHandler {
        final NetworkParameters params;
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> chainLengths = new HashMap<>();
        final Map<Long, Sha256Hash> byChainlength = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<String, byte[]> pos = new HashMap<>();
        Sha256Hash tip;
        long tipLength = -1;

        FakeChain(NetworkParameters params) {
            this.params = params;
        }

        void add(Sha256Hash hash, Block block, long chainlength) {
            blocks.put(hash, block);
            chainLengths.put(hash, chainlength);
            byChainlength.put(chainlength, hash);
            confirmed.add(hash);
            if (chainlength > tipLength) {
                tip = hash;
                tipLength = chainlength;
            }
        }

        Sha256Hash hashAt(long chainlength) {
            return byChainlength.get(chainlength);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getMaxConfirmedReward":
                    return new TXReward(tip, true, false, Sha256Hash.ZERO_HASH,
                            Sha256Hash.ZERO_HASH, tipLength);
                case "get":
                    return blocks.get(args[0]);
                case "getRewardConfirmed":
                    return confirmed.contains(args[0]);
                case "getRewardChainLength": {
                    Long cl = chainLengths.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "getPosStateByService":
                    return new HashMap<String, byte[]>();
                case "getPosStateKeysByServicePrefix":
                    return new HashSet<String>();
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "toString":
                    return "FakeChain(tip=" + tipLength + ")";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        return null;
    }
}
