package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Transaction;
import net.bigtangle.params.TestParams;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Regression for the 2026-09-30 finality wedge: two beacons raced at an epoch
 * boundary (same parent, same chainlength), the losing sibling was cached as
 * this node's checkpoint for that epoch, and because the checkpoint object was
 * never re-validated against the confirmed chain it later became the FINALIZED
 * anchor. Nothing on the confirmed chain descends from it, so every subsequent
 * reorg and justification was refused and finality froze (lag 128+).
 *
 * <p>Stale unfinalized checkpoints can be repaired only with fresh justification.
 * Finalized hashes remain immutable, and conflicting finality blocks progress.
 */
public class StaleCheckpointRepairTest {

    private NetworkParameters params;
    private CasperService casper;
    private FakeStore store;
    private BlockStoreInterface bs;
    private long spe;

    /** Marker block hashes: the two boundary siblings. */
    private Sha256Hash staleBoundary;
    private Sha256Hash confirmedBoundary;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        casper = new CasperService();
        setField(casper, "networkParameters", params);
        store = new FakeStore();
        bs = store.proxy();
        store.stakes.add(new StakeRecord(new byte[] { 1, 2, 3 }, BigInteger.TEN, new byte[] { 4, 5, 6 }));
        staleBoundary = hashOf("a", 2 * spe);
        confirmedBoundary = hashOf("b", 2 * spe);
    }

    // ---- repair: a cached boundary sibling is re-rooted to the confirmed one

    @Test
    public void finalizedCheckpointCannotBeTransferredToASibling() {
        store.useBranch("a", 2 * spe, 3 * spe);
        CasperService.Checkpoint checkpoint = casper.ensureCheckpoint(2L, bs);
        checkpoint.justified = true;
        checkpoint.finalized = true;
        store.posState.put("casper/ckpt_2", (staleBoundary + ",true,true")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        store.useBranch("b", 2 * spe, 3 * spe);
        casper.repairStaleCheckpoints(bs);

        assertEquals(staleBoundary, checkpoint.getBlockHash(),
            "finality is bound to a hash, not merely an epoch or chainlength");
        assertEquals(staleBoundary + ",true,true", new String(store.posState.get("casper/ckpt_2"),
            java.nio.charset.StandardCharsets.UTF_8));
        assertSame(checkpoint, casper.getLastFinalizedCheckpoint(bs),
            "the reorg guard must retain the recorded finalized anchor");
    }

    @Test
    public void replacementBoundaryNeedsItsOwnJustification() {
        store.useBranch("a", 2 * spe, 3 * spe);
        CasperService.Checkpoint checkpoint = casper.ensureCheckpoint(2L, bs);
        checkpoint.justified = true;

        store.useBranch("b", 2 * spe, 3 * spe);
        CasperService.Checkpoint replacement = casper.ensureCheckpoint(2L, bs);

        assertEquals(confirmedBoundary, replacement.getBlockHash());
        assertFalse(replacement.justified, "votes for the old hash cannot justify the replacement");
        assertFalse(replacement.finalized);
    }

    @Test
    public void conflictingFinalizedAnchorBlocksFurtherFinalization() throws Exception {
        String activation = System.getProperty("net.bigtangle.pos.attestationActivation");
        System.setProperty("net.bigtangle.pos.attestationActivation", "1");
        try {
            store.useBranch("a", 2 * spe, 3 * spe);
            CasperService.Checkpoint parent = casper.ensureCheckpoint(2L, bs);
            parent.justified = true;
            parent.finalized = true;
            store.useBranch("b", 2 * spe, 4 * spe);
            CasperService.Checkpoint target = casper.ensureCheckpoint(3L, bs);
            target.justified = true;

            casper.finalizeCheckpoint(3L, bs);

            assertFalse(target.finalized, "a confirmed target cannot bypass conflicting finalized history");
            assertEquals(staleBoundary, parent.getBlockHash());
            assertSame(parent, casper.getLastFinalizedCheckpoint(bs));
        } finally {
            if (activation == null) {
                System.clearProperty("net.bigtangle.pos.attestationActivation");
            } else {
                System.setProperty("net.bigtangle.pos.attestationActivation", activation);
            }
        }
    }

    @Test
    public void staleCachedCheckpointIsReRootedToConfirmedBoundary() {
        // Phase A: the node confirmed branch A (the sibling won the race here).
        store.useBranch("a", 2 * spe, 3 * spe);
        CasperService.Checkpoint cp = casper.ensureCheckpoint(2L, bs);
        assertEquals(staleBoundary, cp.getBlockHash(), "boundary derived from branch A");
        cp.justified = true;

        // Phase B: fork choice adopted branch B, whose block at the same
        // chainlength is a DIFFERENT sibling. Branch A is no longer confirmed.
        store.useBranch("b", 2 * spe, 3 * spe);

        CasperService.Checkpoint repaired = casper.ensureCheckpoint(2L, bs);
        assertSame(cp, repaired, "repair mutates the cached checkpoint, it does not replace it");
        assertEquals(confirmedBoundary, repaired.getBlockHash(),
                "checkpoint must name the boundary this node confirms");
        assertFalse(repaired.justified, "replacement requires new votes");
        assertFalse(repaired.finalized, "repair cannot create finality");

        // ...and the repair is persisted, so a restart cannot resurrect it.
        byte[] savedBytes = store.posState.get("casper/ckpt_2");
        String saved = savedBytes == null ? null
                : new String(savedBytes, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(saved != null && saved.startsWith(confirmedBoundary.toString()),
                "persisted ckpt_2 was: " + saved);
    }

    // ---- anchor lookups: retain finalized history even across a conflict

    @Test
    public void finalizedAnchorIsRetainedEvenWhenOffChain() {
        // Epoch 2 really finalized on the confirmed chain.
        store.useBranch("b", 2 * spe, 3 * spe);
        CasperService.Checkpoint cp2 = casper.ensureCheckpoint(2L, bs);
        cp2.justified = true;
        cp2.finalized = true;

        // Epoch 3 is stuck on a block nobody confirms, and its boundary (tip
        // exactly at 3*spe) is not derivable here, so repair cannot fix it yet.
        Sha256Hash orphan = Sha256Hash.of("nobody-confirms-this".getBytes());
        // The sibling kept its txreward row (chainlength intact) but lost the
        // confirmed chain — the exact shape the production anchor had, and the
        // one a mere "row exists" check cannot detect.
        store.addUnconfirmedRow(orphan, 3 * spe);
        CasperService.Checkpoint cp3 = casper.ensureCheckpoint(3L, orphan);
        cp3.justified = true;
        cp3.finalized = true;

        CasperService.Checkpoint finalized = casper.getLastFinalizedCheckpoint(bs);
        assertEquals(3L, finalized.getEpoch(),
            "a conflicting chain must not lower the recorded finality floor");
        assertEquals(orphan, finalized.getBlockHash());

        CasperService.Checkpoint justified = casper.getJustifiedCheckpoint(bs);
        assertEquals(2L, justified.getEpoch(),
                "an orphaned justified checkpoint must not be the vote source");

        // A derivable replacement still cannot change finalized history.
        store.useBranch("b", 2 * spe, 4 * spe);
        casper.repairStaleCheckpoints(bs);
        CasperService.Checkpoint healed = casper.getLastFinalizedCheckpoint(bs);
        assertEquals(3L, healed.getEpoch());
        assertEquals(orphan, healed.getBlockHash(),
            "finality cannot move to the replacement boundary");
    }

    // ---- finality guard: never justify/finalize an off-chain target

    @Test
    public void finalizeCheckpointRefusesATargetThatIsNotConfirmed() throws Exception {
        // The confirmed-target guard only applies once on-chain attestations
        // are the source of truth (above the activation height); lower the
        // activation so this synthetic chain is "on-chain" for the test.
        System.setProperty("net.bigtangle.pos.attestationActivation", "1");
        try {
            finalizeCheckpointGuard();
        } finally {
            System.clearProperty("net.bigtangle.pos.attestationActivation");
        }
    }

    private void finalizeCheckpointGuard() throws Exception {
        store.useBranch("b", 2 * spe, 3 * spe);

        // Parent epoch 2: finalized on the confirmed chain, so rule (a)
        // ("target justified + parent finalized => target finalizes") is live
        // for the epoch-3 target below — the guard is the only thing stopping
        // it.
        CasperService.Checkpoint parent = casper.ensureCheckpoint(2L, bs);
        parent.justified = true;
        parent.finalized = true;

        // Target epoch 3: justified, but its block is on no chain and its
        // boundary is not derivable (tip sits exactly on it), so repair is a
        // no-op and the guard is the only thing left.
        Sha256Hash orphan = Sha256Hash.of("off-chain-target".getBytes());
        store.addUnconfirmedRow(orphan, 3 * spe);
        CasperService.Checkpoint target = casper.ensureCheckpoint(3L, orphan);
        target.justified = true;

        casper.finalizeCheckpoint(3L, bs);

        assertFalse(target.finalized,
                "finalizing an off-chain target would anchor every later chain to a dead branch");

        // Positive control: the same rule still finalizes a CONFIRMED target.
        CasperService.Checkpoint okParent = casper.ensureCheckpoint(1L, bs);
        okParent.justified = true;
        okParent.finalized = true;
        CasperService.Checkpoint ok = casper.ensureCheckpoint(2L, bs);
        assertEquals(confirmedBoundary, ok.getBlockHash());
        ok.justified = true;

        casper.finalizeCheckpoint(2L, bs);
        assertTrue(ok.finalized, "a confirmed target still finalizes normally");
    }

    // ---- fixture -----------------------------------------------------------------

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Sha256Hash hashOf(String branch, long chainlength) {
        return Sha256Hash.of(("block-" + branch + "-" + chainlength).getBytes());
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
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }

    /**
     * Minimal in-memory reward chain: two sibling branches that share a parent
     * and every chainlength, differing only in which sibling sits at each
     * position — exactly the shape a boundary-race produces.
     */
    private final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<Sha256Hash, Long> chainLengths = new HashMap<>();
        final Map<String, byte[]> posState = new HashMap<>();
        final List<StakeRecord> stakes = new ArrayList<>();
        Sha256Hash tipHash;
        long tipCl = -1;

        /** A txreward row that survived a lost race: chainlength present, not confirmed. */
        void addUnconfirmedRow(Sha256Hash hash, long cl) {
            chainLengths.put(hash, cl);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        /** Installs branch {@code branch} (cl {@code from}..{@code to}) as the confirmed chain. */
        void useBranch(String branch, long from, long to) {
            confirmed.clear();
            Sha256Hash prev = Sha256Hash.of(("parent-of-" + from).getBytes());
            for (long cl = from; cl <= to; cl++) {
                Sha256Hash self = hashOf(branch, cl);
                Block b = Block.setBlock7(params, prev, Sha256Hash.of(branch.getBytes()),
                        BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                RewardInfo ri = new RewardInfo(prev, new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                blocks.put(self, b);
                chainLengths.put(self, cl);
                confirmed.add(self);
                prev = self;
            }
            tipHash = hashOf(branch, to);
            tipCl = to;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getMaxConfirmedReward":
                    return tipHash == null ? null
                            : new TXReward(tipHash, true, false, Sha256Hash.ZERO_HASH,
                                    Sha256Hash.ZERO_HASH, tipCl);
                case "get":
                    return blocks.get(args[0]);
                case "getRewardConfirmed":
                    return confirmed.contains(args[0]);
                case "getRewardChainLength": {
                    Long cl = chainLengths.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "savePosState":
                    posState.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "getPosState":
                    return posState.get(args[0] + "/" + args[1]);
                case "getActiveStakeDeposits":
                    return stakes;
                case "toString":
                    return "FakeStore(tip=" + tipCl + ")";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }
}
