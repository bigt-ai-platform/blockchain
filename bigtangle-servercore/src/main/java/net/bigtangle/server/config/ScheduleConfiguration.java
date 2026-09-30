/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.server.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ScheduleConfiguration {

    @Value("${service.schedule.chainlength:false}")
    boolean chainlength_active;

    @Value("${service.schedule.blockbatch:false}")
    boolean blockBatchService_active;

    @Value("${service.schedule.blockbatchrate:50000}")
    Long blockbatchrate;

    @Value("${service.schedule.syncrate:50000}")
    Long syncrate;

    @Value("${service.schedule.initsync:false}")
    boolean initSync;

    @Value("${service.schedule.microbatch:false}")
    boolean microBatch_active;

    @Value("${pos.slotIntervalMs:12000}")
    long posSlotIntervalMs;

    public boolean isChainlength_active() {
        return chainlength_active;
    }

    public void setChainlength_active(boolean chainlength_active) {
        this.chainlength_active = chainlength_active;
    }

    public boolean isBlockBatchService_active() {
        return blockBatchService_active;
    }

    public void setBlockBatchService_active(boolean blockBatchService_active) {
        this.blockBatchService_active = blockBatchService_active;
    }

    public Long getBlockbatchrate() {
        return blockbatchrate;
    }

    public void setBlockbatchrate(Long blockbatchrate) {
        this.blockbatchrate = blockbatchrate;
    }

    public Long getSyncrate() {
        return syncrate;
    }

    public void setSyncrate(Long syncrate) {
        this.syncrate = syncrate;
    }

	public boolean isInitSync() {
		return initSync;
	}

	public void setInitSync(boolean initSync) {
		this.initSync = initSync;
	}

	/**
	 * True only while this node's one-time init sync
	 * ({@link net.bigtangle.server.service.schedule.AbstractScheduleInitService#initializeService()})
	 * is actually executing.
	 *
	 * <p>Deliberately NOT the same as {@link #initSync}: that is the config flag
	 * that selects the init path and is left {@code true} forever on modules
	 * that have no init service, so it cannot be used to decide whether an init
	 * sync is running. This flag is false by default and is cleared in a
	 * {@code finally}, so it is a reliable "init sync is running right now"
	 * signal.
	 *
	 * <p>Kafka stream consumers must be held off while it is set. They ingest
	 * blocks into {@code chainblockqueue} concurrently with the init-sync repair
	 * walk ({@code SyncBlockService.requestMissingReferenced}), whose
	 * {@code queuedLocal} snapshot then treats the freshly-queued (but not yet
	 * stored) references as already present and materializes nothing, so every
	 * connect pass defers and the node wedges at its starting chainlength. The
	 * hermetic init-sync test runs without Kafka, which is why it never showed
	 * the fault.
	 */
	private volatile boolean initSyncRunning = false;

	public boolean isInitSyncRunning() {
		return initSyncRunning;
	}

	public void setInitSyncRunning(boolean initSyncRunning) {
		this.initSyncRunning = initSyncRunning;
	}

    public boolean isMicroBatch_active() {
        return microBatch_active;
    }

    public void setMicroBatch_active(boolean microBatch_active) {
        this.microBatch_active = microBatch_active;
    }

    public boolean isPosEnabled() { return true; }
    public void setPosEnabled(boolean v) { }
    public long getPosSlotIntervalMs() { return posSlotIntervalMs; }
    public void setPosSlotIntervalMs(long v) { this.posSlotIntervalMs = v; }
    public long getPosSlotsPerEpoch() {
        // Epoch length is consensus-relevant: per-network NetworkParameters
        // (getSlotsPerEpoch), never node-local config. Legacy accessor for
        // callers without parameters; new code must not rely on the default.
        return 32L;
    }
    public void setPosSlotsPerEpoch(long v) { /* epoch length is fixed at 32 slots */ }

	@Override
	public String toString() {
		return "ScheduleConfiguration [chainlength_active=" + chainlength_active
				+ ", blockBatchService_active=" + blockBatchService_active + ", blockbatchrate=" + blockbatchrate
				+ ", syncrate=" + syncrate + ", initSync=" + initSync
				+ ", initSyncRunning=" + initSyncRunning
				+ ", microBatch_active=" + microBatch_active + "]";
	}

 

}