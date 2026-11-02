package net.bigtangle.server.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.service.base.ServiceBaseConnect;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.store.BlockStoreInterface;

@Service
public class PosActivityService {
    private static final Logger log = LoggerFactory.getLogger(PosActivityService.class);

    public enum State { ACTIVE, DRAINING, IDLE, UNKNOWN }

    public record Activity(State state, String reason) {
        public boolean runDuties() { return state != State.IDLE; }
    }

    @Value("${pos.onDemand:false}")
    private boolean enabled;

    @Autowired private NetworkParameters networkParameters;
    @Autowired private CasperService casperService;
    @Autowired private CacheBlockService cacheBlockService;
    @Autowired private ServerConfiguration serverConfiguration;
    @Autowired private ObjectMapper jsonmapper;

    private volatile Activity lastActivity = new Activity(State.UNKNOWN, "not evaluated");

    public boolean isEnabled() { return enabled; }
    public Activity getLastActivity() { return lastActivity; }

    public Activity evaluate(BlockStoreInterface store) {
        if (!enabled) {
            return new Activity(State.ACTIVE, "continuous mode");
        }
        Activity activity;
        try {
            TXReward tip = store.getMaxConfirmedReward();
            if (tip == null) {
                throw new IllegalStateException("confirmed tip unavailable");
            }
            if (!OnDemandConsensus.active(tip.getChainLength() + 1)) {
                return new Activity(State.ACTIVE, "waiting for coordinated activation");
            }
            OnDemandConsensus.snapshot(tip.getBlockHash(), store);
            CasperService.Checkpoint finalized = casperService.getLastFinalizedCheckpoint(store);
            Sha256Hash finalizedHash = finalized == null
                    ? UtilGeneseBlock.createGenesis(networkParameters).getHash() : finalized.getBlockHash();
            long finalizedEpoch = finalized == null ? 0 : finalized.getEpoch();
            activity = canonicalActivity(store, tip.getBlockHash(), finalizedHash);
            if (activity.state() == State.IDLE) {
                activity = lifecycleActivity(store.getAllStakeDeposits(), finalizedEpoch, store);
            }
            if (activity.state() == State.IDLE) {
                ServiceBaseConnect base = new ServiceBaseConnect(serverConfiguration, networkParameters,
                        cacheBlockService, jsonmapper);
                ServiceBaseConfirmation.retainConflictCache(tip.getBlockHash() + ":" + tip.getChainLength());
                Set<BlockWrap> candidates = new HashSet<>();
                boolean complete = base.collectUnconfirmedBlocks(candidates,
                        base.getRewardCutoffHeight(tip.getBlockHash(), store), SlotService.WORK_BLOCK_TYPES,
                        true, store, null);
                activity = candidateActivity(candidates.size(), complete);
            }
            TXReward after = store.getMaxConfirmedReward();
            if (after == null || !tip.getBlockHash().equals(after.getBlockHash())) {
                activity = new Activity(State.UNKNOWN, "confirmed head changed during scan");
            }
        } catch (Exception error) {
            log.debug("PoS activity scan failed", error);
            activity = new Activity(State.UNKNOWN, "activity state unavailable");
        }
        if (!activity.equals(lastActivity)) {
            log.info("PoS activity: {} ({})", activity.state(), activity.reason());
            lastActivity = activity;
        }
        return activity;
    }

    static Activity candidateActivity(int eligible, boolean complete) {
        if (eligible > 0) {
            return new Activity(State.ACTIVE, "eligible non-beacon blocks");
        }
        return complete ? new Activity(State.IDLE, "workload settled")
                : new Activity(State.UNKNOWN, "candidate scan incomplete");
    }

    static Activity canonicalActivity(BlockStoreInterface store, Sha256Hash tip, Sha256Hash finalized)
            throws Exception {
        Sha256Hash cursor = tip;
        Set<Sha256Hash> visited = new HashSet<>();
        while (cursor != null && !cursor.equals(finalized)) {
            if (!visited.add(cursor) || visited.size() > 4096) {
                return new Activity(State.UNKNOWN, "canonical history incomplete");
            }
            Block beacon = store.get(cursor);
            if (beacon == null || beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON
                    || !store.getRewardConfirmed(cursor)) {
                return new Activity(State.UNKNOWN, "canonical beacon unavailable");
            }
            if (OnDemandConsensus.hasLifecycleChanges(cursor, store)) {
                return new Activity(State.DRAINING, "unfinalized validator lifecycle at " + cursor);
            }
            RewardInfo reward = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (reward.getBlocks() == null) {
                return new Activity(State.UNKNOWN, "reference set unavailable");
            }
            for (Sha256Hash reference : reward.getBlocks()) {
                Block block = store.get(reference);
                if (block == null) {
                    return new Activity(State.UNKNOWN, "referenced block unavailable");
                }
                if (isWork(block.getBlockType())) {
                    return new Activity(State.DRAINING, "unfinalized workload at " + cursor);
                }
            }
            cursor = reward.getPrevRewardHash();
        }
        return cursor != null ? new Activity(State.IDLE, "canonical workload finalized")
                : new Activity(State.UNKNOWN, "finalized anchor not reached");
    }

    static Activity lifecycleActivity(List<StakeRecord> deposits, long finalizedEpoch, BlockStoreInterface store)
            throws Exception {
        for (StakeRecord deposit : deposits) {
            if (deposit.getBlockHash() != null) {
                var evaluation = store.getBlockEvaluationsByhashs(deposit.getBlockHash());
                if (evaluation == null || !evaluation.isConfirmed()) {
                    continue;
                }
            }
            if (deposit.getWithdrawableEpoch() >= 0 || deposit.isExiting()
                    || deposit.getActivatedEpoch() > finalizedEpoch) {
                return new Activity(State.DRAINING, "pending validator lifecycle");
            }
        }
        return new Activity(State.IDLE, "validator lifecycle settled");
    }

    static boolean isWork(BlockType type) {
        return type != BlockType.BLOCKTYPE_INITIAL && type != BlockType.BLOCKTYPE_BEACON;
    }
}