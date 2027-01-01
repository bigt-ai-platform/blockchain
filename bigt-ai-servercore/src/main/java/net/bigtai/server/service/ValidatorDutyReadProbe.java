package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.core.TXReward;
import net.bigtai.store.BlockStoreInterface;

/**
 * M-2/M-3 (2027-01-01 consensus reset review): read-only seam onto the reads the
 * validator duty path enforces, used by {@link ImportedFloorValidatorGate} to
 * prove those reads before it allows duty.
 *
 * <p>The gate cannot know a node's services, and a probe that re-implements the
 * duty reads drifts from what is enforced (the F-2 defect: the probe walked a
 * chain-epoch boundary the enforced read never used). {@code ValidatorDutyService}
 * therefore installs one probe bound to the SAME service instances and the SAME
 * methods the duty path calls. The probe must never write the store: every read
 * below is a read-only consensus read.</p>
 */
public interface ValidatorDutyReadProbe {

    /**
     * The confirmed reward tip block resolved through the duty path's own tip
     * accessor ({@code SlotService.confirmedTipBlock}), never a second store
     * accessor. {@code null} when there is no confirmed tip; throws when the
     * tip is unreadable (the gate fails closed on both).
     */
    default Block confirmedTip(BlockStoreInterface store) throws Exception {
        TXReward tip = store.getMaxConfirmedReward();
        return tip == null ? null : store.get(tip.getBlockHash());
    }

    /**
     * Runs the enforced duty reads that follow selection validation, in
     * enforcement order, without writing anything. V-3: the reads are split by
     * duty role: {@code BUILD} and {@code PROPOSE} prove the proposer reads
     * ({@code selectProposer}); {@code ATTEST} additionally proves the
     * attestation schedule, effective stake and Casper reads. GHOST reads are
     * not part of the probe because both callers already handle a GHOST failure
     * per slot.
     *
     * @param store         live store
     * @param slot          slot the duty would act on
     * @param slotsPerEpoch local slots per epoch
     * @param expectedEraId explicit snapshot era, or {@code null} for the configured one
     * @param role          the duty role whose reads are proven
     * @return {@code null} when every read succeeded, otherwise a deterministic
     *         cause that names the failing call. Any deferral fails the gate
     *         closed.
     */
    String deferral(BlockStoreInterface store, long slot, long slotsPerEpoch,
            Long expectedEraId, ImportedFloorValidatorGate.DutyRole role);
}
