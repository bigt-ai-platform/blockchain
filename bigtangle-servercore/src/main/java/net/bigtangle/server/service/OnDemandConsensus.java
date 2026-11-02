package net.bigtangle.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;

public final class OnDemandConsensus {
    private static volatile long activationHeight = -1;
    private static final String SERVICE = "ondemand";

    private OnDemandConsensus() { }

    public record Snapshot(List<StakeRecord> validators, Set<String> voters) { }

    public record LifecycleUndo(List<StakeRecord> deposits, boolean complete) { }

    public static void configure(long height) {
        if (height != -1 && height < 2) {
            throw new IllegalArgumentException("pos.onDemandActivationChainLength must be -1 or at least 2");
        }
        activationHeight = height;
    }

    public static long activationHeight() { return activationHeight; }

    public static boolean active(long chainlength) {
        return activationHeight >= 2 && chainlength >= activationHeight;
    }

    public static RewardInfo rewardInfo(Block block) throws BlockStoreException {
        try {
            return new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
        } catch (Exception error) {
            throw new BlockStoreException("Invalid on-demand reward info", error);
        }
    }

    public static boolean active(Block block) throws BlockStoreException {
        return block.getBlockType() == BlockType.BLOCKTYPE_BEACON && active(rewardInfo(block).getChainlength());
    }

    public static Snapshot snapshot(Sha256Hash parent, BlockStoreInterface store) throws BlockStoreException {
        byte[] bytes = store.getPosState(SERVICE, "snapshot_" + parent);
        if (bytes == null) {
            throw new BlockStoreException("Missing on-demand parent snapshot " + parent);
        }
        try {
            Snapshot snapshot = Json.jsonmapper().readValue(bytes, Snapshot.class);
            if (snapshot.validators() == null || snapshot.validators().isEmpty() || snapshot.voters() == null) {
                throw new IllegalArgumentException("empty or incomplete snapshot");
            }
            return snapshot;
        } catch (Exception error) {
            throw new BlockStoreException("Invalid on-demand parent snapshot " + parent, error);
        }
    }

    public static void recordSnapshot(Block beacon, long slotsPerEpoch, BlockStoreInterface store)
            throws BlockStoreException {
        try {
            RewardInfo reward = rewardInfo(beacon);
            if (!active(reward.getChainlength() + 1)) {
                return;
            }
            if (store.getPosState(SERVICE, "snapshot_" + beacon.getHash()) != null) {
                return;
            }
            List<StakeRecord> validators = new ArrayList<>(
                    store.getActiveStakeDeposits(reward.getChainlength() / slotsPerEpoch));
            validators.sort(Comparator.comparing(validator -> Utils.HEX.encode(validator.getPubkey())));
            Set<String> voters = new HashSet<>();
            Set<Sha256Hash> visited = new HashSet<>();
            Sha256Hash cursor = beacon.getHash();
            for (long depth = 0; depth < CasperService.ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch; depth++) {
                if (cursor == null || !visited.add(cursor)) {
                    throw new BlockStoreException("Incomplete on-demand vote history");
                }
                Block ancestor = cursor.equals(beacon.getHash()) ? beacon : store.get(cursor);
                if (ancestor == null) {
                    throw new BlockStoreException("Missing on-demand vote ancestor " + cursor);
                }
                if (ancestor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    break;
                }
                for (AttestationData vote : CasperService.embeddedAttestationsOf(ancestor)) {
                    voters.add(Utils.HEX.encode(vote.getValidatorPubkey()));
                }
                cursor = rewardInfo(ancestor).getPrevRewardHash();
            }
            store.savePosState(SERVICE, "snapshot_" + beacon.getHash(),
                    Json.jsonmapper().writeValueAsBytes(new Snapshot(validators, voters)));
        } catch (BlockStoreException error) {
            throw error;
        } catch (Exception error) {
            throw new BlockStoreException("Cannot freeze on-demand parent state", error);
        }
    }

    public static long proposer(long slot, Sha256Hash parent, BlockStoreInterface store) throws BlockStoreException {
        return SlotService.selectProposerForSlot(slot, snapshot(parent, store).validators(), parent.getBytes());
    }

    public static synchronized boolean reserveProposal(long slot, byte[] pubkey, BlockStoreInterface store)
            throws BlockStoreException {
        String key = "proposal_" + Utils.HEX.encode(pubkey);
        byte[] saved = store.getPosState("duty", key);
        if (saved == null) {
            saved = store.getPosState("duty", "proposed_slot");
        }
        if (saved != null && Long.parseLong(new String(saved, java.nio.charset.StandardCharsets.UTF_8)) >= slot) {
            return false;
        }
        byte[] record = Long.toString(slot).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        store.savePosState("duty", key, record);
        store.savePosState("duty", "proposed_slot", record);
        store.commitDatabaseBatchWrite();
        return true;
    }

