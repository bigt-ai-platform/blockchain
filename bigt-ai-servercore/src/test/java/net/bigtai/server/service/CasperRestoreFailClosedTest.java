package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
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
 * H4 (2026-12-01 review): checkpoint RESTORE is fail-closed.
 *
 * <p>{@code CasperService.restoreState()} used to clear the in-memory map first
 * and then copy every {@code ckpt_} row into it. A malformed row aborted the
 * copy (the catch left a partial/empty map), an unknown block hash was accepted
 * as finality, and a weaker row could replace a live finalized anchor. At boot
 * that silently restarted finality from a local/default value (genesis) or from
 * a checkpoint this node cannot verify.
 *
 * <p>The rule now: validate a row against the chain before it can become a
 * checkpoint; reject the row otherwise; and never replace a stronger live
 * checkpoint with a weaker/conflicting restored one.
 */
class CasperRestoreFailClosedTest {

    @Test
    void anUnparsableRowIsRejectedAndTheLiveFinalityIsKept() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash live = f.block("live", 1, null);
        f.casper.ensureCheckpoint(2L, live).finalized = true;
        f.casper.ensureCheckpoint(2L, live).justified = true;
        f.store.pos.put("casper/ckpt_1", "not-a-checkpoint".getBytes(StandardCharsets.UTF_8));

        f.casper.restoreState();

