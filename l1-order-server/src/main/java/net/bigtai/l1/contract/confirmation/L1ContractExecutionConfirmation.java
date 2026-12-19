package net.bigtai.l1.contract.confirmation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.EVMTransactionInfo;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenType;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.server.service.base.handler.ContractExecutionExtension;
import net.bigtai.l1.contract.executor.ContractExecutorRegistry;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor;
import net.bigtai.store.BlockStoreInterface;

/**
 * L1 contract/EVM/prediction confirmation. Moved out of the shared
 * {@code ServiceBaseConfirmation}; the executor registry decides which
 * contracts exist on the running chain.
 */
public class L1ContractExecutionConfirmation implements ContractExecutionExtension {

    private static final Logger logger = LoggerFactory.getLogger(L1ContractExecutionConfirmation.class);

    @Override
    public void confirmContractExecution(ServiceBaseConfirmation base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException {
        confirmContractExecution(base, blockWrap, confirmation, store, null);
    }

    @Override
    public void confirmContractExecution(ServiceBaseConfirmation base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store, ReferenceVerdicts.Result referenceVerdict) throws BlockStoreException {
        confirmGenericContractExecution(base, blockWrap, confirmation, store, referenceVerdict);
        confirmEVMExecution(base, blockWrap, confirmation, store, referenceVerdict);
        confirmPredictionExecution(base, blockWrap, confirmation, store, referenceVerdict);
    }

    private void confirmGenericContractExecution(ServiceBaseConfirmation base, BlockWrap blockWrap,
            boolean confirmation, BlockStoreInterface store, ReferenceVerdicts.Result referenceVerdict) {
        try {
            if (!confirmation) return;
            RewardInfo rewardInfo = new RewardInfo()
                    .parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
            if (rewardInfo.getContractResult() == null
                    || rewardInfo.getContractResult().equals(Sha256Hash.ZERO_HASH)) {
                return;
            }
            ServiceBaseConnect serviceBase = base.newServiceBaseConnect();
            Set<BlockType> types = Set.of(BlockType.BLOCKTYPE_CONTRACT_EVENT,
                    BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL);
            Set<Sha256Hash> refs = acceptedReferences(base, blockWrap, rewardInfo, referenceVerdict, store,
                    types);

            List<Token> openContracts = store.getTokenTypeList(TokenType.contract.ordinal());
            for (Token contract : openContracts) {
                Contractresult lastConfirmed = ContractBlockStore.of(store).getMaxConfirmedContractresult(contract.getTokenid());
                if (lastConfirmed == null) continue;
                ContractExecutionResult result = ContractExecutorRegistry.get()
                        .map(exec -> {
                            try {
                                return exec.executeContract(
                                        (ContractConnectSupport) serviceBase, base.getNetworkParameters(),
                                        blockWrap.getBlock(), store, contract.getTokenid(),
                                        lastConfirmed, refs, referenceVerdict);
                            } catch (BlockStoreException e) {
                                throw new RuntimeException(e);
                            }
                        })
                        .orElse(null);
                if (result == null || result.getOutputTx().getOutputs().isEmpty()) continue;
                for (Sha256Hash ref : result.getReferencedBlocks()) {
                    ContractBlockStore.of(store).updateContractEventBlockhash(ref, Sha256Hash.ZERO_HASH, true, true,
                            blockWrap.getBlockHash());
                    confirmContractEventTransaction(base, base.getBlock(ref, store), true,
                            blockWrap.getBlockEvaluation().getChainlength(), store, blockWrap.getBlockHash(),
                            referenceVerdict);
                }
                ContractBlockStore.of(store).updateContractEventPrevhash(result.getPrevblockhash(), true, true,
                        blockWrap.getBlockHash());
                for (ContractEventRecord c : result.getRemainderContractEventRecord()) {
                    c.setConfirmed(true);
                    c.setSpent(false);
                    c.setSpenderBlockHash(null);
                    c.setCollectinghash(blockWrap.getBlockHash());
                }
                ContractBlockStore.of(store).updateContractEventSpent(result.getRemainderContractEventRecord());
                ContractBlockStore.of(store).updateContractresultChainlength(blockWrap.getBlockHash(),
                        blockWrap.getBlockEvaluation().getChainlength());
                ContractBlockStore.of(store).updateContractResultConfirmed(blockWrap.getBlockHash(), true);
                base.confirmTransaction(blockWrap.getBlock(), true, result.getOutputTx(), store, blockWrap.getBlockHash());
                ContractBlockStore.of(store).updateContractResultSpent(result.getPrevblockhash(), blockWrap.getBlockHash(), true);
                ContractBlockStore.of(store).updateContractEventCancelSpent(result.getCancelRecords(), blockWrap.getBlockHash(), true);
            }
        } catch (RuntimeException e) {
            logger.error("Failed to verify inline contract execution", e);
            throw e;
        } catch (Exception e) {
            // Propagate: confirming the beacon without applying the contract
            // settlement would diverge this node from peers that retry.
            logger.error("Failed to verify inline contract execution", e);
            throw new RuntimeException(e);
        }
    }

    private void confirmEVMExecution(ServiceBaseConfirmation base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store, ReferenceVerdicts.Result referenceVerdict) {
        try {
            if (!confirmation) return;
            RewardInfo rewardInfo = new RewardInfo()
                    .parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
            ServiceBaseConnect serviceBase = base.newServiceBaseConnect();
            Set<BlockType> types = Set.of(BlockType.BLOCKTYPE_EVM_DEPLOY, BlockType.BLOCKTYPE_EVM_CALL);
            Set<Sha256Hash> refs = acceptedReferences(base, blockWrap, rewardInfo, referenceVerdict, store,
                    types);
            if (refs.isEmpty()) return;
            Map<String, Set<Sha256Hash>> byContract = new TreeMap<>();
            for (Sha256Hash h : refs) {
                Block b = base.getBlock(h, store);
                EVMTransactionInfo info = new EVMTransactionInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                byContract.computeIfAbsent(info.getContractTokenid(), k -> new TreeSet<>()).add(h);
            }
            long chainlength = blockWrap.getBlockEvaluation().getChainlength();
            for (Map.Entry<String, Set<Sha256Hash>> e : byContract.entrySet()) {
                String contractid = e.getKey();
                Contractresult lastConfirmed = ContractBlockStore.of(store).getMaxConfirmedContractresult(contractid);
                Contractresult prev = lastConfirmed == null ? Contractresult.firstContractresult() : lastConfirmed;
                Token contract = store.getTokenID(contractid).get(0);
                String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");
                ContractExecutionResult result = ContractExecutorRegistry.getExact(classname)
                        .map(exec -> {
                            try {
                                return exec.executeContract((ContractConnectSupport) serviceBase,
                                        base.getNetworkParameters(), blockWrap.getBlock(), store, contractid, prev,
                                        refs, referenceVerdict);
                            } catch (BlockStoreException ex) {
                                throw new RuntimeException(ex);
                            }
                        })
                        .orElse(null);
                if (result == null) continue;
                for (Sha256Hash ref : result.getReferencedBlocks()) {
                    Block refBlock = base.getBlock(ref, store);
                    confirmContractEventTransaction(base, refBlock, true, chainlength, store,
                            blockWrap.getBlockHash(), referenceVerdict);
                }
                Sha256Hash resultKey = evmContractResultKey(blockWrap.getBlockHash(), contractid);
                ContractBlockStore.of(store).insertContractResult(result, resultKey);
                ContractBlockStore.of(store).updateContractresultChainlength(resultKey, chainlength);
                ContractBlockStore.of(store).updateContractResultConfirmed(resultKey, true);
                if (!result.getOutputTx().getOutputs().isEmpty()) {
                    base.confirmTransaction(blockWrap.getBlock(), true, result.getOutputTx(), store, blockWrap.getBlockHash());
                }
                ContractBlockStore.of(store).updateContractResultSpent(result.getPrevblockhash(), resultKey, true);
            }
        } catch (RuntimeException e) {
            logger.error("Failed to verify EVM contract execution", e);
            throw e;
        } catch (Exception e) {
            // Propagate: confirming the beacon without applying the EVM result
            // would diverge this node from peers that retry.
            logger.error("Failed to verify EVM contract execution", e);
            throw new RuntimeException(e);
        }
    }

    /**
     * The beacon's accepted reference set, filtered to the block types this
     * confirmation path settles. Membership and vetoes come from the confirming
     * beacon's shared reference verdict / recorded accepted set, never from
     * this node's local {@code solid} parking flag. Already confirmed
     * historical references are skipped so their original height is preserved.
     */
    private Set<Sha256Hash> acceptedReferences(ServiceBaseConfirmation base, BlockWrap blockWrap,
            RewardInfo rewardInfo, ReferenceVerdicts.Result referenceVerdict, BlockStoreInterface store,
            Set<BlockType> types) throws BlockStoreException {
        Set<Sha256Hash> accepted = base.settlementReferences(blockWrap.getBlockHash(), store);
        if (accepted == null && referenceVerdict != null) {
            accepted = referenceVerdict.accepted();
        }
        if (accepted == null) {
            accepted = new TreeSet<>(SettlementReferences.select(rewardInfo.getBlocks(), store,
                    blockWrap.getBlockEvaluation().getChainlength(), rewardInfo.getPrevRewardHash()));
        }
        Set<Sha256Hash> refs = new TreeSet<>();
        for (Sha256Hash h : accepted) {
            if (h == null || branchVetoed(h, referenceVerdict)) {
                continue;
            }
            if (referenceVerdict != null && referenceVerdict.isDeferred(h)) {
                continue;
            }
            BlockType blockType = store.getBlockType(h);
            if (blockType == null) {
                throw new VerificationException.MissingDependencyException(
                        "contract confirmation missing referenced block " + h);
            }
            if (!types.contains(blockType)) {
                continue;
            }
            BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(h);
            if (evaluation != null && evaluation.isConfirmed()) {
                // Historical reward reference: its height must stay.
                continue;
            }
            refs.add(h);
        }
        return refs;
    }

    private void confirmPredictionExecution(ServiceBaseConfirmation base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store, ReferenceVerdicts.Result referenceVerdict) {
        if (!confirmation) {
            rollbackPredictionExecution(base, blockWrap, store);
            return;
        }
        try {
            RewardInfo rewardInfo = new RewardInfo()
                    .parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
            ServiceBaseConnect serviceBase = base.newServiceBaseConnect();
            long chainlength = PredictionContractExecutor.beaconChainlength(blockWrap.getBlock(), store);
            // Prediction must use the beacon's ACCEPTED set. Reading the full
            // reference list could execute an event the selector deferred for
            // pending funding, or re-confirm an already-confirmed event and
            // overwrite the height that proves its funding.
            Set<Sha256Hash> accepted = base.settlementReferences(blockWrap.getBlockHash(), store);
            if (accepted == null) {
                accepted = new TreeSet<>(SettlementReferences.select(rewardInfo.getBlocks(), store, chainlength,
                        rewardInfo.getPrevRewardHash()));
            }
            Set<Sha256Hash> referencedBlocks = new TreeSet<>();
            for (Sha256Hash h : rewardInfo.getBlocks()) {
                if (!accepted.contains(h)) continue;
                Block b = base.getBlock(h, store);
                if (b == null) continue;
                if (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT
                        || b.getBlockType() == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL) {
                    if (branchVetoed(h, referenceVerdict)) {
                        // Vetoed by the confirming beacon's branch verdict: it
                        // may not execute, regardless of this node's local row.
                        continue;
                    }
                    BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(h);
                    if (evaluation != null && evaluation.isConfirmed()) {
                        // Historical reward reference: its height must stay.
                        continue;
                    }
                    referencedBlocks.add(h);
                }
            }
            if (referencedBlocks.isEmpty()) return;
            final Set<Sha256Hash> acceptedSet = accepted;
            Map<String, Set<Sha256Hash>> byContract = new TreeMap<>();
            for (Sha256Hash h : referencedBlocks) {
                Block b = base.getBlock(h, store);
                String contractid = null;
                if (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT) {
                    contractid = new ContractEventInfo()
                            .parseChecked(b.getTransactions().get(0).getData()).getContractTokenid();
                } else {
                    ContractEventCancelInfo cancel = new ContractEventCancelInfo()
                            .parseChecked(b.getTransactions().get(0).getData());
                    Block event = base.getBlock(cancel.getBlockHash(), store);
                    if (event == null) {
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "prediction confirmation missing cancellation target " + cancel.getBlockHash());
                    }
                    if (event.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT) {
                        contractid = new ContractEventInfo()
                                .parseChecked(event.getTransactions().get(0).getData()).getContractTokenid();
                    }
                }
                if (contractid == null) continue;
                byContract.computeIfAbsent(contractid, k -> new TreeSet<>()).add(h);
            }
            // Phase 1: reject unsupported markets before any settlement is
            // computed, then execute every supported contract without touching
            // the store. Only a DETERMINISTIC unsupported (IllegalStateException)
            // is skipped; a store read failure propagates — it must never be
            // mistaken for a market verdict.
            List<PendingPrediction> pending = new ArrayList<>();
            for (Map.Entry<String, Set<Sha256Hash>> e : byContract.entrySet()) {
                String contractid = e.getKey();
                // H-B: the canonical row, so every ORDER node routes the market
                // to the same executor (row order is undefined).
                Token contract = net.bigtai.l1.order.token.CanonicalToken.of(store, contractid);
                if (contract == null) continue;
                String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");
                if (classname == null || ContractExecutorRegistry.getExact(classname).isEmpty()) continue;
                if (PredictionContractExecutor.CLASSNAME.equals(classname)) {
                    try {
                        PredictionContractExecutor.validateMarket(store, base.getNetworkParameters(), contractid,
                                chainlength);
                    } catch (BlockStoreException readFailure) {
                        throw new RuntimeException(readFailure);
                    } catch (RuntimeException unsupported) {
                        // Unsupported market: its events are vetoed by the
                        // event pre-confirm, so no spend is recorded for it and
                        // refusing to settle it cannot lose funds.
                        logger.warn("prediction contract {} rejected before execution: {}", contractid,
                                unsupported.getMessage());
                        continue;
                    }
                }
                Contractresult lastConfirmed = ContractBlockStore.of(store).getMaxConfirmedContractresult(contractid);
                Contractresult prev = lastConfirmed == null ? Contractresult.firstContractresult() : lastConfirmed;
                ContractExecutionResult result = ContractExecutorRegistry.getExact(classname)
                        .map(exec -> {
                            try {
                                return exec.executeContract((ContractConnectSupport) serviceBase,
                                        base.getNetworkParameters(), blockWrap.getBlock(), store, contractid, prev,
                                        e.getValue(), referenceVerdict);
                            } catch (BlockStoreException ex) {
                                throw new RuntimeException(ex);
                            }
                        })
                        .orElse(null);
                if (result == null) continue;
                pending.add(new PendingPrediction(contractid, result));
            }

            // Phase 2: persist as ONE unit. The writes cover several tables
            // (event confirmation, spend records, contract results, virtual
            // UTXOs); a failure rolls the whole settlement back instead of
            // leaving a subset applied for the caller to confirm around.
            // If an enclosing beacon transaction is already open, participate
            // in it and let its owner commit/roll back. Opening our own batch
            // would commit the enclosing order/prediction writes early.
            boolean ownBatch = !store.isDatabaseBatchWrite();
            boolean batch = false;
            try {
                if (ownBatch) {
                    store.beginDatabaseBatchWrite();
                    batch = true;
                }
                for (PendingPrediction p : pending) {
                    // A result must not be applied if any event it depends on
                    // was vetoed or was not accepted by this beacon. Skipping
                    // only the reference would still write a position/payout
                    // against an unaccepted event and spend its inputs.
                    boolean applicable = true;
                    for (Sha256Hash ref : p.result.getReferencedBlocks()) {
                        if (branchVetoed(ref, referenceVerdict)) {
                            applicable = false;
                            break;
                        }
                        BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(ref);
                        if (!acceptedSet.contains(ref)
                                && (evaluation == null || !evaluation.isConfirmed())) {
                            applicable = false;
                            break;
                        }
                    }
                    if (!applicable) {
                        continue;
                    }
                    for (Sha256Hash ref : p.result.getReferencedBlocks()) {
                        Block refBlock = base.getBlock(ref, store);
                        if (refBlock == null) continue;
                        BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(ref);
                        if (evaluation != null && evaluation.isConfirmed()) {
                            // Never rewrite a historical confirmation height.
                            continue;
                        }
                        confirmContractEventTransaction(base, refBlock, true, chainlength, store,
                                blockWrap.getBlockHash(), referenceVerdict);
                    }
                    Sha256Hash resultKey = evmContractResultKey(blockWrap.getBlockHash(), p.contractid);
                    ContractBlockStore.of(store).insertContractResult(p.result, resultKey);
                    ContractBlockStore.of(store).updateContractresultChainlength(resultKey, chainlength);
                    ContractBlockStore.of(store).updateContractResultConfirmed(resultKey, true);
                    if (!p.result.getOutputTx().getOutputs().isEmpty()) {
                        base.confirmTransaction(blockWrap.getBlock(), true, p.result.getOutputTx(), store, blockWrap.getBlockHash());
                        base.connectVirtualUTXOs(blockWrap.getBlock(), List.of(p.result.getOutputTx()), store);
                    }
                    ContractBlockStore.of(store).updateContractResultSpent(p.result.getPrevblockhash(), resultKey, true);
                }
                if (ownBatch) {
                    store.commitDatabaseBatchWrite();
                    batch = false;
                }
            } finally {
                if (batch) {
                    try {
                        store.abortDatabaseBatchWrite();
                    } catch (BlockStoreException abortFailure) {
                        logger.error("Failed to roll back prediction settlement", abortFailure);
                    }
                }
            }
        } catch (RuntimeException e) {
            // Propagate: the caller must not confirm this beacon around a
            // settlement it could not apply. Every validator sees the same.
            logger.error("Failed to verify prediction contract execution", e);
            throw e;
        } catch (Exception e) {
            // Same for checked store/parse failures: never log-and-continue,
            // which would let the beacon confirm with a partial settlement.
            logger.error("Failed to verify prediction contract execution", e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Undo the prediction result this beacon wrote. The forward path marks the
     * new result confirmed/at the beacon height and spends its predecessor;
     * both must be reversed or the next execution loads an orphaned position
     * from the discarded branch.
     */
    private void rollbackPredictionExecution(ServiceBaseConfirmation base, BlockWrap blockWrap,
            BlockStoreInterface store) {
        try {
            RewardInfo rewardInfo = new RewardInfo()
                    .parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
            Set<Sha256Hash> accepted = base.settlementReferences(blockWrap.getBlockHash(), store);
            Set<Sha256Hash> refs = accepted != null ? accepted : rewardInfo.getBlocks();
            long beaconChainlength = PredictionContractExecutor.beaconChainlength(blockWrap.getBlock(), store);
            // This class is ALSO loaded by the contract chain:
            // ContractL1ServerStart scans l1.contract.confirmation, and
            // ContractL1Params keeps the historical MAX hardening height. Keep
            // the parameter gate so the rollback compensation stays ORDER-only
            // (ORDER's startup guard pins the height to 0, so it is always on
            // there).
            boolean hardening = base.getNetworkParameters() != null
                    && base.getNetworkParameters().isHardeningActive(beaconChainlength);
            Set<String> contractids = new TreeSet<>();
            for (Sha256Hash h : refs) {
                Block b = base.getBlock(h, store);
                if (b == null) {
                    // A missing event/cancel means we cannot know whether this
                    // beacon wrote a result for its contract. Retry rather than
                    // report a rollback that leaves an orphan confirmed.
                    throw new net.bigtai.exception.VerificationException.L1RollbackDependencyException(
                            "prediction rollback missing event block " + h);
                }
                if (hardening && (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT
                        || b.getBlockType() == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL)) {
                    unconfirmIfConfirmedByThisBeacon(base, b, beaconChainlength, store);
                }
                String contractid = null;
                if (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT) {
                    contractid = new ContractEventInfo()
                            .parseChecked(b.getTransactions().get(0).getData()).getContractTokenid();
                } else if (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL) {
                    ContractEventCancelInfo cancel = new ContractEventCancelInfo()
                            .parseChecked(b.getTransactions().get(0).getData());
                    Block event = base.getBlock(cancel.getBlockHash(), store);
                    if (event == null) {
                        // The cancel's target carries the contract id. Without
                        // it we cannot know which prediction result this beacon
                        // wrote, so retry instead of silently skipping the
                        // rollback and leaving an orphan confirmed.
                        throw new net.bigtai.exception.VerificationException.L1RollbackDependencyException(
                                "prediction rollback missing cancellation target " + cancel.getBlockHash());
                    }
                    if (event.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT) {
                        contractid = new ContractEventInfo()
                                .parseChecked(event.getTransactions().get(0).getData()).getContractTokenid();
                    }
                }
                if (contractid != null) {
                    contractids.add(contractid);
                }
            }
            for (String contractid : contractids) {
                Sha256Hash resultKey = evmContractResultKey(blockWrap.getBlockHash(), contractid);
                Contractresult result = ContractBlockStore.of(store).getContractresult(resultKey);
                if (result == null || !resultKey.equals(result.getBlockHash()) || !result.isConfirmed()) {
                    continue;
                }
                Sha256Hash prev = result.getPrevblockhash();
                if (prev != null && !Sha256Hash.ZERO_HASH.equals(prev)) {
                    Contractresult predecessor = ContractBlockStore.of(store).getContractresult(prev);
                    // Restore only if THIS beacon spent the predecessor; a
                    // later result may have spent it in the meantime.
                    if (predecessor != null && prev.equals(predecessor.getBlockHash()) && predecessor.isSpent()
                            && resultKey.equals(predecessor.getSpenderBlockHash())) {
                        ContractBlockStore.of(store).updateContractResultSpent(prev, null, false);
                    }
                }
                ContractBlockStore.of(store).updateContractResultConfirmed(resultKey, false);
                ContractBlockStore.of(store).updateContractresultChainlength(resultKey, -1);
            }
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
            throw e;
        } catch (Exception e) {
            logger.error("Failed to roll back prediction contract execution", e);
            throw new RuntimeException(e);
        }
    }

    private static final class PendingPrediction {
        final String contractid;
        final ContractExecutionResult result;

        PendingPrediction(String contractid, ContractExecutionResult result) {
            this.contractid = contractid;
            this.result = result;
        }
    }

    void confirmContractEventTransaction(ServiceBaseConfirmation base, Block block, boolean confirm,
            long chainlength, BlockStoreInterface store, Sha256Hash confirmingBeacon,
            ReferenceVerdicts.Result referenceVerdict) throws BlockStoreException {
        BlockEvaluation existing = store.getBlockEvaluationsByhashs(block.getHash());
        if (branchVetoed(block.getHash(), referenceVerdict)
                || (existing != null && existing.isConfirmed())) {
            // Already confirmed: preserve the original height. Branch-vetoed:
            // never spend/confirm its inputs. Local parking is not a veto.
            return;
        }
        if (confirm && block.getBlockType() == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL) {
            // Persist the target -> cancel mapping even if this block reached
            // confirmation without the normal connect pass. It is consulted
            // when the cancelled target settles in a later beacon.
            ContractConnectHelper.connectContractEventCancel(block, store);
        }
        store.updateBlockEvaluationConfirmed(block.getHash(), confirm);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        base.confirmTransaction(block, confirm, store, confirmingBeacon);
        base.evictTransactionsAndBlockEva(block, store);
    }

    /**
     * The confirming beacon's branch-derived veto for {@code hash}: either
     * rejected in this beacon's ordered verdict or already rejected on its
     * reward ancestry. A node-local {@code solid < 0} parking flag is never
     * consulted here.
     */
    private static boolean branchVetoed(Sha256Hash hash, ReferenceVerdicts.Result referenceVerdict) {
        if (hash == null || referenceVerdict == null) {
            return false;
        }
        return referenceVerdict.isVetoed(hash) || referenceVerdict.branchVetoed().contains(hash);
    }

    /**
     * Undo the event/cancel confirmation this beacon performed. Only a block
     * confirmed at this exact beacon chainlength is touched: a historical
     * event keeps the height that proved its funding. The forward pass spends
     * the event's inputs directly, so rollback must release them too; without
     * this, reconfirmation would skip the still-confirmed reference and never
     * restore the position or its refund.
     */
    private void unconfirmIfConfirmedByThisBeacon(ServiceBaseConfirmation base, Block block, long chainlength,
            BlockStoreInterface store) throws BlockStoreException {
        BlockEvaluation existing = store.getBlockEvaluationsByhashs(block.getHash());
        if (existing == null || !existing.isConfirmed() || existing.getChainlength() != chainlength) {
            return;
        }
        store.updateBlockEvaluationConfirmed(block.getHash(), false);
        store.updateBlockEvaluationChainlength(block.getHash(), -1);
        base.confirmTransaction(block, false, store);
        base.evictTransactionsAndBlockEva(block, store);
    }

    private static Sha256Hash evmContractResultKey(Sha256Hash beaconHash, String contractTokenid) {
        return Sha256Hash.of(
                (beaconHash.toString() + ":" + contractTokenid).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public long conflictDependency(ServiceBaseConfirmation base, ConflictCandidate candidate,
            boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
        ContractExecutionResult connected = candidate.getConflictPoint().getConnectedContractExecute();
        List<Contractresult> allWithPrev = ContractBlockStore.of(store).getContractresultWithPrev(connected.getPrevblockhash());
        for (Contractresult result : allWithPrev) {
            if (!candidate.getBlock().getBlockHash().equals(result.getBlockHash())
                    && !candidate.getBlock().getBlockHash().equals(result.getSpenderBlockHash())) {
                if (checkChainlength) {
                    if (result.getChainlength() > 0) {
                        return result.getChainlength();
                    }
                } else {
                    if (result.getChainlength() > 0) {
                        return result.getChainlength();
                    }
                    if (result.isConfirmed()) {
                        return ServiceBaseConfirmation.ConflictWithConfirmed;
                    }
                }
            }
        }
        for (Contractresult result : allWithPrev) {
            if (candidate.getBlock().getBlockHash().equals(result.getBlockHash())) {
                return ServiceBaseConfirmation.NoConflict;
            }
        }
        return checkReferencedBlocks(base, connected.getReferencedBlocks(), checkChainlength, store);
    }

    @Override
    public boolean usedConfirmed(ConflictCandidate candidate, BlockStoreInterface store) throws BlockStoreException {
        ContractExecutionResult connected = candidate.getConflictPoint().getConnectedContractExecute();
        if (Sha256Hash.ZERO_HASH.equals(connected.getPrevblockhash())) {
            return true;
        }
        Contractresult result = ContractBlockStore.of(store).getContractresult(connected.getPrevblockhash());
        return result != null && result.isConfirmed();
    }

    @Override
    public BlockWrap spendingBlock(ServiceBaseConfirmation base, ConflictCandidate candidate,
            BlockStoreInterface store) throws BlockStoreException {
        ContractExecutionResult connected = candidate.getConflictPoint().getConnectedContractExecute();
        Sha256Hash spender = connected.getSpenderBlockHash();
        return spender == null ? null : base.getBlockWrap(spender, store);
    }

    @Override
    public List<ContractEventRecord> openContractEvents(String tokenid, BlockStoreInterface store)
            throws BlockStoreException {
        if (!(store instanceof ContractBlockStore contractStore)) {
            // The extension is process-wide; a test or mixed harness may call
            // the debug token-sum audit on a store without the contract schema.
            return List.of();
        }
        return contractStore.getContractEventRecordOpen(tokenid);
    }

    private long checkReferencedBlocks(ServiceBaseConfirmation base, Set<Sha256Hash> referencedBlocks,
            boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
        for (Sha256Hash ref : referencedBlocks) {
            BlockWrap refBlock = base.getBlockWrap(ref, store);
            if (refBlock == null) {
                return ServiceBaseConfirmation.NoConflict;
            }
            for (ConflictCandidate referenced : refBlock.toConflictCandidates()) {
                long check = base.hasConflictDependencyChainlength(referenced, checkChainlength, store);
                if (check > ServiceBaseConfirmation.NoConflict) {
                    return check;
                }
            }
        }
        return ServiceBaseConfirmation.NoConflict;
    }
}
