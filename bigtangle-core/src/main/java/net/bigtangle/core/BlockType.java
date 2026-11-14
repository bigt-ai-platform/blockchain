package net.bigtangle.core;

import net.bigtangle.params.NetworkParameters;

public enum BlockType {
	/**
	 * Block type is persisted by {@link #name()} on the wire and in the
	 * {@code blocks.blocktype} VARCHAR column, and read back with
	 * {@link #valueOf(String)}. The ordinal is not the persisted identity, but
	 * some derived/display/queue paths use it, so add new constants at the end
	 * to keep those stable.
	 */

	BLOCKTYPE_INITIAL(false, Integer.MAX_VALUE, false), // Genesis block
	BLOCKTYPE_TRANSFER(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // Default
	BLOCKTYPE_BEACON(false, NetworkParameters.MAX_REWARD_BLOCK_SIZE, false), // Rewards
	BLOCKTYPE_TOKEN_CREATION(true, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // tokenissuance
	BLOCKTYPE_USERDATA(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // User-defined-data
	BLOCKTYPE_CONTRACT_EVENT(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // Smart-contracts
	BLOCKTYPE_GOVERNANCE(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // Governance
	BLOCKTYPE_FILE(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // User-defined-file
		BLOCKTYPE_CROSSTANGLE(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // mainnet to permissioned
	BLOCKTYPE_ORDER_OPEN(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // new-order
	BLOCKTYPE_ORDER_CANCEL(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // cancel-order
	BLOCKTYPE_CONTRACTEVENT_CANCEL(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // Order execution
	BLOCKTYPE_STAKE(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // PoS staking deposit
	BLOCKTYPE_SLASHING(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // PoS slashing proof
	BLOCKTYPE_EXIT(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // PoS voluntary exit
	BLOCKTYPE_NFT(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // NFT creation / user data
	BLOCKTYPE_EVM_DEPLOY(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // EVM contract creation
	BLOCKTYPE_EVM_CALL(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // EVM contract call / deposit / withdraw
	BLOCKTYPE_STABLECOIN_POLICY(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // stablecoin allow/deny policy
	BLOCKTYPE_SECURITY_ACTION(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false), // equity/bond corporate action
	BLOCKTYPE_SECURITY_CLAIM(false, NetworkParameters.MAX_DEFAULT_BLOCK_SIZE, false); // equity/bond entitlement claim

	private final boolean allowCoinbaseTransaction;
	private final int maxSize;
	private final boolean requiresCalculation;

	BlockType(boolean allowCoinbaseTransaction, int maxSize, boolean requiresCalculation) {
		this.allowCoinbaseTransaction = allowCoinbaseTransaction;
		this.maxSize = maxSize;
		this.requiresCalculation = requiresCalculation;
	}

	public boolean allowCoinbaseTransaction() {
		return allowCoinbaseTransaction;
	}

	public int getMaxBlockSize() {
		return maxSize;
	}

	public boolean requiresCalculation() {
		return requiresCalculation;
	}
}
