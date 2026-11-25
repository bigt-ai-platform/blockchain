package net.bigtai.layer1.contract;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.EVMTransactionInfo;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.evm.BlockContext;
import net.bigtai.evm.EVMAddressUtil;
import net.bigtai.evm.EVMBatchResult;
import net.bigtai.evm.EVMStateCodec;
import net.bigtai.evm.EVMTx;
import net.bigtai.evm.EVMTxProcessor;
import net.bigtai.evm.EVMTxReceipt;
import net.bigtai.evm.MinimalEVMInterpreter;
import net.bigtai.evm.Word;
import net.bigtai.evm.WorldState;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.l1.contract.executor.ContractExecutor;
import net.bigtai.store.BlockStoreInterface;

/**
 * Layer-1 EVM contract engine. Implements {@link ContractExecutor} and executes
 * the EVM transactions referenced by a beacon block against the EVM world state
 * derived from the previous contract result, producing a deterministic state
 * root and the UTXO payouts for EVM withdrawals.
 *
 * <p>The world state is persisted inside the {@link ContractExecutionResult}
 * {@code extraData} (see {@link EVMStateCodec}) so every node can re-derive and
 * compare it — that root is the consensus output.
 */
public class EVMContractEngine implements ContractExecutor {

	public static final String CLASSNAME = "net.bigtai.l1.evm.EVMContract";
	private static final long DEFAULT_BLOCK_GAS_LIMIT = 30_000_000L;

	@Override
	public ContractExecutionResult executeContract(ContractConnectSupport support, NetworkParameters networkParameters,
			Block block, BlockStoreInterface blockStore, String contractid,
			Contractresult prevHash, Set<Sha256Hash> referencedblocks) throws BlockStoreException {
		Token contract = blockStore.getTokenID(contractid).get(0);
		return executeContract(support, networkParameters, block, blockStore, contract, prevHash, referencedblocks);
	}

