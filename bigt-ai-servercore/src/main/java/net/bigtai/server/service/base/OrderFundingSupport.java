package net.bigtai.server.service.base;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CanonicalConfirmation;
import net.bigtai.store.BlockStoreInterface;

/**
 * Funding facts about one order-open block, shared by the confirmation
 * pre-check and the matcher.
 *
 * <p>Confirmation and matching must reach the same verdict about the value that
 * funds an order, otherwise an order can be rejected at confirmation yet still
 * be matched (or the reverse). This is the one place both paths ask.</p>
 */
public final class OrderFundingSupport {

    /** Funding chains are short; this only bounds a corrupt or hostile cycle. */
    private static final int MAX_FUNDING_VISITS = 64;

    private OrderFundingSupport() {
    }

    /**
     * True when the order spends value from a block the chain has rejected
     * ({@code solid < 0}), directly or deeper in the funding chain.
     *
     * <p>A confirmed block is an accepted anchor: its output exists even if a
     * source block is still unconfirmed, so the walk does not descend through
     * it. An unconfirmed block is followed into its own inputs, which is what
     * catches {@code order -> transfer T -> transfer U}: a veto on U makes the
     * order's value conditional on a rejected block even though T itself was
     * never vetoed.</p>
     *
     * <p>Reads chain-derived branch confirmation and block rows, so every
     * validator reaches the same answer for the same confirmation state.</p>
     */
    public static boolean spendsVetoedFunding(Block orderBlock, BlockStoreInterface store)
            throws BlockStoreException {
        return spendsVetoedFunding(orderBlock, store, null);
    }

    /**
     * Branch-verdict variant: when {@code branchVetoed} is non-null, only the
     * current beacon's deterministic reference verdict decides what is vetoed;
     * node-local {@code solid < 0} parking is not consulted.
     */
    public static boolean spendsVetoedFunding(Block orderBlock, BlockStoreInterface store,
            Set<Sha256Hash> branchVetoed) throws BlockStoreException {
        if (orderBlock == null || store == null || orderBlock.getTransactions() == null) {
            return false;
        }
        Deque<Block> queue = new ArrayDeque<>();
        Set<Sha256Hash> visited = new HashSet<>();
        queue.add(orderBlock);
        int visits = 0;
        while (!queue.isEmpty() && visits++ < MAX_FUNDING_VISITS) {
            Block block = queue.poll();
            for (Transaction tx : block.getTransactions()) {
                if (tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput input : tx.getInputs()) {
                    if (input.getOutpoint() == null) {
                        continue;
                    }
                    Sha256Hash fundingHash = input.getOutpoint().getBlockHash();
                    if (fundingHash == null || Sha256Hash.ZERO_HASH.equals(fundingHash)) {
                        continue;
                    }
                    if (branchVetoed != null && branchVetoed.contains(fundingHash)) {
                        return true;
                    }
                    if (branchVetoed == null) {
                        // Legacy direct calls have no shared verdict. Preserve
                        // the historical store-derived predicate there; the
                        // branch-verdict path never reads a node-local parking
                        // flag.
                        BlockEvaluation funding;
                        try {
                            funding = store.getBlockEvaluationsByhashs(fundingHash);
                        } catch (TransientCheckException e) {
                            throw e;
                        } catch (BlockStoreException e) {
                            throw new TransientCheckException(
                                    "funding evaluation is unreadable for " + fundingHash, e);
                        } catch (RuntimeException e) {
                            throw new TransientCheckException(
                                    "funding evaluation is unreadable for " + fundingHash, e);
                        }
                        if (funding == null) {
                            // Missing history is a general dependency problem,
                            // not a funding veto.
                            continue;
                        }
                        if (funding.getSolid() < 0) {
                            return true;
                        }
                    }
                    boolean fundingConfirmed;
                    try {
                        fundingConfirmed = CanonicalConfirmation
                                .isBlockConfirmedOnCanonicalBranch(fundingHash, store);
                    } catch (TransientCheckException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        throw new TransientCheckException(
                                "funding confirmation is unreadable for " + fundingHash, e);
                    }
                    if (fundingConfirmed || !visited.add(fundingHash)) {
                        // Canonically accepted history anchors the chain; visited
                        // prevents a cycle from re-walking it.
                        continue;
                    }
                    BlockWrap wrap;
                    try {
                        wrap = store.getBlockWrap(fundingHash);
                    } catch (TransientCheckException e) {
                        throw e;
                    } catch (BlockStoreException e) {
                        throw new TransientCheckException(
                                "funding block is unreadable for " + fundingHash, e);
                    } catch (RuntimeException e) {
                        throw new TransientCheckException(
                                "funding block is unreadable for " + fundingHash, e);
                    }
                    if (wrap != null && wrap.getBlock() != null) {
                        queue.add(wrap.getBlock());
                    }
                }
            }
        }
        return false;
    }
}
