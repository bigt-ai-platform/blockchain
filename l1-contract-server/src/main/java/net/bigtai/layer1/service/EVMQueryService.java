package net.bigtai.layer1.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.core.Sha256Hash;
import net.bigtai.evm.Address;
import net.bigtai.evm.BlockContext;
import net.bigtai.evm.EVMAddressUtil;
import net.bigtai.evm.EVMExecutionResult;
import net.bigtai.evm.EVMLog;
import net.bigtai.evm.EVMStateCodec;
import net.bigtai.evm.EVMTxReceipt;
import net.bigtai.evm.Message;
import net.bigtai.evm.MinimalEVMInterpreter;
import net.bigtai.evm.Word;
import net.bigtai.evm.WorldState;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.server.service.PrunedHistoryContract;
import net.bigtai.store.BlockStoreInterface;

/**
 * Read-only access to the EVM world state and receipts for the Layer-1 EVM
 * contract. The world state is reconstructed deterministically from the latest
 * confirmed {@code Contractresult} blob (the engine's {@code extraData}).
 */
@Service
public class EVMQueryService {

	@Autowired
	private net.bigtai.server.service.StoreService storeService;

	public WorldState loadWorldState(String contractTokenid) throws BlockStoreException {
		BlockStoreInterface store = storeService.getStore();
		try {
			Contractresult last = ContractBlockStore.of(store).getMaxConfirmedContractresult(contractTokenid);
			return worldStateFrom(last);
		} finally {
			store.close();
		}
	}

	public WorldState worldStateFrom(Contractresult last) {
		if (last == null || last.getContractExecutionResult() == null) {
			return new WorldState();
		}
		try {
			net.bigtai.core.ContractExecutionResult res = new net.bigtai.core.ContractExecutionResult()
					.parseChecked(last.getContractExecutionResult());
			if (res.getExtraData() != null) {
				return EVMStateCodec.deserialize(res.getExtraData());
			}
		} catch (RuntimeException e) {
			// fall through to empty state
		}
		return new WorldState();
	}

	public String getBalance(String contractTokenid, String evmAddressHex) throws BlockStoreException {
		WorldState ws = loadWorldState(contractTokenid);
		return ws.getBalance(Address.fromHex(evmAddressHex)).toString(16);
	}

	public String getNonce(String contractTokenid, String evmAddressHex) throws BlockStoreException {
		WorldState ws = loadWorldState(contractTokenid);
		return Long.toString(ws.getAccount(Address.fromHex(evmAddressHex)) != null
				? ws.getAccount(Address.fromHex(evmAddressHex)).getNonce() : 0L);
	}

	public String getStorageAt(String contractTokenid, String evmAddressHex, String slotHex) throws BlockStoreException {
		WorldState ws = loadWorldState(contractTokenid);
		Word value = ws.getStorage(Address.fromHex(evmAddressHex)).get(Word.fromBytes(hexToBytes(slotHex)));
		return value.toBigInteger().toString(16);
	}

	public String getCode(String contractTokenid, String evmAddressHex) throws BlockStoreException {
		WorldState ws = loadWorldState(contractTokenid);
		return hex(ws.getCode(Address.fromHex(evmAddressHex)));
	}

	public String getStateRoot(String contractTokenid) throws BlockStoreException {
		WorldState ws = loadWorldState(contractTokenid);
		return net.bigtai.evm.EVMStateRoot.compute(ws).toString();
	}

	/** Latest confirmed EVM block height (= the confirmed Contractresult chainlength). */
	public String getBlockNumber(String contractTokenid) throws BlockStoreException {
		BlockStoreInterface store = storeService.getStore();
		try {
			Contractresult last = ContractBlockStore.of(store).getMaxConfirmedContractresult(contractTokenid);
			return last == null ? "0" : Long.toString(last.getChainlength());
		} finally {
			store.close();
		}
	}

	/** Read-only execution: runs the message against a copy of the world state. */
	public String call(String contractTokenid, String fromBase58, String toHex, String dataHex, String valueHex)
			throws BlockStoreException {
		WorldState ws = loadWorldState(contractTokenid);
		Address from = EVMAddressUtil.evmAddressFromBase58(fromBase58);
		Address to = Address.fromHex(toHex);
		byte[] data = dataHex == null || dataHex.isEmpty() ? new byte[0] : hexToBytes(dataHex);
		BigInteger value = valueHex == null || valueHex.isEmpty() ? BigInteger.ZERO : new BigInteger(valueHex, 16);
		Message msg = Message.call(from, from, to, value, data, 30_000_000L, Word.ZERO);
		EVMExecutionResult res = new MinimalEVMInterpreter().execute(msg, ws, BlockContext.createDefault(0, 0));
		return hex(res.getReturnData());
	}

	public EVMTxReceipt getReceipt(String contractTokenid, String evmBlockHashHex)
			throws BlockStoreException, PrunedHistoryException {
		BlockStoreInterface store = storeService.getStore();
		try {
			Sha256Hash blockHash = Sha256Hash.wrap(evmBlockHashHex);
			byte[] receiptBytes = ContractBlockStore.of(store).getEVMReceipt(blockHash);
			if (receiptBytes == null) {
				// R10/Phase 3a: distinguish a pruned block's missing receipt
				// from an ordinary absent receipt instead of returning null.
				PrunedHistoryContract.assertBlockReadable(store, blockHash, "receipt");
				return null;
			}
			return EVMTxReceipt.parse(receiptBytes);
		} finally {
			store.close();
		}
	}

	public List<EVMLog> getLogs(String contractTokenid, String evmAddressHex) throws BlockStoreException {
		List<EVMLog> logs = new ArrayList<>();
		Address filter = evmAddressHex == null || evmAddressHex.isEmpty() ? null : Address.fromHex(evmAddressHex);
		BlockStoreInterface store = storeService.getStore();
		try {
			for (byte[] receiptBytes : ContractBlockStore.of(store).getEVMReceiptsByToken(contractTokenid)) {
				EVMTxReceipt receipt = EVMTxReceipt.parse(receiptBytes);
				for (EVMLog log : receipt.getLogs()) {
					if (filter == null || filter.equals(log.getAddress())) {
						logs.add(log);
					}
				}
			}
		} finally {
			store.close();
		}
		return logs;
	}

	private static byte[] hexToBytes(String hex) {
		if (hex == null) {
			return new byte[0];
		}
		String h = hex.startsWith("0x") || hex.startsWith("0X") ? hex.substring(2) : hex;
		if ((h.length() & 1) != 0) {
			h = "0" + h;
		}
		return net.bigtai.core.Utils.HEX.decode(h);
	}

	private static String hex(byte[] bytes) {
		return "0x" + net.bigtai.core.Utils.HEX.encode(bytes);
	}
}
