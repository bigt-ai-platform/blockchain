# Fee Market v1 - Post-Merge Review

Date: 2026-12-27
Scope: fee-market branch merge into `main` (policy, mempool, block
validation, wallet, order validation, endpoint, operator tooling).
Baseline: `plan/verification/fee-market-v1-baseline.md`.

## Findings fixed in this review

| Severity | Finding | Fix | Regression test |
|---|---|---|---|
| Critical | The full block fee path replaced `checkTxInputOutput` and lost per-token value conservation. On a fee-active chain a transaction could mint arbitrary token value while paying a valid BIG fee; exempt protocol messages had the same gap. | `ServiceBaseCheck.checkValueConservation` now runs before the fee/exemption decision for every non-mint transaction, including exempt ones. The batch producer shortcut enforces the same rule for input-bearing transactions. | `FeeMarketConsensusTest.paidFeeDoesNotBypassTokenValueConservation`, `FeeMarketConsensusTest.exemptProtocolMessageStillCannotMintUnbackedValue` |
| High | Mempool fee exemption checked only `dataClassName`. A transfer labelled `StakeDeposit` or a value-bearing transaction labelled `LayerAnchor` could avoid the fee and flood the mempool with transactions a block would reject. | Added `FeeExemption.isProtocolExemptForAdmission`: exemption now requires the transaction's mapped protocol block type and the value-free anchor carrier shape. | `FeeExemptionTest.admissionExemptionRequiresProtocolRouteAndCarrierShape`, `MempoolFeeMarketTest.protocolDataClassNameAloneDoesNotBypassMempoolFee` |
| High | Wallet fee refinement after signing reduced whatever trailing BIG output exceeded the deficit, which could silently short a recipient or order/contract output. | Change outputs are identity-marked when the wallet creates them; refinement may only reduce marked BIG change outputs. The extra output weight of a newly added BIG change is funded up front. | `WalletFeeSponsorTest.feeRefinementDoesNotReduceUnmarkedRecipientOutputs` |
| High | `Wallet.cancelOrder` attached a normal fee change output, but `ORDER_CANCEL` blocks require an output-free transaction. Output-free cancel actions also could be underpaid after signatures were added. | `attachBigFee` keeps `OrderCancelInfo` and `ContractEventCancelInfo` output-free, sorts BIG candidates to limit overpayment, adds inputs and re-signs until the signed fee is covered, and fails closed when it cannot. `cancelOrder` seeds the fixed-size legacy dataSignature before fee calculation. | `WalletFeeSponsorTest.orderCancelFeeAttachmentRemainsOutputFree` |
| High | Order validation/derivation split a BIG order burn with the flat `defaultFee` instead of the active scheduled fee, and required exact equality, so a wallet overpaying a conservative estimate could be rejected. | Shared `TransactionFeeAccounting.attachedFee(tx, params)` is used by order validation and derivation. On an active schedule a BIG offer needs at least `offer + attachedFee` (excess is fee revenue); legacy chains keep the historical exact split. | `OrderValidationSupportTest.activeFeeScheduleUsesTheScheduledFeeForVersionOneEscrow`, `OrderValidationSupportTest.activeFeeScheduleAllowsAnOverpaidBigOrderFee` |
| High | Wallet input signatures and `dataSignature` are mutually covered by transaction serialization; adding fee inputs before setting/finalizing `dataSignature` could leave invalid signatures. | `cancelOrder` and `saveUserdata` re-sign fee inputs after setting `dataSignature`; `OrderCancel` seeds its fixed-length legacy signature before fee weight is computed. | Wallet tests above plus existing data-action/order tests |

## Remaining notes and operator boundary

- `MainNetParams` (and therefore production `Layer0Params`/`OrderMatchL1Params`)
  now sets `defaultFee = 500000` and the v1 `FeeSchedule`; this changes the
  genesis/consensus parameter digest. Production activation still requires
  explicit operator approval, one coordinated image, and a fresh genesis.
  `L1-SOCIAL` stays explicitly fee-free (`defaultFee = 0`, disabled schedule).
  Legacy test params stay on the flat 1000-unit rule.
- The 0.5 BIG base covers a standard ML-DSA-87 payment inside the 13,000
  included weight. Dual-suite PQ, extra outputs, large persistent payloads,
  and excess input/signature weight pay the excess weight fee.
- Output-free cancel actions cannot receive BIG change. Their fee input may
  overpay the required fee; the protocol does not refund fee surplus, so the
  excess is validator reward. Wallets should prefer a small BIG fee UTXO for
  cancel actions.
- `UserSettingDataInfo` (`saveUserdata`) is only allowed on `L1-SOCIAL`, which
  is fee-free in production. If a paid chain later enables `USERDATA`, its
  dataSignature/fee-input circularity needs an explicit design decision.
- The hand-built `OrderOpen`/`ContractEvent` action split and `FeeSchedule`
  ceilings remain consensus inputs; changing any fixed v1 constant requires a
  new policy version and fresh genesis.

## Verification run

Executed against the merged tree:

```text
mvn -q -pl l1-order-server -am test \
  -Dtest=FeeMarketConsensusTest,MempoolFeeMarketTest,FeeExemptionTest,\
WalletFeeSponsorTest,TransactionFeePolicyTest,FeeVectorParityTest,\
OrderValidationSupportTest,FeeCalculateEndpointTest,BlockFeeAccountingTest,\
OrderEscrowFeeSurplusTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

All listed tests passed. Full operator verification with PostgreSQL
(`mvn -B verify` and the production helper checks) remains an operator step.
