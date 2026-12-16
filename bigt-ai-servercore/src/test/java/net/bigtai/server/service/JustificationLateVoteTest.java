package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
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

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C1 (latest review): a saved justification state is a snapshot at its
 * inclusion tip, not an immutable fact for all later views.
 *
 * <p>The old code saved {@code jstate_lastEpoch} as soon as the walk reached
 * genesis, even while the tip was still inside that epoch. A vote for the same
 * epoch embedded in a later block was then never counted, because the next call
 * started folding at {@code seed.epoch + 1}. Two nodes with identical chain
 * data but different save times reached different justified sets (and therefore
 * different leak burns). This test saves early, then embeds a late vote in the
 * same epoch and proves the vote is re-read from chain data.
 */
class JustificationLateVoteTest {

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
        Field field = CasperService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(casper, params);
        store = new FakeStore();
        bs = store.proxy();
        store.useBranch("latevote", 1L, 13L * spe);
    }

    @Test
    void aLateVoteWithinTheWindowIsCountedEvenAfterAFrozenStateExist() throws Exception {
        PQKey validator = PQKey.createNew();
        store.stakes.add(new StakeRecord(validator.getPubKey(), BigInteger.TEN, new byte[] { 4 }));
        CasperService.useAttestationPolicy(params);

        // First view at epoch 11. Epoch 1 is now frozen (11 - 10) and has no
        // votes, so it persists jstate_1_<boundary>.
        Block earlyTip = store.blockAt(12L * spe);
        Set<Long> early = CasperService.justifiedOnAncestry(earlyTip.getHash(),
                store.chainlength(earlyTip), new CasperService.IncludedVotes(), earlyTip.getHash(), spe, bs);
        assertFalse(early.contains(1L));
        assertTrue(store.posState.keySet().stream().anyMatch(k -> k.startsWith("casper/jstate_1_")),
                "the early view must have persisted a frozen seed");

        // Embed a vote for epoch 1 in an ancestor at epoch 10. It is inside the
        // 10-epoch inclusion window and must be counted by the next view.
        Sha256Hash target = casper.boundaryOnAncestry(earlyTip, 1L, bs);
        Sha256Hash source = casper.boundaryOnAncestry(earlyTip, 0L, bs);
        AttestationData vote = signedVote(validator, 1L, 0L, target, source);
        Block carrier = store.blockAt(11L * spe);
        store.embed(carrier, target, vote);

        Set<Long> late = CasperService.justifiedOnAncestry(carrier.getHash(),
                store.chainlength(carrier), new CasperService.IncludedVotes(), carrier.getHash(), spe, bs);
        assertTrue(late.contains(1L),
                "a vote embedded inside the inclusion window must still justify the epoch");
    }

    private AttestationData signedVote(PQKey key, long targetEpoch, long sourceEpoch,
            Sha256Hash target, Sha256Hash source) {
        AttestationData a = new AttestationData();
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target);
        a.setTargetCheckpoint(target);
        a.setSourceCheckpoint(source);
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), targetEpoch, params.getSlotsPerEpoch()));
        AttestationSigner.sign(a, key, params);
        net.bigtai.core.ValidatorPubkeyIndex.register(key.getPubKey());
        return a;
    }

    /** Minimal reward chain + pos_state + stake view. */
    private final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<String, byte[]> posState = new HashMap<>();
        final List<StakeRecord> stakes = new ArrayList<>();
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
            RewardInfo genesisRi = new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), 0);
            Transaction genesisTx = new Transaction(params);
            genesisTx.setDataClassName("RewardInfo");
            genesisTx.setData(genesisRi.toByteArray());
            genesis.addTransaction(genesisTx);
            blocks.put(genesisHash, genesis);
            blocks.put(genesis.getHash(), genesis);
            // Reward links use the REAL block hashes (as the production chain
            // does); the fake per-length key only makes blockAt() convenient.
            Sha256Hash prev = genesis.getHash();
            for (long cl = Math.max(1L, from); cl <= to; cl++) {
                Sha256Hash self = hashOf(name, cl);
                Block b = Block.setBlock7(params, prev, Sha256Hash.of(name.getBytes(StandardCharsets.UTF_8)),
                        BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
                RewardInfo ri = new RewardInfo(prev, new HashSet<>(), cl);
                Transaction tx = new Transaction(params);
                tx.setDataClassName("RewardInfo");
                tx.setData(ri.toByteArray());
                b.addTransaction(tx);
                blocks.put(self, b);
                blocks.put(b.getHash(), b);
                prev = b.getHash();
            }
            tipCl = to;
        }

        Block blockAt(long chainlength) {
            return blocks.get(hashOf(branch, chainlength));
        }

        long chainlength(Block block) {
            try {
                return new RewardInfo().parseChecked(block.getTransactions().get(0).getData())
                        .getChainlength();
            } catch (Exception e) {
                return -1L;
            }
        }

        void embed(Block carrier, Sha256Hash targetBlock, AttestationData vote) throws Exception {
            SlotData sd = new SlotData(vote.getSlot(), vote.getEpoch(), 0L, targetBlock);
            sd.setAttestations(new ArrayList<>(List.of(vote)));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
            carrier.addTransaction(SlotDataCodec.toTransaction(params, sd));
            // The transaction is part of the header hash; re-key the tip.
            blocks.put(carrier.getHash(), carrier);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(args[0]);
                    return b == null ? -1L : chainlength(b);
                }
                case "getRewardConfirmed":
                    return blocks.containsKey(args[0]);
                case "getMaxConfirmedReward":
                    return null;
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
                    return stakes;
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

    private static Sha256Hash hashOf(String branch, long chainlength) {
        return Sha256Hash.of(("block-" + branch + "-" + chainlength).getBytes(StandardCharsets.UTF_8));
    }
}
