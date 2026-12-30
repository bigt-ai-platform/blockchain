package net.bigtai.server.service;

import java.math.BigInteger;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.GenesisValidatorSeeds;

/**
 * Builds the canonical epoch-basis seat row from (amount, pubkey, immutable
 * identity active at the epoch basis bound). Shared by the snapshot leak replay
 * and the non-snapshot seat fallback so both consumers see the same identity,
 * seed restoration and lifecycle state for the same chain epoch.
 */
final class EpochBasisStakeIdentity {

    private EpochBasisStakeIdentity() {
    }

    /**
     * Builds the application-time basis row for one validator from the
     * authoritative stake generation or genesis-seed identity active at the
     * epoch basis bound. Immutable identity is hydrated from the chain when a
     * legacy snapshot or mutated C-tip row omitted or replaced it, and mutable
     * lifecycle flags are cleared.
     */
    static StakeRecord canonical(BigInteger pre, byte[] pubkey, String pubHex,
            StakeRecord basisRow, long basisBound, AncestryFold.Derived derived,
            BlockStoreInterface store, NetworkParameters params) throws Exception {
        StakeRecord out = new StakeRecord(pubkey, pre, basisRow.getWithdrawalCredentials());
        out.setBlockHash(basisRow.getBlockHash());
        out.setTxHash(basisRow.getTxHash());
        out.setActivatedEpoch(basisRow.getActivatedEpoch());
        out.setRandaoCommitment(basisRow.getRandaoCommitment());
        // The seat read returns branch membership at the epoch basis, not the
        // node's mutable C-tip lifecycle columns. Never carry slashed/exiting
        // into the basis row: a validator slashed between the basis and C must
        // still accept a same-boundary top-up exactly as an in-order apply did.
        out.setSlashed(false);
        out.setExiting(false);
        out.setWithdrawableEpoch(-1L);

        AncestryFold.BranchGeneration generation = generationAt(derived, pubHex, basisBound);
        if (generation != null) {
            Sha256Hash origin = generation.originStakeBlock();
            boolean sameIdentity = origin != null && origin.equals(basisRow.getBlockHash());
            if (origin != null) {
                out.setBlockHash(origin);
            }
            if (generation.withdrawalCredentials() != null) {
                out.setWithdrawalCredentials(generation.withdrawalCredentials());
            }
            if (generation.txHash() != null) {
                out.setTxHash(generation.txHash());
            }
            if ((!sameIdentity || out.getActivatedEpoch() < 0)
                    && generation.activationEpoch() >= 0) {
                out.setActivatedEpoch(generation.activationEpoch());
            }
            if (out.getRandaoCommitment() == null && origin != null) {
                Block stakeBlock = store.get(origin);
                if (stakeBlock != null
                        && stakeBlock.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                    out.setRandaoCommitment(
                            StakeService.randaoCommitmentFromStakeBlock(stakeBlock));
                }
            }
            return out;
        }

        boolean rowSeed = out.getBlockHash() == null && out.getTxHash() != null;
        boolean configuredSeed = GenesisValidatorSeeds.configuredSeed(pubkey) != null
                || StakeService.seedReplacementAmountForPubkey(pubkey, store) != null;
        boolean blockAfterBasis = false;
        if (configuredSeed && out.getBlockHash() != null) {
            long confirmedAt = StakeService.earliestStakeConfirmationPosition(
                    out.getBlockHash(), store);
            blockAfterBasis = confirmedAt >= 0 && confirmedAt > basisBound;
        }
        if (rowSeed || (configuredSeed && (out.getBlockHash() == null || blockAfterBasis))) {
            // A genesis seed has no STAKE generation at the basis. The live
            // basis row (or an encoded snapshot) carries the synthetic seed
            // marker; hydrate it from the seed configuration when a legacy
            // snapshot dropped the tx hash.
            out.setBlockHash(null);
            Sha256Hash marker = GenesisValidatorSeeds.seedMarker(pubkey);
            if (marker != null) {
                out.setTxHash(marker);
            }
            if (GenesisValidatorSeeds.configuredSeed(pubkey) != null) {
                out.setWithdrawalCredentials(GenesisValidatorSeeds
                        .withdrawalCredentials(pubkey));
            }
            if (out.getActivatedEpoch() < 0) {
                out.setActivatedEpoch(0L);
            }
            return out;
        }

        if (out.getBlockHash() != null) {
            // Legacy snapshot rows (pre-identity encoding) and fixture rows can
            // be missing immutable identity. Hydrate only from a source that
            // names the same STAKE generation, never from a replaced C-tip row.
            try {
                StakeRecord local = store.getStakeDeposit(pubkey);
                if (local != null && out.getBlockHash().equals(local.getBlockHash())) {
                    if (out.getWithdrawalCredentials() == null) {
                        out.setWithdrawalCredentials(local.getWithdrawalCredentials());
                    }
                    if (out.getTxHash() == null) {
                        out.setTxHash(local.getTxHash());
                    }
                    if (out.getActivatedEpoch() < 0 && local.getActivatedEpoch() >= 0) {
                        out.setActivatedEpoch(local.getActivatedEpoch());
                    }
                    if (out.getRandaoCommitment() == null) {
                        out.setRandaoCommitment(local.getRandaoCommitment());
                    }
                }
            } catch (Exception ignore) {
                // Missing local row is not proof of a different identity; the
                // immutable fields below may still be recoverable from the body.
            }
            if (out.getWithdrawalCredentials() == null || out.getTxHash() == null
                    || out.getActivatedEpoch() < 0 || out.getRandaoCommitment() == null) {
                Block stakeBlock = store.get(out.getBlockHash());
                if (stakeBlock != null
                        && stakeBlock.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                    StakeRecord fromBlock = StakeService.stakeRecordFromBlock(stakeBlock,
                            store, params);
                    if (fromBlock != null) {
                        if (out.getWithdrawalCredentials() == null) {
                            out.setWithdrawalCredentials(fromBlock.getWithdrawalCredentials());
                        }
                        if (out.getTxHash() == null) {
                            out.setTxHash(fromBlock.getTxHash());
                        }
                        if (out.getActivatedEpoch() < 0) {
                            out.setActivatedEpoch(fromBlock.getActivatedEpoch());
                        }
                        if (out.getRandaoCommitment() == null) {
                            out.setRandaoCommitment(fromBlock.getRandaoCommitment());
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * The STAKE generation active at the epoch basis position: the latest
     * generation whose confirmation entry position is at or below the basis
     * bound. Same-boundary transitions (confirmation position above the basis)
     * are replayed separately, never folded into the basis identity.
     */
    static AncestryFold.BranchGeneration generationAt(AncestryFold.Derived derived,
            String pubHex, long basisBound) {
        if (derived == null || derived.generations() == null || pubHex == null) {
            return null;
        }
        AncestryFold.BranchGeneration best = null;
        for (AncestryFold.BranchGeneration g : derived.generations()) {
            if (g == null || !pubHex.equals(g.pubkeyHex()) || g.originStakeBlock() == null) {
                continue;
            }
            if (basisBound >= 0 && g.startPosition() > basisBound) {
                continue;
            }
            if (best == null || g.startPosition() > best.startPosition()
                    || (g.startPosition() == best.startPosition()
                            && g.originStakeBlock().toString()
                                    .compareTo(best.originStakeBlock().toString()) > 0)) {
                best = g;
            }
        }
        return best;
    }
}
