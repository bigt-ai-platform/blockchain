/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.params;

public enum ReqCmd {
	// Block
	submitTransaction, submitTransactions, getBlockByHash, getBlocksByHashList, findBlockEvaluation, searchBlockByBlockHashs, batchBlock,
	// Bridge
	processPegIn, processPegOut, getBridgeInfo, getBridgeState, getBridgeStates, getBridgeProof,
	getBridgeUpdate,
	getBridgeBootstrapState,
	// C4 decentralized vault custody: operator partial-signature protocol
	signVaultReleaseRequest, submitVaultReleasePartial,

	getTip, getTips, adjustHeight, findRetryBlocks,
	// Chain
	getChainNumber, getAllConfirmedReward, blocksFromChainLength,blocksFromNonChainHeight,
	// Mempool
	getPendingTransactions,
	// Token
	searchTokens, getTokenById, getTokenIndex, getTokenSignByAddress, searchExchangeTokens, searchWebTokens, searchContractTokens, getPredictionState,
	getStablecoinPolicy,

	getTokenSignByTokenid, signToken, getTokenSigns, getTokenPermissionedAddresses, getDomainNameBlockHash,
	// Block Order
	getOrders, getOrdersTicker,
	// Outputs
	getOutputByKey, getOutputDetail, getOutputs, getOutputsHistory, outputsOfTokenid, getBalances,getAccountBalances, getTransactionStatus, getTransactionsStatusByAddress,

	// payment
	launchPayMultiSign, payMultiSign,

	getPayMultiSignList, getPayMultiSignAddressList, payMultiSignDetails,
	 
	//user data
	getUserData, userDataList,  
	// subtangle
	regSubtangle, updateSubtangle, getSessionRandomNum,
	// permissioned
	addAccessGrant, deleteAccessGrant,
    // check point value
    getAnchors,
    // PoS
    submitAttestation, getAttestations, processWithdrawal, submitSlashingProof, requestValidatorExit,
    stakeDeposit, activateValidator, getValidators, getBaseFee, setValidatorKey, getValidatorKey,
    getOptimisticFinality,
    // NFT
    createNft, saveUserdata,
    // Equity / bond security actions
    getSecurityActions, getSecurityAction, getSecurityClaims, getSecuritySnapshot,
    getSecurityEntitlements, getSecuritySupply, createSecuritySnapshot,
    // Rollout gate: this node's validator identity + recent own attestations
    getFinalityEvidence
}
