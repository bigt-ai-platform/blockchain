package net.bigtai.store;

import java.util.List;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.exception.BlockStoreException;

/**
 * Optional store capability for reading the uncapped eligible stake pool.
 *
 * <p>The frozen seat-selection state machine needs both seated incumbents and
 * waiting challengers; {@link BlockStoreInterface#getActiveStakeDeposits}
 * returns only the capped active view. Persistent stores implement this
 * capability; lightweight fixtures and proxies fall back to the capped read.
 */
public interface StakeEligibilityReader {

    List<StakeRecord> getEligibleStakeDeposits(long currentEpoch)
            throws BlockStoreException;

    List<StakeRecord> getEligibleStakeDepositsOnAncestry(long currentEpoch,
            Sha256Hash anchorHash) throws BlockStoreException;
}
