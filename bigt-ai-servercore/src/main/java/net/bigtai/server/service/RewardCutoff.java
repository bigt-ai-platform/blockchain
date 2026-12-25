package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * Shared reward-chain reference cutoff derivation.
 *
 * <p>A referenced block whose height is below this cutoff can never be
 * confirmed by a later beacon (the reference check rejects it), so callers
 * that keep a pending block (the bridge release retry) must replace the block
 * instead of rebroadcasting it forever. Kept identical to
 * {@code ServiceBase.getRewardCutoffHeight}; that method delegates here.</p>
 */
public final class RewardCutoff {

    @FunctionalInterface
    public interface BlockReader {
        Block read(Sha256Hash hash) throws BlockStoreException;
    }

    private RewardCutoff() {
    }

    public static long height(Sha256Hash prevRewardHash, BlockStoreInterface store,
            NetworkParameters networkParameters) throws BlockStoreException {
        return height(prevRewardHash, store, networkParameters,
                hash -> store == null ? null : store.get(hash));
    }

    public static long height(Sha256Hash prevRewardHash, BlockStoreInterface store,
            NetworkParameters networkParameters, BlockReader reader) throws BlockStoreException {
        if (prevRewardHash == null || store == null) {
            return -1L;
        }
        // The genesis floor is taken from the STORE (the reward block at
        // chainlength 0), not from UtilGeneseBlock.createGenesis(networkParameters):
        // the latter reconstructs the genesis from process-local config (the
        // genesis CSV), which can DIFFER between the API server and a shared-DB
        // process — a mismatched genesis hash then makes the walk NPE on
        // the coinbase parse. The stored genesis is identical on every process
        // sharing the DB.
        TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
        Sha256Hash genesisHash = genesisReward != null ? genesisReward.getBlockHash()
                : (networkParameters == null ? null
                        : UtilGeneseBlock.createGenesis(networkParameters).getHash());
        Sha256Hash currPrevRewardHash = prevRewardHash;
        for (int i = 0; i < NetworkParameters.CHAINLENGTH_CUTOFF; i++) {
            if (currPrevRewardHash.equals(genesisHash)) {
                return 0;
            }
            Block currRewardBlock = reader.read(currPrevRewardHash);
            if (currRewardBlock == null) {
                // Predecessor not synced yet — cutoff undeterminable. Defer.
                return -1;
            }
            // Any INITIAL block is a chain root: the local genesis, or a FOREIGN
            // chain's genesis referenced as the reward parent by cross-chain
            // anchoring (the first SOCIAL beacon's prevRewardHash is the L0
            // genesis). The walk terminates here — parsing a coinbase as a
            // RewardInfo returned null/zero, the next lookup missed and the
            // sentinel -1 deferred the beacon forever, so a cold start could
            // never replay past chainlength 1 (2026-09-28 social wedge; a
            // long-running node never re-validates genesis-era beacons).
            if (currRewardBlock.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0;
            }
            RewardInfo currRewardInfo = new RewardInfo()
                    .parseChecked(currRewardBlock.getTransactions().get(0).getData());
            currPrevRewardHash = currRewardInfo.getPrevRewardHash();
        }
        Block tail = reader.read(currPrevRewardHash);
        // C2: -1 is reserved for "predecessor missing, defer". A stored block's
        // height is clamped at the genesis floor so a (legacy) negative height
        // can never be mistaken for the missing sentinel.
        return tail != null ? Math.max(0L, tail.getHeight()) : -1;
    }
}
