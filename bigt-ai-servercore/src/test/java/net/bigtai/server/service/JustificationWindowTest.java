package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * K1 (2026-12-07 review): finality must not stop after the attestation
 * lookback window.
 *
 * <p>At HEAD {@code justifiedOnAncestry} started from {@code {0}} and required
 * the on-chain votes for every intermediate epoch to still be inside
 * {@link CasperService#ATTESTATION_LOOKBACK_EPOCHS}. On a 15-epoch chain the
 * votes for the oldest epochs are outside the window, so epoch 13 could never
 * be justified and {@code highestJustifiedEpochOnAncestry} returned 0 forever.
 *
 * <p>The fix seeds the scan from the persisted, chain-derived checkpoints, but
 * only after verifying that the stored block hash is the boundary derived from
 * the queried tip's own ancestry. These tests pin both halves: a real prior
 * justification is carried forward, and a row from a competing branch is not.
 */
class JustificationWindowTest {

    private NetworkParameters params;
    private CasperService casper;
    private FakeStore store;
    private BlockStoreInterface bs;
    private long spe;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        casper = new CasperService();
        setField(casper, "networkParameters", params);
        store = new FakeStore();
        bs = store.proxy();
        store.useBranch("window", 1L, 25L * spe);
    }

    @Test
    void justificationIsCarriedPastTheAttestationLookback() throws Exception {
        Block tip = store.blockAt(25L * spe);
        // Epoch 14 is frozen (tip epoch 24 minus the 10-epoch inclusion
        // window). A prior pass persisted the chain-derived justified set 1..13
        // anchored to this ancestry's boundary; the fold resumes from 15.
        store.justify(14L, tip, 13L);

        long highest = casper.highestJustifiedEpochOnAncestry(tip, 24L, bs);

        assertEquals(13L, highest,
                "justification must advance past the 10-epoch vote window");
    }

    @Test
    void localCheckpointRowsNoLongerSeedJustification() throws Exception {
        Block tip = store.blockAt(25L * spe);
        // A stale ckpt row for this ancestry's boundary must be IGNORED: it is
        // written by local finality / adoption / weak-subjectivity, not a chain
        // fact. With no jstate the answer is genesis-only.
        store.checkpoint(13L, casper.boundaryOnAncestry(tip, 13L, bs));

        long highest = casper.highestJustifiedEpochOnAncestry(tip, 24L, bs);

        assertEquals(0L, highest, "ckpt_ rows are node-local and must not seed justification");
    }

    @Test
    void anAdoptedCheckpointRowCannotChangeTheAnswer() throws Exception {
        Block tip = store.blockAt(25L * spe);
        store.justify(14L, tip, 13L);
        long plain = casper.highestJustifiedEpochOnAncestry(tip, 24L, bs);

        FakeStore adopted = new FakeStore();
        adopted.useBranch("window", 1L, 25L * spe);
        Block adoptedTip = adopted.blockAt(25L * spe);
        BlockStoreInterface adoptedStore = adopted.proxy();
        adopted.justify(14L, adoptedTip, 13L);
        // A checkpoint adopted from a peer / weak-subjectivity restore. It is
        // NOT a chain fact and must not move the answer.
        adopted.checkpoint(14L, Sha256Hash.of("adopted-sibling".getBytes(StandardCharsets.UTF_8)));

        long withAdopted = casper.highestJustifiedEpochOnAncestry(adoptedTip, 24L, adoptedStore);

        assertEquals(plain, withAdopted,
                "two stores with the same chain but different ckpt_ rows must agree");
        assertEquals(13L, withAdopted);
    }

    @Test
    void aCompetingBranchCheckpointCannotSeedJustification() throws Exception {
        Block tip = store.blockAt(25L * spe);
        // A stale jstate row whose freeze hash is NOT this ancestry's freeze
        // block. Sharing boundary(epoch) is not enough: a sibling can diverge
        // inside the inclusion window.
        store.justifyWithFreeze(14L, Sha256Hash.of("other-branch".getBytes(StandardCharsets.UTF_8)), 13L);

        long highest = casper.highestJustifiedEpochOnAncestry(tip, 24L, bs);

        assertEquals(0L, highest,
                "the seed is a chain fact; a sibling's checkpoint hash must be refused");
    }

    @Test
    void aChainLongerThanTheOldStepCapIsStillDerived() throws Exception {
        // 5000 reward blocks exceeds the old 4096-step walk guard. With no
        // persisted seed the fold must still complete (genesis-only here).
        FakeStore longStore = new FakeStore();
        longStore.useBranch("long", 1L, 5000L);
        Block tip = longStore.blockAt(5000L);

        long highest = casper.highestJustifiedEpochOnAncestry(tip, Long.MAX_VALUE,
                longStore.proxy());

        assertEquals(0L, highest,
                "a long chain with no votes is derived, never deferred by a step cap");
    }

    @Test
    void aSeededSourceIsSignableByTheValidatorGuard() throws Exception {
        Block tip = store.blockAt(25L * spe);
        store.justify(14L, tip, 13L);

        long source = casper.highestJustifiedEpochOnAncestry(tip, 24L, bs);
        assertTrue(ValidatorDutyService.linkIsSignable(source, 14L),
                "the signer must publish 13 -> 14, not a surrounding 0 -> 14 vote");
        assertEquals(13L, source);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Sha256Hash hashOf(String branch, long chainlength) {
        return Sha256Hash.of(("block-" + branch + "-" + chainlength).getBytes(StandardCharsets.UTF_8));
    }

    /** Minimal reward-chain + pos_state view. */
    private final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<String, byte[]> posState = new HashMap<>();
        String branch;
        long tipCl = -1;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void useBranch(String name, long from, long to) {
            branch = name;
            Sha256Hash genesisHash = hashOf(name, 0);
            Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                    Sha256Hash.of(name.getBytes(StandardCharsets.UTF_8)),
                    BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
            genesis.setTime(1_600_000_000L);
            RewardInfo genesisRi = new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), 0);
            Transaction genesisTx = new Transaction(params);
            genesisTx.setDataClassName("RewardInfo");
            genesisTx.setData(genesisRi.toByteArray());
            genesis.addTransaction(genesisTx);
            blocks.put(genesisHash, genesis);
            blocks.put(genesis.getHash(), genesis);
            Sha256Hash prev = genesisHash;
            for (long cl = Math.max(1L, from); cl <= to; cl++) {
                Sha256Hash self = hashOf(name, cl);
                Block b = Block.setBlock7(params, prev, Sha256Hash.of(name.getBytes(StandardCharsets.UTF_8)),
                        BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                // Deterministic time so two FakeStore instances for the same
                // branch construct identical block hashes (setBlock7 defaults
                // to wall-clock seconds and could straddle a boundary).
                b.setTime(1_600_000_000L + cl);
                RewardInfo ri = new RewardInfo(prev, new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                blocks.put(self, b);
                blocks.put(b.getHash(), b);
                prev = self;
            }
            tipCl = to;
        }

        Block blockAt(long chainlength) {
            return blocks.get(hashOf(branch, chainlength));
        }

        void justify(long epoch, Block tip, long highestJustified) {
            Sha256Hash freeze = casper.boundaryOnAncestry(tip,
                    epoch + CasperService.JUSTIFICATION_INCLUSION_WINDOW_EPOCHS, bs);
            justifyWithFreeze(epoch, freeze, highestJustified);
        }

        void justifyWithFreeze(long epoch, Sha256Hash freeze, long highestJustified) {
            StringBuilder csv = new StringBuilder();
            for (long e = 0; e <= highestJustified; e++) {
                if (csv.length() > 0) {
                    csv.append(',');
                }
                csv.append(e);
            }
            posState.put("casper/jstate_" + epoch + "_" + freeze,
                    (freeze.toString() + "," + csv).getBytes(StandardCharsets.UTF_8));
        }

        /** A node-local checkpoint row, which must NOT seed justification. */
        void checkpoint(long epoch, Sha256Hash boundary) {
            posState.put("casper/ckpt_" + epoch,
                    (boundary.toString() + ",true,false").getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(args[0]);
                    if (b == null) {
                        return -1L;
                    }
                    try {
                        return new RewardInfo().parseChecked(b.getTransactions().get(0).getData())
                                .getChainlength();
                    } catch (Exception e) {
                        return -1L;
                    }
                }
                case "getRewardConfirmed":
                    return blocks.containsKey(args[0]);
                case "savePosState":
                    posState.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "getPosState":
                    return posState.get(args[0] + "/" + args[1]);
                case "getPosStateByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : posState.entrySet()) {
                        if (e.getKey().startsWith(svc)
                                && e.getKey().substring(svc.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(svc.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getPosStateKeysByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Set<String> out = new LinkedHashSet<>();
                    for (String key : posState.keySet()) {
                        if (key.startsWith(svc)
                                && key.substring(svc.length()).startsWith(prefix)) {
                            out.add(key.substring(svc.length()));
                        }
                    }
                    return out;
                }
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>();
                case "toString":
                    return "FakeStore(" + branch + ")";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }

        private Object defaultValue(Class<?> type) {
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
    }
}
