package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N14 / LK-N7 (2026-12-13 review), Phase 6a: the read-only ancestry fold.
 *
 * <p>
 * Everything branch-derived must be a function of one anchor's own reward
 * ancestry, never of a table this node happened to write. The fold records the
 * CONFIRMED set (every block referenced by an epoch-start beacon at or below the
 * read's position bound, with its EARLIEST referencing chainlength) and derives
 * the branch's validators, offences and leak-webs from that set.
 *
 * <p>
 * 2026-12-14 review:
 * <ul>
 * <li><b>N3</b> — every derivation iterates in {@code (position, hash)} order;
 * a re-stake after an exit starts a new generation, so an old bond/offence does
 * not carry.</li>
 * <li><b>N10</b> — slash/exit positions are {@code L-1}, matching the stored
 * records.</li>
 * <li><b>N13</b> — only a genuinely pruned ancestry ({@link PrunedAncestryException})
 * may use the durable-ledger fallback; a missing row or store failure defers.</li>
 * <li><b>N15</b> — each confirmed body is read once per derivation and the
 * confirmed set is capped.</li>
 * </ul>
 */
public final class AncestryFold {

    /** Same bound the existing ancestry readers use. */
    public static final int MAX_ANCESTRY_WALK = 4096;

    /**
     * N15: a fixed read budget for the confirmed set. The walk can reach 4096
     * beacons, each with references; a branch claiming more confirmed blocks than
     * this is not a legitimate read and DEFERS.
     */
    public static final int MAX_CONFIRMED_BLOCKS = 200_000;

    /**
     * N13: the ancestry is genuinely pruned (the block row exists but its bytes
     * are blanked). This is the only condition under which the reader may fall
     * back to the durable confirmation ledger; every other transient is missing
     * state and must defer.
     */
    public static class PrunedAncestryException extends TransientCheckException {
        private static final long serialVersionUID = 1L;

        public PrunedAncestryException(String message) {
            super(message);
        }
    }

    /** One reward-chain beacon on the folded ancestry, ascending by position. */
    public record Beacon(Sha256Hash hash, long chainlength, long epoch, boolean epochStart) {
    }

    /** Branch-derived validator view (Phase 6b shape). {@code pubkey} is also the attester key. */
    public record BranchValidator(byte[] pubkey, byte[] withdrawalCredentials, BigInteger amount,
            long activatedEpoch, boolean slashed, long slashPosition, boolean exited, long exitPosition,
            Sha256Hash originStakeBlock) {
    }

    /**
     * One derivation of the fold: the current generation per pubkey and the
     * earliest offence position per pubkey (already {@code L-1}).
     */
    public record Derived(Map<String, StakeRecord> stakes, Map<String, Long> slashed,
            Map<String, Long> exited) {
    }

    private record Event(long position, Sha256Hash blockHash, byte[] pubkey, boolean stake, boolean slash,
            boolean exit, StakeRecord record) {
    }

    private static final class Generation {
        final Sha256Hash startBlock;
        final long startPosition;
        final StakeRecord startRecord;
        BigInteger amount;
        long activation;
        boolean ended;

        Generation(Sha256Hash startBlock, long startPosition, StakeRecord startRecord, BigInteger amount,
                long activation) {
            this.startBlock = startBlock;
            this.startPosition = startPosition;
            this.startRecord = startRecord;
            this.amount = amount == null ? BigInteger.ZERO : amount;
            this.activation = activation;
        }
    }

    private final List<Beacon> beacons;
    private final Map<Sha256Hash, Long> confirmed;
    private final boolean complete;
    private final NetworkParameters params;

    private AncestryFold(List<Beacon> beacons, Map<Sha256Hash, Long> confirmed, boolean complete,
            NetworkParameters params) {
        this.beacons = List.copyOf(beacons);
        this.confirmed = Map.copyOf(confirmed);
        this.complete = complete;
        this.params = params;
    }

    /**
     * Walks {@code anchor}'s reward ancestry down to genesis (or the step cap).
     *
     * @param positionBound the highest chainlength whose references count for
     *                      this read; negative means no bound
     * @throws PrunedAncestryException when a needed beacon is blanked by the prune
     * @throws TransientCheckException on any other unreadable/incomplete ancestry
     */
    public static AncestryFold walk(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        if (anchor == null) {
            throw new TransientCheckException("ancestry anchor is missing");
        }
        if (store == null) {
            throw new TransientCheckException("ancestry store is missing");
        }
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        List<Beacon> beacons = new ArrayList<>();
        Map<Sha256Hash, Long> confirmed = new HashMap<>();
        Set<Sha256Hash> visited = new HashSet<>();
        Sha256Hash cursor = anchor;
        boolean complete = false;
        int steps = 0;
        while (cursor != null) {
            if (steps++ >= MAX_ANCESTRY_WALK) {
                break;
            }
            if (!visited.add(cursor)) {
                throw new TransientCheckException("ancestry cycle at " + cursor);
            }
            Block block = store.get(cursor);
            if (block == null) {
                if (store.isBlockPruned(cursor)) {
                    throw new PrunedAncestryException("ancestry block is pruned: " + cursor);
                }
                throw new TransientCheckException("ancestry block is missing: " + cursor);
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                complete = true;
                break;
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                // A container between beacons: continue through the DAG parent.
                cursor = block.getPrevBlockHash();
                continue;
            }
            RewardInfo ri = rewardInfo(block, cursor);
            long chainlength = ri.getChainlength();
            if (chainlength < 0) {
                throw new TransientCheckException("reward position is missing at " + cursor);
            }
            if (positionBound < 0 || chainlength <= positionBound) {
                if (ri.getBlocks() != null) {
                    for (Sha256Hash referenced : ri.getBlocks()) {
                        if (referenced != null) {
                            // Earliest confirmation wins (VAL-N13): a later
                            // re-reference must not move the position.
                            confirmed.merge(referenced, chainlength, Math::min);
                            if (confirmed.size() > MAX_CONFIRMED_BLOCKS) {
                                // N15: bound the walk's memory, not just the
                                // final derive. A branch claiming more confirmed
                                // blocks than this is not a legitimate read.
                                throw new TransientCheckException(
                                        "ancestry confirmed set exceeds the read budget at " + anchor
                                                + ": " + confirmed.size());
                            }
                        }
                    }
                }
                boolean epochStart = slots > 0
                        && SlotService.isEpochStartBeacon(block, ri, slots);
                beacons.add(new Beacon(cursor, chainlength,
                        slots > 0 ? chainlength / slots : 0L, epochStart));
            }
            cursor = ri.getPrevRewardHash();
        }
        if (!complete) {
            throw new TransientCheckException(
                    "ancestry walk from " + anchor + " did not reach genesis within " + MAX_ANCESTRY_WALK);
        }
        if (confirmed.size() > MAX_CONFIRMED_BLOCKS) {
            throw new TransientCheckException(
                    "ancestry confirmed set exceeds the read budget at " + anchor + ": " + confirmed.size());
        }
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        return new AncestryFold(beacons, confirmed, true, params);
    }

    private static RewardInfo rewardInfo(Block beacon, Sha256Hash hash) {
        if (beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                || beacon.getTransactions().get(0).getData() == null) {
            throw new TransientCheckException("reward header is missing at " + hash);
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null) {
                throw new TransientCheckException("reward header is unreadable at " + hash);
            }
            return ri;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("reward header is unreadable at " + hash, e);
        }
    }

    /** Reward beacons on this ancestry, ascending by chainlength. */
    public List<Beacon> beacons() {
        return beacons;
    }

    /** Confirmed block -> earliest referencing chainlength. */
    public Map<Sha256Hash, Long> confirmedBlocks() {
        return confirmed;
    }

    /**
     * N3: deterministic iteration. A HashMap order let the first STAKE seen (and
     * therefore its activation/identity) vary between nodes and restarts.
     */
    private List<Map.Entry<Sha256Hash, Long>> orderedConfirmed() {
        List<Map.Entry<Sha256Hash, Long>> ordered = new ArrayList<>(confirmed.entrySet());
        ordered.sort(Comparator.comparingLong((Map.Entry<Sha256Hash, Long> e) -> e.getValue())
                .thenComparing(e -> e.getKey().toString()));
        return ordered;
    }

    /** The earliest confirmation position of {@code block}, or null when not on this ancestry. */
    public Long positionOf(Sha256Hash block) {
        return confirmed.get(block);
    }

    /** True when the walk reached genesis. */
    public boolean isComplete() {
        return complete;
    }

    /** Derives the current validator generations and offences in one pass. */
    public Derived derive(BlockStoreInterface store) throws BlockStoreException {
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        // N15: read every confirmed body once.
        Map<Sha256Hash, Block> bodies = new HashMap<>();
        for (Map.Entry<Sha256Hash, Long> e : orderedConfirmed()) {
            Block body = store.get(e.getKey());
            if (body == null) {
                if (store.isBlockPruned(e.getKey())) {
                    throw new PrunedAncestryException("confirmed block body is pruned: " + e.getKey());
                }
                throw new TransientCheckException("confirmed block body is missing: " + e.getKey());
            }
            bodies.put(e.getKey(), body);
        }

        List<Event> events = new ArrayList<>();
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        for (Map.Entry<Sha256Hash, Long> e : orderedConfirmed()) {
            Block block = bodies.get(e.getKey());
            long position = e.getValue();
            if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                StakeRecord record = StakeService.stakeRecordFromBlock(block, store, params);
                if (record == null || record.getPubkey() == null) {
                    continue;
                }
                events.add(new Event(position, e.getKey(), record.getPubkey(), true, false, false, record));
                transitions.add(new AncestryChurnReplay.Transition(e.getKey(), record.getPubkey(), position,
                        StakeService.evaluationEpoch(block, store, slots), true, record.getActivatedEpoch()));
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                byte[] pubkey = exitPubkey(block, e.getKey());
                if (pubkey != null) {
                    events.add(new Event(position, e.getKey(), pubkey, false, false, true, null));
                    transitions.add(new AncestryChurnReplay.Transition(e.getKey(), pubkey, position,
                            StakeService.evaluationEpoch(block, store, slots), false, -1L));
                }
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
                byte[] pubkey = slashingPubkey(block, e.getKey());
                if (pubkey != null) {
                    events.add(new Event(position, e.getKey(), pubkey, false, true, false, null));
                }
            }
        }
        events.sort(Comparator.comparingLong(Event::position)
                .thenComparing(ev -> ev.blockHash().toString()));

        // Phase 6b: the applied fact wins; a never-applied block uses the replay.
        Map<Sha256Hash, Long> replay = AncestryChurnReplay.stakeActivations(transitions,
                net.bigtai.store.GenesisValidatorSeeds.configured().size());

        // N3/N10: deterministic grouping. STAKEs at one confirmation position
        // open their generation BEFORE the offences at that same position are
        // attached, so a STAKE and its proof confirmed in the same beacon do not
        // depend on the hash tie-break. Across positions the order is ascending:
        // a later STAKE before an offence is a top-up, and a STAKE after an
        // exit/slash starts a NEW generation. An offence is attached to the
        // generation current at its confirmation, so a previous generation's
        // slash/exit does not carry into a re-stake. Its effective position is
        // L-1, matching the stored records.
        Map<String, Generation> current = new LinkedHashMap<>();
        Map<String, Long> slashed = new HashMap<>();
        Map<String, Long> exited = new HashMap<>();
        // Item 11 (2026-12-19 review): apply REJECTS a STAKE for a key whose
        // current generation was slashed or exited (H6/R-12) — the row stays
        // retired and no bond is recorded. The fold used to open a fresh
        // generation instead, so the rejected deposit still got an activation
        // fact and counted in the active set.
        java.util.Set<String> endedByOffence = new java.util.HashSet<>();
        int index = 0;
        while (index < events.size()) {
            long position = events.get(index).position();
            int end = index;
            while (end < events.size() && events.get(end).position() == position) {
                end++;
            }
            for (int i = index; i < end; i++) {
                Event ev = events.get(i);
                if (!ev.stake()) {
                    continue;
                }
                String pubkeyHex = Utils.HEX.encode(ev.pubkey());
                Generation generation = current.get(pubkeyHex);
                if (generation != null && generation.ended && endedByOffence.contains(pubkeyHex)) {
                    // Item 11: mirror apply's rejection. A slashed/exited key is
                    // retired for good; a later STAKE must not resurrect it.
                    continue;
                }
                if (generation == null || generation.ended) {
                    // N3: a new generation starts clean. An offence recorded for
                    // the retired generation must not mark the new deposit.
                    slashed.remove(pubkeyHex);
                    exited.remove(pubkeyHex);
                    long applied = StakeService.stakeActivationOf(ev.blockHash(), store);
                    long activation = applied >= 0 ? applied
                            : replay.getOrDefault(ev.blockHash(), ev.record().getActivatedEpoch());
                    current.put(pubkeyHex, new Generation(ev.blockHash(), ev.position(), ev.record(),
                            ev.record().getAmount(), activation));
                } else {
                    generation.amount = generation.amount.add(
                            ev.record().getAmount() == null ? BigInteger.ZERO : ev.record().getAmount());
                }
            }
            for (int i = index; i < end; i++) {
                Event ev = events.get(i);
                if (ev.stake()) {
                    continue;
                }
                String pubkeyHex = Utils.HEX.encode(ev.pubkey());
                Generation generation = current.get(pubkeyHex);
                if (generation == null) {
                    // An offence with no STAKE generation of its own on this
                    // branch belongs to an earlier generation (or an off-branch
                    // stake) and must not mark the next generation.
                    continue;
                }
                long effective = ev.position() > 0 ? ev.position() - 1 : 0L;
                if (ev.slash()) {
                    slashed.merge(pubkeyHex, effective, Math::min);
                } else if (ev.exit()) {
                    exited.merge(pubkeyHex, effective, Math::min);
                }
                generation.ended = true;
                endedByOffence.add(pubkeyHex);
            }
            index = end;
        }

        Map<String, StakeRecord> stakes = new LinkedHashMap<>();
        for (Map.Entry<String, Generation> e : current.entrySet()) {
            Generation g = e.getValue();
            StakeRecord record = new StakeRecord(g.startRecord.getPubkey(), g.amount,
                    g.startRecord.getWithdrawalCredentials());
            record.setBlockHash(g.startBlock);
            record.setTxHash(g.startRecord.getTxHash());
            record.setActivatedEpoch(g.activation);
            stakes.put(e.getKey(), record);
        }
        return new Derived(stakes, slashed, exited);
    }

    /**
     * Item 8 (2026-12-19 review): the churn-adjusted activation of {@code stake}
     * from a BOUNDED window ending at the confirming beacon.
     *
     * <p>The full fold requires a walk to genesis, which a chain older than
     * {@link #MAX_ANCESTRY_WALK} beacons cannot satisfy — so the S1 writer went
     * silent on every real chain. Only transitions in the deposit's apply epoch
     * consume its churn slot, and those are confirmed within a couple of epochs
     * of the confirming beacon, so a short window reproduces apply exactly. The
     * active-set size used for the churn cap is the store's chain-derived set at
     * that epoch.</p>
     *
     * @return the activation epoch, or -1 when the window cannot place the
     *         deposit (the caller must not invent a fact)
     */
    public static long activationFromWindow(Sha256Hash stakeBlockHash, Block confirmingBeacon,
            BlockStoreInterface store, NetworkParameters params) throws BlockStoreException {
        if (stakeBlockHash == null || confirmingBeacon == null || store == null || params == null) {
            return -1L;
        }
        Block stake = store.get(stakeBlockHash);
        if (stake == null) {
            return -1L;
        }
        long slots = params.getSlotsPerEpoch();
        // 2026-12-20 review item 6: the activation fact is derived from the
        // CONFIRMING beacon's epoch, not the STAKE parent's epoch. A STAKE built
        // on genesis (or any old beacon) and confirmed much later used to write
        // a fact at epoch ~2, retroactively making a ledger-only stake active in
        // earlier elections. The confirmation position cannot be chosen by the
        // submitter and is the chain fact every node shares.
        long applyEpoch = StakeService.evaluationEpoch(stake, store, slots);
        // The confirming beacon's epoch is a FLOOR on the deposit's activation:
        // a STAKE built on genesis and confirmed much later must not be exposed
        // for earlier elections. The churn scheduling still uses the STAKE's own
        // apply epoch, so this replay matches the apply path exactly.
        long confirmingChainlength = confirmingBeacon.getBlockType() == BlockType.BLOCKTYPE_BEACON
                ? beaconOwnChainlength(confirmingBeacon, store)
                : StakeService.chainPositionOf(confirmingBeacon, store);
        long confirmingEpoch = confirmingChainlength >= 0 ? confirmingChainlength / slots : -1L;
        long floor = Math.max(0L, (applyEpoch - 2L) * slots);
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
        Sha256Hash cursor = confirmingBeacon.getHash();
        int steps = 0;
        while (cursor != null && steps++ < MAX_ANCESTRY_WALK) {
            Block beacon = store.get(cursor);
            if (beacon == null) {
                return -1L;
            }
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                cursor = beacon.getPrevBlockHash();
                continue;
            }
            RewardInfo ri;
            try {
                ri = rewardInfo(beacon, cursor);
            } catch (TransientCheckException e) {
                return -1L;
            }
            if (ri.getChainlength() < 0) {
                return -1L;
            }
            long position = ri.getChainlength();
            if (ri.getBlocks() != null) {
                for (Sha256Hash referenced : ri.getBlocks()) {
                    if (referenced == null || !seen.add(referenced)) {
                        continue;
                    }
                    Block child = store.get(referenced);
                    if (child == null) {
                        continue;
                    }
                    if (child.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                        StakeRecord record = StakeService.stakeRecordFromBlock(child, store, params);
                        if (record != null && record.getPubkey() != null) {
                            long childApplyEpoch = StakeService.evaluationEpoch(child, store, slots);
                            long baseActivation = record.getActivatedEpoch();
                            if (stakeBlockHash.equals(referenced) && confirmingEpoch >= 0) {
                                // 2026-12-20 review item 6: the deposit under
                                // evaluation cannot activate before the beacon
                                // that confirms it. The churn position is still
                                // the STAKE's own apply epoch, so the replay
                                // matches the real apply.
                                baseActivation = Math.max(baseActivation, confirmingEpoch);
                            }
                            transitions.add(new AncestryChurnReplay.Transition(referenced,
                                    record.getPubkey(), position, childApplyEpoch, true,
                                    baseActivation));
                        }
                    } else if (child.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                        byte[] pubkey = exitPubkey(child, referenced);
                        if (pubkey != null) {
                            transitions.add(new AncestryChurnReplay.Transition(referenced, pubkey,
                                    position, StakeService.evaluationEpoch(child, store, slots), false,
                                    -1L));
                        }
                    }
                }
            }
            if (position <= floor) {
                break;
            }
            cursor = ri.getPrevRewardHash();
        }
        if (transitions.isEmpty()) {
            return -1L;
        }
        long seedActive = 0L;
        try {
            List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(applyEpoch,
                    confirmingBeacon.getHash());
            seedActive = active == null ? 0L : active.size();
        } catch (Exception e) {
            return -1L;
        }
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(transitions, seedActive);
        Long activation = activations.get(stakeBlockHash);
        return activation == null ? -1L : activation;
    }

    /** The beacon's OWN reward chainlength (not its parent's position). */
    private static long beaconOwnChainlength(Block beacon, BlockStoreInterface store)
            throws BlockStoreException {
        if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()) {
            return -1L;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            return ri == null ? -1L : ri.getChainlength();
        } catch (Exception e) {
            throw new TransientCheckException(
                    "confirming beacon position is unreadable for " + beacon.getHashAsString(), e);
        }
    }

    /** Current-generation STAKE deposits confirmed on this ancestry, keyed by pubkey. */
    public Map<String, StakeRecord> stakeDeposits(BlockStoreInterface store, NetworkParameters ignored)
            throws BlockStoreException {
        return derive(store).stakes();
    }

    /** Pubkey -> earliest relevant confirmed SLASHING position (L-1) on this ancestry. */
    public Map<String, Long> slashedPositions(BlockStoreInterface store) throws BlockStoreException {
        return derive(store).slashed();
    }

    /** Pubkey -> earliest relevant confirmed EXIT position (L-1) on this ancestry. */
    public Map<String, Long> exitedPositions(BlockStoreInterface store) throws BlockStoreException {
        return derive(store).exited();
    }

    /**
     * The slashed validator named by a SLASHING container. Proposal equivocation
     * derives its pubkey from the election set (not available here); skipping it
     * (rather than throwing) keeps one such container from disabling the whole
     * branch read. Attestation evidence names the validator directly.
     */
    private static byte[] slashingPubkey(Block block, Sha256Hash hash) {
        try {
            if (block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0).getData() == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = net.bigtai.utils.Json.jsonmapper()
                    .readValue(block.getTransactions().get(0).getData(), Map.class);
            if (Boolean.TRUE.equals(data.get("proposal"))) {
                // A proposal slash cannot be resolved without the election set.
                // Do not disable the reader; the durable ledger still marks a
                // local row, and this is a documented fold-only limitation.
                return null;
            }
            net.bigtai.core.AttestationData att = net.bigtai.utils.Json.jsonmapper()
                    .convertValue(data.get("attestation1"), net.bigtai.core.AttestationData.class);
            return att != null ? att.getValidatorPubkey() : null;
        } catch (Exception e) {
            throw new TransientCheckException("slashing evidence is unreadable at " + hash, e);
        }
    }

    private static byte[] exitPubkey(Block block, Sha256Hash hash) {
        try {
            if (block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0).getData() == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = net.bigtai.utils.Json.jsonmapper()
                    .readValue(block.getTransactions().get(0).getData(), Map.class);
            String hex = (String) data.get("pubkey");
            return hex != null ? Utils.HEX.decode(hex) : null;
        } catch (Exception e) {
            throw new TransientCheckException("exit payload is unreadable at " + hash, e);
        }
    }
}
