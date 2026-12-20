package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C1 regression: the justification denominator for target epoch E is ONE
 * immutable active-stake snapshot at E's fixed end position, not a fresh
 * stake set per embedded copy's anchor. The old per-copy read let a vote from
 * a validator active only at an EARLY copy anchor combine with a later copy's
 * weight against a SMALLER later total, justifying an epoch the epoch-end
 * active stake never supported.
 */
class VoteFoldEpochStakeSnapshotTest {

    @Test
    void anExitedValidatorsEarlyVoteCannotSumWithALaterVoteAgainstASmallerTotal() throws Exception {
        NetworkParameters params = TestParams.get();
        long slots = params.getSlotsPerEpoch();
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        Chain chain = new Chain(params, slots, a, b, c);

        // B votes at an early copy anchor (B is active there), A votes later
        // after B has left. The fixed epoch-end set is {A, C}: B's vote must
        // not count, and A alone is 1 of 2, not a 2/3 supermajority.
        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        votes.record(vote(b, 1L, 0L, chain.targetCheckpoint.getHash(), chain.genesis.getHash()),
                slots + 1, chain.earlyAnchor.getHash());
        votes.record(vote(a, 1L, 0L, chain.targetCheckpoint.getHash(), chain.genesis.getHash()),
                slots + 2, chain.lateAnchor.getHash());

        CasperService.VoteFoldResult fold = CasperService.foldVotes(votes, Set.of(0L),
                chain.branchTip.getHash(), chain.branchChainlength, slots, chain.store.proxy(), null,
                new HashMap<>());

        assertFalse(fold.justified.contains(1L),
                "a vote counted while B was active must not combine with a later vote against the smaller epoch-end total");
        assertTrue(fold.chosen(1L).containsKey(Utils.HEX.encode(a.getPubKey())),
                "precondition: the in-snapshot late vote is still selected");
    }

    @Test
    void anEpochEndSupermajorityStillJustifiesUnderTheFixedSnapshot() throws Exception {
        NetworkParameters params = TestParams.get();
        long slots = params.getSlotsPerEpoch();
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        Chain chain = new Chain(params, slots, a, b, c);

        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        votes.record(vote(a, 1L, 0L, chain.targetCheckpoint.getHash(), chain.genesis.getHash()),
                slots + 2, chain.lateAnchor.getHash());
        votes.record(vote(c, 1L, 0L, chain.targetCheckpoint.getHash(), chain.genesis.getHash()),
                slots + 2, chain.lateAnchor.getHash());

        CasperService.VoteFoldResult fold = CasperService.foldVotes(votes, Set.of(0L),
                chain.branchTip.getHash(), chain.branchChainlength, slots, chain.store.proxy(), null,
                new HashMap<>());

        assertTrue(fold.justified.contains(1L),
                "both validators active at the fixed epoch end justify the epoch");
    }

    @Test
    void aFoldTipInsideTheTargetEpochHasNoFixedSnapshotAndCannotJustify() throws Exception {
        NetworkParameters params = TestParams.get();
        long slots = params.getSlotsPerEpoch();
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        // Tip is inside target epoch 1 (epoch end is 2*slots-1). The store's
        // bound clamps to the CURRENT tip, so the old code took a moving
        // denominator and justified against it.
        Chain chain = new Chain(params, slots, slots + 5, a, b, c);

        CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
        votes.record(vote(a, 1L, 0L, chain.targetCheckpoint.getHash(), chain.genesis.getHash()),
                slots + 2, chain.lateAnchor.getHash());
        votes.record(vote(c, 1L, 0L, chain.targetCheckpoint.getHash(), chain.genesis.getHash()),
                slots + 2, chain.lateAnchor.getHash());

        CasperService.VoteFoldResult fold = CasperService.foldVotes(votes, Set.of(0L),
                chain.branchTip.getHash(), chain.branchChainlength, slots, chain.store.proxy(), null,
                new HashMap<>());

        assertFalse(fold.justified.contains(1L),
                "an in-progress target epoch must not be justified against its current-tip denominator");
        assertTrue(fold.chosen(1L).isEmpty(),
                "the fixed epoch-end stake snapshot is unavailable until the tip reaches the epoch end");
    }

    private static AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch,
            Sha256Hash targetCheckpoint, Sha256Hash sourceCheckpoint) {
        AttestationData a = new AttestationData();
        a.setEpoch(0L);
        a.setSlot(0L);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(targetCheckpoint);
        a.setSourceCheckpoint(sourceCheckpoint);
        a.setTargetCheckpoint(targetCheckpoint);
        a.setValidatorPubkey(key.getPubKey());
        return a;
    }

    private static final class Chain {
        final NetworkParameters params;
        final long branchChainlength;
        final Block genesis;
        final Block targetCheckpoint;
        final Block earlyAnchor;
        final Block lateAnchor;
        final Block branchTip;
        final FixtureStore store = new FixtureStore();

        Chain(NetworkParameters params, long slots, PQKey... keys) throws Exception {
            this(params, slots, 2L * slots - 1L, keys);
        }

        Chain(NetworkParameters params, long slots, long tipCl, PQKey... keys) throws Exception {
            this.params = params;
            genesis = UtilGeneseBlock.createGenesis(params);
            store.blocks.put(genesis.getHash(), genesis);
            List<Block> byCl = new ArrayList<>();
            byCl.add(genesis);
            Block prev = genesis;
            for (long cl = 1; cl <= tipCl; cl++) {
                Block b = BranchFactTestSupport.beacon(params, prev, prev.getHash(), cl, Set.of());
                byCl.add(b);
                store.blocks.put(b.getHash(), b);
                prev = b;
            }
            branchTip = prev;
            branchChainlength = tipCl;
            targetCheckpoint = byCl.get((int) slots);
            earlyAnchor = byCl.get((int) slots + 1);
            lateAnchor = byCl.get((int) slots + 2);
            List<StakeRecord> activeAtEnd = new ArrayList<>();
            activeAtEnd.add(record(keys[0]));
            activeAtEnd.add(record(keys[2]));
            List<StakeRecord> activeEarly = new ArrayList<>(activeAtEnd);
            activeEarly.add(record(keys[1]));
            store.earlyAnchor = earlyAnchor.getHash();
            store.earlyActive = activeEarly;
            store.endActive = activeAtEnd;
        }

        private static StakeRecord record(PQKey key) {
            StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                    key.getPubKeyHash());
            r.setActivatedEpoch(0L);
            return r;
        }
    }

    private static final class FixtureStore {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        Sha256Hash earlyAnchor;
        List<StakeRecord> earlyActive;
        List<StakeRecord> endActive;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "get":
                                return blocks.get((Sha256Hash) args[0]);
                            case "getActiveStakeDepositsOnAncestry": {
                                Sha256Hash anchor = args.length > 1 ? (Sha256Hash) args[1] : null;
                                if (anchor != null && anchor.equals(earlyAnchor)) {
                                    return new ArrayList<>(earlyActive);
                                }
                                return new ArrayList<>(endActive);
                            }
                            case "toString":
                                return "VoteFoldEpochStakeSnapshotStore";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            case "getRewardChainLength":
                                return -1L;
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive()) {
                return null;
            }
            if (type == boolean.class) {
                return false;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == int.class) {
                return 0;
            }
            return 0;
        }
    }
}
