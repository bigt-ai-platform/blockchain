package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N14 / LK-N7 (2026-12-13 review), Phase 6a: the read-only ancestry fold.
 *
 * <p>
 * Everything branch-derived must be a function of one anchor's own reward
 * ancestry, never of a table this node happened to write. This class performs
 * that walk once and exposes:
 *
 * <ul>
 * <li>the CONFIRMED set — every block referenced by an epoch-start beacon's
 * {@link RewardInfo#getBlocks()} at or below the read's position bound, with
 * its EARLIEST referencing chainlength (VAL-N13);</li>
 * <li>the ordered reward beacons and their positions/epochs.</li>
 * </ul>
 *
 * <p>
 * It deliberately reads no {@code stake_deposits}, {@code stake_bonds},
 * {@code stakeconf}, slash/exit ledger, leak delta or churn marker. A missing
 * referenced body is NOT a verdict: the walk only needs the beacon header, so
 * an unavailable BEACON is a missing dependency (defer). A referenced block
 * that is not stored is still a confirmed fact of this ancestry.
 *
 * <p>
 * Additive only in Phase 6a: no existing reader is switched to it yet.
 */
public final class AncestryFold {

    /** Same bound the existing ancestry readers use. */
    public static final int MAX_ANCESTRY_WALK = 4096;

    /** One reward-chain beacon on the folded ancestry, ascending by position. */
    public record Beacon(Sha256Hash hash, long chainlength, long epoch, boolean epochStart) {
    }

    /**
     * Branch-derived validator view (Phase 6b fills it; shaped here so the read
     * API is stable). {@code pubkey} is also the attester key.
     */
    public record BranchValidator(byte[] pubkey, byte[] withdrawalCredentials, BigInteger amount,
            long activatedEpoch, boolean slashed, long slashPosition, boolean exited, long exitPosition,
            Sha256Hash originStakeBlock) {
    }

    private final List<Beacon> beacons;
    private final Map<Sha256Hash, Long> confirmed;
    private final boolean complete;

    private AncestryFold(List<Beacon> beacons, Map<Sha256Hash, Long> confirmed, boolean complete) {
        this.beacons = List.copyOf(beacons);
        this.confirmed = Map.copyOf(confirmed);
        this.complete = complete;
    }

    /**
     * Walks {@code anchor}'s reward ancestry down to genesis (or the step cap).
     *
     * @param positionBound the highest chainlength whose references count for
     *                      this read; negative means no bound
     * @throws TransientCheckException when the ancestry itself is unreadable or
     *                                 incomplete (missing beacon, bad header,
     *                                 cycle, or the walk cap)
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
                // The ancestry cannot be judged without this header.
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
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        return new AncestryFold(beacons, confirmed, true);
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
     * N3 (2026-12-14 review): deterministic iteration. A HashMap order let the
     * first STAKE seen (and therefore its activation/identity) vary between
     * nodes and restarts.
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

    /** True when the walk reached genesis; this implementation only returns complete folds. */
    public boolean isComplete() {
        return complete;
    }

    /**
     * STAKE deposits confirmed on this ancestry, keyed by pubkey. Amounts of a
     * pubkey's top-ups are accumulated; the earliest confirmation fixes the
     * activation and the generation identity. The caller still uses its stored
     * row for a pubkey it already applied (that row carries the churn-adjusted
     * activation); this map is the branch-derived source for a validator this
     * node has no row for.
     *
     * @throws TransientCheckException when a confirmed STAKE body is missing or
     *                                 undecodable (the caller falls back to the
     *                                 durable confirmation ledger)
     */
    public Map<String, net.bigtai.core.StakeRecord> stakeDeposits(BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        Map<Sha256Hash, net.bigtai.core.StakeRecord> byBlock = new java.util.LinkedHashMap<>();
        java.util.List<AncestryChurnReplay.Transition> transitions = new java.util.ArrayList<>();
        for (Map.Entry<Sha256Hash, Long> e : orderedConfirmed()) {
            Block block = store.get(e.getKey());
            if (block == null) {
                throw new TransientCheckException("confirmed block body is missing: " + e.getKey());
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                byte[] pubkey = exitPubkey(block, e.getKey());
                if (pubkey != null) {
                    transitions.add(new AncestryChurnReplay.Transition(e.getKey(), pubkey, e.getValue(),
                            StakeService.evaluationEpoch(block, store, slots), false, -1L));
                }
                continue;
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
                continue;
            }
            net.bigtai.core.StakeRecord record = StakeService.stakeRecordFromBlock(block, store, params);
            if (record == null || record.getPubkey() == null) {
                // A confirmed malformed STAKE is not a validator; it also has no
                // bond output the ledger could place.
                continue;
            }
            byBlock.put(e.getKey(), record);
            transitions.add(new AncestryChurnReplay.Transition(e.getKey(), record.getPubkey(), e.getValue(),
                    StakeService.evaluationEpoch(block, store, slots), true,
                    record.getActivatedEpoch()));
        }
        // Phase 6b: a block this node applied carries the authoritative fact; a
        // block it never applied falls back to the shared churn replay (with the
        // genesis seeds counted toward the cap).
        Map<Sha256Hash, Long> replay = AncestryChurnReplay.stakeActivations(transitions,
                net.bigtai.store.GenesisValidatorSeeds.configured().size());
        Map<String, net.bigtai.core.StakeRecord> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<Sha256Hash, net.bigtai.core.StakeRecord> e : byBlock.entrySet()) {
            net.bigtai.core.StakeRecord record = e.getValue();
            long applied = StakeService.stakeActivationOf(e.getKey(), store);
            long activation = applied >= 0 ? applied
                    : replay.getOrDefault(e.getKey(), record.getActivatedEpoch());
            record.setActivatedEpoch(activation);
            String key = net.bigtai.core.Utils.HEX.encode(record.getPubkey());
            net.bigtai.core.StakeRecord existing = out.get(key);
            if (existing == null) {
                out.put(key, record);
            } else {
                existing.setAmount((existing.getAmount() == null ? java.math.BigInteger.ZERO : existing.getAmount())
                        .add(record.getAmount() == null ? java.math.BigInteger.ZERO : record.getAmount()));
            }
        }
        return out;
    }

    /** Pubkey -> earliest confirmed SLASHING position on this ancestry. */
    public Map<String, Long> slashedPositions(BlockStoreInterface store) throws BlockStoreException {
        Map<String, Long> out = new java.util.HashMap<>();
        for (Map.Entry<Sha256Hash, Long> e : orderedConfirmed()) {
            Block block = store.get(e.getKey());
            if (block == null) {
                throw new TransientCheckException("confirmed block body is missing: " + e.getKey());
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING) {
                continue;
            }
            byte[] pubkey = slashingPubkey(block, e.getKey());
            if (pubkey != null) {
                out.merge(net.bigtai.core.Utils.HEX.encode(pubkey),
                        e.getValue() > 0 ? e.getValue() - 1 : 0L, Math::min);
            }
        }
        return out;
    }

    /** Pubkey -> earliest confirmed EXIT position on this ancestry. */
    public Map<String, Long> exitedPositions(BlockStoreInterface store) throws BlockStoreException {
        Map<String, Long> out = new java.util.HashMap<>();
        for (Map.Entry<Sha256Hash, Long> e : orderedConfirmed()) {
            Block block = store.get(e.getKey());
            if (block == null) {
                throw new TransientCheckException("confirmed block body is missing: " + e.getKey());
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_EXIT) {
                continue;
            }
            byte[] pubkey = exitPubkey(block, e.getKey());
            if (pubkey != null) {
                out.merge(net.bigtai.core.Utils.HEX.encode(pubkey),
                        e.getValue() > 0 ? e.getValue() - 1 : 0L, Math::min);
            }
        }
        return out;
    }

    /**
     * The slashed validator named by a SLASHING container. Proposal equivocation
     * derives its pubkey from the election set (not available here), so it
     * DEFERS and the caller uses the durable ledger path; attestation evidence
     * names the validator directly.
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
                throw new TransientCheckException(
                        "proposal-equivocation slashing needs the ledger path at " + hash);
            }
            net.bigtai.core.AttestationData att = net.bigtai.utils.Json.jsonmapper()
                    .convertValue(data.get("attestation1"), net.bigtai.core.AttestationData.class);
            return att != null ? att.getValidatorPubkey() : null;
        } catch (TransientCheckException e) {
            throw e;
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
            return hex != null ? net.bigtai.core.Utils.HEX.decode(hex) : null;
        } catch (Exception e) {
            throw new TransientCheckException("exit payload is unreadable at " + hash, e);
        }
    }
}