	public ContractExecutionResult executeContract(ContractConnectSupport support, NetworkParameters networkParameters,
			Block block, BlockStoreInterface blockStore, Token contract,
			Contractresult prevHash, Set<Sha256Hash> referencedblocks) throws BlockStoreException {

		// 1. load the previous world state (or empty for the first execution)
		WorldState worldState = loadPreviousState(prevHash);

		// 2. collect this contract's EVM blocks in canonical order
		List<Sha256Hash> ordered = new ArrayList<>(referencedblocks);
		Collections.sort(ordered);

		List<EVMTx> txs = new ArrayList<>();
		List<Sha256Hash> txBlocks = new ArrayList<>();
		List<Withdrawal> withdrawals = new ArrayList<>();
		List<Sha256Hash> processed = new ArrayList<>();

		for (Sha256Hash h : ordered) {
			Block b = support.getBlock(h, blockStore);
			if (b.getBlockType() != BlockType.BLOCKTYPE_EVM_DEPLOY
					&& b.getBlockType() != BlockType.BLOCKTYPE_EVM_CALL) {
				continue;
			}
			EVMTransactionInfo info = new EVMTransactionInfo().parseChecked(b.getTransactions().get(0).getData());
			if (!contract.getTokenid().equals(info.getContractTokenid())) {
				continue;
			}
			processed.add(h);
			net.bigtai.evm.Address sender = EVMAddressUtil.evmAddressFromBase58(info.getFromAddress());

			if (info.getValue() != null && info.getValue().signum() > 0) {
				worldState.addBalance(sender, info.getValue());
			}

			if (info.isDeploy() || info.isCall()) {
				net.bigtai.evm.Address to = info.getTo() == null ? null : net.bigtai.evm.Address.fromHex(info.getTo());
				txs.add(new EVMTx(sender, to,
						info.getValue() == null ? BigInteger.ZERO : info.getValue(),
						info.getData() == null ? new byte[0] : info.getData(),
						info.getGasLimit(), Word.of(info.getGasPrice()), info.getNonce()));
				txBlocks.add(h);
			} else if (info.isWithdraw()) {
				withdrawals.add(new Withdrawal(sender, info.getValue(), info.getTokenid(), info.getFromAddress()));
			}
			// pure deposit: already credited above
		}

		if (processed.isEmpty()) {
			return null;
		}

		// 3. execute the EVM batch
		BlockContext blockContext = new BlockContext(Word.ZERO, block.getTimeSeconds(),
				block.getHeight(), Word.ZERO, DEFAULT_BLOCK_GAS_LIMIT, 0,
				Word.ZERO, h -> Word.ZERO);
		EVMTxProcessor processor = new EVMTxProcessor(new MinimalEVMInterpreter(), blockContext);
		net.bigtai.evm.EVMBatchResult batch = processor.process(txs, worldState);

		// 4. withdrawals: deduct EVM balance and emit UTXO payouts
		Transaction outputTx = new Transaction(networkParameters);
		boolean hasPayout = false;
		for (Withdrawal w : withdrawals) {
			if (batch.getWorldState().subtractBalance(w.evmAddress, w.amount)) {
				String tokenid = w.tokenid != null ? w.tokenid : contract.getTokenid();
				outputTx.addOutput(new Coin(w.amount, tokenid),
						Address.fromBase58(networkParameters, w.base58Address));
				hasPayout = true;
			}
		}
		if (hasPayout) {
			TransactionInput input = TransactionInput.fromScriptBytes(networkParameters, outputTx,
					Script.createInputScript(block.getPrevBlockHash().getBytes(),
							block.getPrevBranchBlockHash().getBytes()));
			outputTx.addInput(input);
			outputTx.setMemo(new net.bigtai.core.MemoInfo("evmWithdraw"));
		}

		// 5. persist receipts (deterministic side effect)
		for (int i = 0; i < txs.size(); i++) {
			if (i < batch.getReceipts().size()) {
				ContractBlockStore.of(blockStore).insertEVMReceipt(txBlocks.get(i), contract.getTokenid(),
						batch.getReceipts().get(i).toByteArray());
			}
		}

		// 6. build the deterministic result
		Sha256Hash prevBlockHash = prevHash == null ? Sha256Hash.ZERO_HASH : prevHash.getBlockHash();
		long chainlength = (prevHash == null ? 0 : prevHash.getChainlength()) + 1;
		ContractExecutionResult result = new ContractExecutionResult(contract.getTokenid(),
				outputTx.getHash(), outputTx, prevBlockHash,
				new java.util.HashSet<>(), new java.util.HashSet<>(), block.getTimeSeconds(),
				new java.util.HashSet<>(), new java.util.HashSet<>(processed), chainlength);
		result.setExtraData(EVMStateCodec.serialize(batch.getWorldState()));
		return result;
	}

	private WorldState loadPreviousState(Contractresult prevHash) {
		if (prevHash == null || Sha256Hash.ZERO_HASH.equals(prevHash.getBlockHash())
				|| prevHash.getContractExecutionResult() == null) {
			return new WorldState();
		}
		try {
			ContractExecutionResult prev = new ContractExecutionResult().parseChecked(prevHash.getContractExecutionResult());
			if (prev.getExtraData() != null) {
				return EVMStateCodec.deserialize(prev.getExtraData());
			}
		} catch (RuntimeException e) {
			// fall through to a fresh state; a mismatched root will be caught by
			// the state-root comparison on every node
		}
		return new WorldState();
	}

	private static final class Withdrawal {
		final net.bigtai.evm.Address evmAddress;
		final BigInteger amount;
		final String tokenid;
		final String base58Address;

		Withdrawal(net.bigtai.evm.Address evmAddress, BigInteger amount, String tokenid, String base58Address) {
			this.evmAddress = evmAddress;
			this.amount = amount == null ? BigInteger.ZERO : amount;
			this.tokenid = tokenid;
			this.base58Address = base58Address;
		}
	}
}