    public static void applyLifecycle(Block beacon, long slotsPerEpoch, StakeService stakes,
            BlockStoreInterface store) throws BlockStoreException {
        if (!active(beacon)) {
            return;
        }
        String key = "lifecycle_" + beacon.getHash();
        try {
            byte[] saved = store.getPosState(SERVICE, key);
            if (saved != null) {
                LifecycleUndo undo = Json.jsonmapper().readValue(saved, LifecycleUndo.class);
                if (undo.complete()) {
                    return;
                }
                restoreDeposits(undo.deposits(), store);
            }
            List<StakeRecord> before = store.getAllStakeDeposits();
            store.savePosState(SERVICE, key, Json.jsonmapper().writeValueAsBytes(new LifecycleUndo(before, false)));
            RewardInfo reward = rewardInfo(beacon);
            long epoch = reward.getChainlength() / slotsPerEpoch;
            for (Sha256Hash reference : reward.getBlocks()) {
                Block block = store.get(reference);
                if (block == null) {
                    throw new BlockStoreException("Missing lifecycle reference " + reference);
                }
                if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                    stakes.applyExitConfirmed(block, epoch, store);
                } else if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
                    stakes.applySlashingConfirmed(block, epoch, store);
                }
            }
            stakes.processWithdrawals(epoch, store);
            List<StakeRecord> changed = new ArrayList<>();
            for (StakeRecord previous : before) {
                StakeRecord current = store.getStakeDeposit(previous.getPubkey());
                if (current == null || !Json.jsonmapper().valueToTree(previous)
                        .equals(Json.jsonmapper().valueToTree(current))) {
                    changed.add(previous);
                }
            }
            store.savePosState(SERVICE, key, Json.jsonmapper().writeValueAsBytes(new LifecycleUndo(changed, true)));
        } catch (BlockStoreException error) {
            throw error;
        } catch (Exception error) {
            throw new BlockStoreException("Cannot apply on-demand lifecycle", error);
        }
    }

    private static void restoreDeposits(List<StakeRecord> deposits, BlockStoreInterface store) throws BlockStoreException {
        for (StakeRecord deposit : deposits) {
            store.deleteStakeDeposit(deposit.getPubkey());
            store.saveStakeDeposit(deposit);
            if (deposit.isExiting()) {
                store.updateStakeExit(deposit.getPubkey(), deposit.getWithdrawableEpoch());
            }
        }
    }

    public static boolean hasLifecycleChanges(Sha256Hash beacon, BlockStoreInterface store) throws Exception {
        byte[] saved = store.getPosState(SERVICE, "lifecycle_" + beacon);
        if (saved == null) {
            return false;
        }
        LifecycleUndo undo = Json.jsonmapper().readValue(saved, LifecycleUndo.class);
        return !undo.complete() || !undo.deposits().isEmpty();
    }

    public static void revertLifecycle(Sha256Hash beacon, BlockStoreInterface store) throws BlockStoreException {
        try {
            byte[] saved = store.getPosState(SERVICE, "lifecycle_" + beacon);
            if (saved != null) {
                LifecycleUndo undo = Json.jsonmapper().readValue(saved, LifecycleUndo.class);
                restoreDeposits(undo.deposits(), store);
                store.deletePosState(SERVICE, "lifecycle_" + beacon);
            }
            store.deletePosState(SERVICE, "snapshot_" + beacon);
        } catch (BlockStoreException error) {
            throw error;
        } catch (Exception error) {
            throw new BlockStoreException("Cannot revert on-demand lifecycle", error);
        }
    }

    public static java.util.Map<String, BigInteger> rewards(BigInteger fees, long slot, Sha256Hash parent,
            BlockStoreInterface store, net.bigtangle.params.NetworkParameters params) throws BlockStoreException {
        Snapshot snapshot = snapshot(parent, store);
        Set<String> recipients = new HashSet<>(snapshot.voters());
        Set<String> activeKeys = new HashSet<>();
        snapshot.validators().forEach(validator -> activeKeys.add(Utils.HEX.encode(validator.getPubkey())));
        recipients.retainAll(activeKeys);
        if (recipients.isEmpty()) {
            long index = SlotService.selectProposerForSlot(slot, snapshot.validators(), parent.getBytes());
            if (index < 0) {
                throw new BlockStoreException("No on-demand reward recipient");
            }
            recipients.add(Utils.HEX.encode(snapshot.validators().get((int) index).getPubkey()));
        }
        return EpochRewardService.planEpochRewards(fees, snapshot.validators(), recipients, params);
    }
}