        CasperService.Checkpoint fin = f.casper.getLastFinalizedCheckpoint();
        assertNotNull(fin, "restore must not leave finality empty");
        assertEquals(2L, fin.getEpoch(),
                "a malformed row must not abort the restore and reset finality to genesis");
        assertEquals(live, fin.getBlockHash(), "the live safe anchor must survive the bad restore");
        assertFalse(f.casper.isCheckpointFinalized(1L), "the malformed row must not become finality");
    }

    @Test
    void aCheckpointWhoseBlockIsMissingIsRejected() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash unknown = Sha256Hash.of("no-such-block".getBytes(StandardCharsets.UTF_8));
        f.store.pos.put("casper/ckpt_1",
                (unknown + ",true,true").getBytes(StandardCharsets.UTF_8));

        f.casper.restoreState();

        assertFalse(f.casper.isCheckpointFinalized(1L),
                "a checkpoint whose block this node does not have must be rejected");
        CasperService.Checkpoint fin = f.casper.getLastFinalizedCheckpoint();
        assertNotNull(fin);
        assertEquals(0L, fin.getEpoch(), "without a verifiable checkpoint finality stays at genesis");
    }

    @Test
    void aCheckpointNamingABlockFromALaterEpochIsRejected() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash future = f.block("future", 2 * f.params.getSlotsPerEpoch(), null);
        f.store.pos.put("casper/ckpt_1",
                (future + ",true,true").getBytes(StandardCharsets.UTF_8));

        f.casper.restoreState();

        assertFalse(f.casper.isCheckpointFinalized(1L),
                "a block at epoch 2 cannot be the epoch-1 checkpoint");
        assertEquals(0L, f.casper.getLastFinalizedCheckpoint().getEpoch());
    }

    @Test
    void aNonAncestorCheckpointIsRejected() throws Exception {
        Fixture f = new Fixture();
        // Epoch 1 is a valid finalized boundary on branch A.
        Sha256Hash epoch1 = f.block("branch-a", f.params.getSlotsPerEpoch(), null);
        f.store.pos.put("casper/ckpt_1",
                (epoch1 + ",true,true").getBytes(StandardCharsets.UTF_8));
        // Epoch 2 claims finality on a DIFFERENT branch that does not descend
        // from the epoch-1 checkpoint.
        Sha256Hash otherParent = Sha256Hash.of("other-branch".getBytes(StandardCharsets.UTF_8));
        Sha256Hash epoch2 = f.block("branch-b", 2 * f.params.getSlotsPerEpoch(), otherParent);
        // The fork block exists locally but is NOT on this node's confirmed
        // chain: a persisted checkpoint naming it is the corruption under test.
        f.store.confirmed.remove(epoch2);
        f.store.pos.put("casper/ckpt_2",
                (epoch2 + ",true,true").getBytes(StandardCharsets.UTF_8));

        f.casper.restoreState();

        CasperService.Checkpoint fin = f.casper.getLastFinalizedCheckpoint();
        assertNotNull(fin, "the valid epoch-1 checkpoint must be accepted");
        assertEquals(1L, fin.getEpoch(),
                "a finalized checkpoint must build on the accepted finalized ancestry");
        assertEquals(epoch1, fin.getBlockHash());
        assertFalse(f.casper.isCheckpointFinalized(2L),
                "a non-ancestor checkpoint must not move local finality");
    }

    @Test
    void aWeakerRestoredRowCannotOverwriteALiveFinalizedCheckpoint() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash live = f.block("live", f.params.getSlotsPerEpoch(), null);
        CasperService.Checkpoint cp = f.casper.ensureCheckpoint(1L, live);
        cp.justified = true;
        cp.finalized = true;

        // The store has the SAME epoch at a different block, and NOT finalized:
        // weaker and conflicting. Restore must not downgrade the live anchor.
        Sha256Hash weaker = f.block("weaker", f.params.getSlotsPerEpoch(), null);
        f.store.pos.put("casper/ckpt_1",
                (weaker + ",false,false").getBytes(StandardCharsets.UTF_8));

        f.casper.restoreState();

        CasperService.Checkpoint fin = f.casper.getLastFinalizedCheckpoint();
        assertNotNull(fin, "a weaker row must not erase the live finalized anchor");
        assertEquals(1L, fin.getEpoch());
        assertEquals(live, fin.getBlockHash(),
                "the live finalized hash must never be replaced by a weaker row");
    }

    @Test
    void aValidFinalizedCheckpointIsStillRestored() throws Exception {
        Fixture f = new Fixture();
        Sha256Hash boundary = f.block("valid", f.params.getSlotsPerEpoch(), null);
        f.store.pos.put("casper/ckpt_1",
                (boundary + ",true,true").getBytes(StandardCharsets.UTF_8));

        f.casper.restoreState();

        CasperService.Checkpoint fin = f.casper.getLastFinalizedCheckpoint();
        assertNotNull(fin);
        assertEquals(1L, fin.getEpoch());
        assertEquals(boundary, fin.getBlockHash(), "a verifiable checkpoint restores normally");
    }

    // ---- fixture -------------------------------------------------------------

    private static final class Fixture {
        final NetworkParameters params = TestParams.get();
        final FakeStore store = new FakeStore();
        final CasperService casper = new CasperService();

        Fixture() throws Exception {
            set(casper, "networkParameters", params);
            set(casper, "storeService", new StoreService() {
                @Override
                public BlockStoreInterface getStore() throws BlockStoreException {
                    return store.proxy();
                }
            });
            // Genesis is present on the chain, as it is on every node.
            store.add(UtilGeneseBlock.createGenesis(params).getHash(),
                    UtilGeneseBlock.createGenesis(params), 0, 0);
        }

        /** Stores a beacon at {@code chainlength} on a branch rooted at {@code prev}. */
        Sha256Hash block(String seed, long chainlength, Sha256Hash prev) throws Exception {
            Sha256Hash prevReward = prev != null ? prev
                    : UtilGeneseBlock.createGenesis(params).getHash();
            Block b = Block.setBlock7(params, prevReward, prevReward,
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            b.setTime(1_600_000_000L + chainlength);
            RewardInfo ri = new RewardInfo(prevReward, new HashSet<>(), chainlength);
            Transaction tx = new Transaction(params);
            tx.setDataClassName("RewardInfo");
            tx.setData(ri.toByteArray());
            b.addTransaction(tx);
            Sha256Hash self = b.getHash();
            store.add(self, b, chainlength, chainlength);
            return self;
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> chainLengths = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<String, byte[]> pos = new HashMap<>();
        Sha256Hash tip;
        long tipLength = -1;

        void add(Sha256Hash hash, Block block, long chainlength, long confirmedAt) {
            blocks.put(hash, block);
            chainLengths.put(hash, chainlength);
            if (confirmedAt >= 0) {
                confirmed.add(hash);
                if (chainlength > tipLength) {
                    tip = hash;
                    tipLength = chainlength;
                }
            }
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getPosStateByService": {
                    String service = (String) args[0];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(service + "/")) {
                            out.put(e.getKey().substring(service.length() + 1), e.getValue());
                        }
                    }
                    return out;
                }
                case "getPosStateKeysByServicePrefix": {
                    String prefix = args[0] + "/" + args[1];
                    Set<String> out = new HashSet<>();
                    for (String key : pos.keySet()) {
                        if (key.startsWith(prefix)) {
                            out.add(key.substring(((String) args[0]).length() + 1));
                        }
                    }
                    return out;
                }
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "getMaxConfirmedReward":
                    return tip == null ? null
                            : new TXReward(tip, true, false, Sha256Hash.ZERO_HASH,
                                    Sha256Hash.ZERO_HASH, tipLength);
                case "get":
                    return blocks.get(args[0]);
                case "getRewardConfirmed":
                    return confirmed.contains(args[0]);
                case "getRewardChainLength": {
                    Long cl = chainLengths.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "toString":
                    return "FakeRestoreStore";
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
