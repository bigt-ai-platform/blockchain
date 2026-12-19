package net.bigtai.l1.contract.executor;

import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.store.BlockStoreInterface;

/**
 * Service Provider Interface for executing a contract. Implemented by the
 * Layer-1 module ({@code ContractEngine}) and looked up by
 * {@code bigt-ai-servercore} via {@link ContractExecutorRegistry} so that
 * servercore never imports {@code ServiceContract} / {@code layer1-servercore}
 * directly. This is what dissolves the circular dependency described in
 * {@link ContractConnectSupport}.
 *
 * <p>Mirrors {@code ServiceContract.executeContract}.
 */
public interface ContractExecutor {

	/**
	 * Re-run the contract referenced by {@code contractid} against the given
	 * referenced blocks and produce the deterministic execution result.
	 *
	 * @param support         access to the base hierarchy methods the engine
	 *                        needs ({@code getBlock}, {@code connectUTXOs},
	 *                        {@code connectTypeSpecificUTXOs})
	 * @param networkParameters the chain parameters (for tx/address construction)
	 * @param block           the contract-execute block being processed
	 * @param blockStore      the store
	 * @param contractid      the contract token id
	 * @param prevHash        the previous contract result in the chain
	 * @param referencedblocks the blocks approved by this execute block
	 */
	ContractExecutionResult executeContract(ContractConnectSupport support, NetworkParameters networkParameters,
			Block block, BlockStoreInterface blockStore, String contractid, Contractresult prevHash,
			Set<Sha256Hash> referencedblocks) throws BlockStoreException;

	/**
	 * Branch-verdict variant: {@code referenceVerdict} is the confirming
	 * beacon's shared accepted/vetoed/deferred verdict. Implementations that
	 * inspect referenced events must derive vetoes from it (and its cumulative
	 * {@code branchVetoed} set), never from a node-local evaluation flag.
	 */
	default ContractExecutionResult executeContract(ContractConnectSupport support, NetworkParameters networkParameters,
			Block block, BlockStoreInterface blockStore, String contractid, Contractresult prevHash,
			Set<Sha256Hash> referencedblocks, ReferenceVerdicts.Result referenceVerdict)
			throws BlockStoreException {
		return executeContract(support, networkParameters, block, blockStore, contractid, prevHash,
				referencedblocks);
	}
}
