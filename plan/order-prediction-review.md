# Order and prediction implementation review

Scope: `l1-order-server` order admission/settlement and the merged prediction
engine, reviewed at beacon settlement/rollback and at admission/validation, per
`AGENTS.md` (L0 must not change).

Method: source trace of both submission paths (`submitTransaction` /
`submitTransactions` / `batchBlock`), the matcher (`ServiceBaseOrder`) and the
prediction executor/handlers, plus the existing unit and PostgreSQL suites.
Findings are listed by severity with the lifecycle step, expected vs observed
behaviour, and test evidence or an explicit coverage gap.

## Findings fixed in the second review pass

### H3 — The block committed and was announced before its publication claim

- Files: `bigt-ai-servercore/.../BlockSaveService.java` (`saveOwnedBatchBlock`),
  `bigt-ai-servercore/.../BlockStoreService.java` (`addNonChain`).
- Lifecycle step: admission / publication ownership (plan step 1).
- Observed: `addNonChain` unconditionally ran
  `beginDatabaseBatchWrite`/`commitDatabaseBatchWrite`, so `saveBatchBlock`
  committed the block and released the `actionadmission` row locks before
  `markActionPublished`; `saveBatchBlock` also broadcast the block before the
  claim update. A crash in that window left a published block with a
  `DURABLE`/`MICRO` claim, so a retry could publish a second block.
- Fix: `addNonChain` accepts `manageTransaction=false` (default true, so every
  existing/L0 caller is unchanged). The owned publication path persists with
  that flag and with announcement disabled, marks every claim PUBLISHED, then
  commits block + claims in one transaction and only then broadcasts. A failed
  commit aborts and evicts the cached validated block.
- Evidence: `BlockSaveServiceBatchShapeTest.publicationCommitsTheBlockAndClaimBeforeBroadcasting`
  asserts the exact `begin → lock → save → publish → commit → broadcast`
  sequence and that the persist call is made with transaction/announcement
  delegated to the claim path.

### H4 — Competing funded actions could both pass admission

- File: `bigt-ai-servercore/.../MempoolService.java` (`checkAndAdd`,
  `reserveAdmissionInputs`, `requeue`/`finishCheckAndAdd`).
- Lifecycle step: admission / double-spend ownership (plan step 1).
- Observed: micro admission checked only the process-local `spentOutpoints`
  map, claimed only the transaction hash, and then inserted the outpoint
  unconditionally. Two different transactions spending one output could both
  pass in one process, and a micro and a durable caller on separate
  connections could both reserve the same output.
- Fix: both micro paths now call the same owner-checked
  `claimTransactionOutputSpendPending` reservation used by durable admission,
  on the same store connection; a failed reservation releases the reservations
  this admission made and, when it also newly acquired the action claim, that
  claim too. The process map uses `putIfAbsent` and fails closed if another
  transaction already owns the outpoint. Reorg recovery (`reSubmitUnsealed`)
  reserves as well.
- Evidence: `MempoolDedupTest.microAdmissionReservesTheOutpointInTheDatabase`
  proves two transactions cannot both reserve one outpoint;
  `ActionAdmissionDbTest.competingTransactionsCannotBothReserveOneOutpoint`
  proves the same across two PostgreSQL connections and shows the owner hash.

### H5 — Lease expiry could republish a still-live action

- Files: `l1-order-server/.../OrderPostgreSQLFullBlockStore.java`
  (`reclaimStalePublishedAction`, `invalidatePublishedActions`,
  `adoptPublishedBlockFromStatus`),
  `bigt-ai-servercore/.../ServiceBaseConfirmation.java` (`unconfirm`),
  `bigt-ai-servercore/.../MempoolService.java` (`claimAction`).
- Lifecycle step: publication / rollback / retry (plan steps 1 and 4).
- Observed: a claim was reclaimed whenever its block was simply not confirmed
  at query time. A valid block waiting for a beacon longer than the 30-minute
  lease could still confirm after a replacement action was published. Inputless
  cancels have no spend conflict to arbitrate the copies. Legacy PUBLISHED rows
  with a null `blockhash` could neither be reclaimed nor recognised as
  confirmed residue.
- Fix: reclaim now requires authoritative invalidation: the claim was marked
  `DROPPED` by an unconfirmation, or its recorded block is `solid < 0` /
  conflict-invalidated (`chainlength < -1`). Confirming a block whose claim is
  PUBLISHED now marks the claim `DROPPED` through a new store capability
  (default no-op on L0), so an orphaned action — including an inputless cancel —
  is retryable immediately instead of waiting out a lease. Legacy null-hash
  claims adopt their publishing block from the transaction-status/output rows,
  or for inputless cancels from a verified scan of singleton action blocks,
  before classification; if no evidence exists they remain conservatively
  refused (documented residual).
- Evidence: `ActionAdmissionDbTest` now asserts that a still-eligible
  unconfirmed block is never reclaimed, an invalidated/dropped one is, and a
  legacy null-hash row adopts confirmed evidence. These all require PostgreSQL.

### H6 — A partially rejected micro submission lost its valid prefix

- File: `bigt-ai-servercore/.../MempoolService.java` (`submitTransactions`).
- Lifecycle step: admission / retry (plan step 1).
- Observed: on a mid-payload failure the accepted prefix was removed from the
  queues and outpoint maps but kept its `seenTxIds` entry and `MICRO` claim. A
  retry in the same process returned at `claimSeen`, was never queued, and the
  client received no rejection.
- Fix: the rollback now removes the dedup entry, releases the MICRO admission
  claim and releases the durable outpoint reservations owned by those
  transactions.
- Evidence: `MempoolDedupTest.partiallyRejectedMicroBatchReleasesTheAcceptedPrefix`
  submits a valid order followed by a rejected oversized transaction and then
  retries the valid one without restarting.

### H7 — Prediction fee accounting depended on the declared offer token

- Files: `l1-order-server/.../PredictionContractExecutor.java` (`collect`,
  `fillBurns`), `bigt-ai-servercore/.../BlockSaveService.java`
  (`accumulateBlockFees`).
- Lifecycle step: prediction settlement / fee accounting (plan steps 3 and 5).
- Observed: the collateral burn was capped only when the declared offer token
  matched the configured collateral. In a BIG-collateral market an
  outcome-denominated event can carry a BIG fee; the failed/cancelled event
  refunded that fee as collateral while `BlockSaveService` also booked it as
  fee revenue. Conversely, the cap truncated a genuine non-BIG collateral burn.
- Fix: `fillBurns` now keeps the declared offer token and value and reconciles
  them with the verified net burn: with BIG collateral only the declared BIG
  offer is collateral (any excess BIG burn is fee, and a non-BIG declaration
  leaves no BIG collateral); with non-BIG collateral the actual burn is used
  (there is no native fee to separate). Fee accounting is scoped to the order
  settlement chain and also excludes a BIG `OrderOpen` escrow, so L0 behaviour
  is unchanged.
- Evidence: `PredictionEventAuthenticationTest.anOutcomeDenominatedEventInABigMarketDoesNotRefundItsBigFee`
  and `nonBigCollateralIsNotTruncatedByASmallerDeclaredOffer`;
  `BlockFeeAccountingTest` covers BIG contract collateral, BIG order escrow,
  outcome-denominated offers and the unchanged L0 path.

### H8 — A pre-activation checkpoint could count one resolver twice

- Files: `l1-order-server/.../PredictionState.java`
  (`reconcileIdentityAliases`), `l1-order-server/.../PredictionContractExecutor.java`
  (`executeContract`).
- Lifecycle step: prediction validation/settlement at the activation boundary
  (plan step 3).
- Observed: votes restored from a checkpoint were tallied under their original
  spelling. A resolver stored as `R1` and `r1` counted for two seats; hardened
  resolution updated only the first case-insensitive match, and hardened
  liveness could finalize a saved PENDING state from the duplicated tally.
- Fix: at the start of a hardened execution the checkpoint is canonicalised
  deterministically: votes collapse to the lexicographically smallest spelling,
  staked voter maps keep one canonical identity (bonded amounts are summed, so
  no escrow is lost), and a PENDING quorum that existed only through aliases is
  reopened. Replay below activation never calls this.
- Evidence: `PredictionEngineTest.preActivationAliasesCannotReachQuorumAndThePendingStateIsReopened`.

### H9 — Order conservation was only an upper bound

- File: `bigt-ai-servercore/.../ServiceBaseOrder.java`
  (`assertPayoutConservation`).
- Lifecycle step: order settlement (plan step 2).
- Observed: only `paid <= escrow removed` was asserted. `OrderPayoutConservationTest.roundingDustPasses`
  explicitly accepted 99 paid against 100 removed, so value could be silently
  burned.
- Fix: the invariant now requires equality per token across payouts, refunds,
  fills and remaining escrow, and rejects a payout token nobody escrowed.
- Evidence: `OrderPayoutConservationTest` (`missingPayoutIsRejected`,
  `payoutWithoutEscrowIsRejected`, existing balanced/partial-fill cases). The
  `OrderMath` buy-fill split already emits every debited unit and is covered by
  `OrderMathTest`.

### H10 — The combined restart suite bypassed the prediction executor

- File: `l1-order-server/src/test/.../OrderBeaconRestartDbTest.java`.
- Lifecycle step: settlement / rollback / restart (plan step 4).
- Observed: the first test inserted an empty prediction result manually on both
  forward passes, so it could not detect a changed prediction payout hash or a
  missing prediction payout UTXO after reconfirmation.
- Fix: the beacon now carries a real funded prediction create + split through
  the registered `PredictionContractExecutor` /
  `L1ContractExecutionConfirmation`. The test captures the prediction payout
  hash and the two outcome UTXOs (value, token and owner script) before
  restart, unconfirms both order and prediction, and asserts the same hash and
  UTXOs after reconfirmation, with both event fundings restored then spent
  again once.
- Evidence: `OrderBeaconRestartDbTest` (7 tests, PostgreSQL required).

## Findings fixed in the third review pass

### H11 — Exact order conservation changed the shared L0 predicate

- File: `bigt-ai-servercore/.../ServiceBaseOrder.java` (`assertPayoutConservation`).
- Lifecycle step: order settlement / historical replay (plan step 2).
- Observed: the equality rule ran on every chain and every height, so a
  historical payout that left truncation dust became invalid during replay.
- Fix: the invariant now takes an `exact` flag. Only an order-settlement chain
  at/above the hardening height uses equality; L0 and pre-activation replay
  keep the historical upper-bound predicate (paid may be less, never more).
- Evidence: `OrderPayoutConservationTest` now verifies both verdicts
  (`legacyPredicateStillAllowsTruncationDust`,
  `legacyPredicateStillRejectsMinting`) alongside the hardened equality cases.

### H12 — A restart-retry of a funded micro action was treated as a durable duplicate

- File: `bigt-ai-servercore/.../MempoolService.java` (`verifyTransaction`).
- Lifecycle step: admission / restart retry (plan step 1).
- Observed: a persisted `spendpendingtxhash` owned by the same transaction was
  treated as proof that the DURABLE queue owned publication. After a restart
  the MICRO payload was gone, so the retry returned as a duplicate without
  re-enqueueing.
- Fix: when the reservation belongs to this transaction, the persisted action
  owner is consulted first. Only DURABLE/PUBLISHED (or a claim-less legacy
  reservation) is a duplicate; a MICRO claim is the same queue's restart
  recovery and is re-enqueued with its existing reservation.
- Evidence: `MempoolDedupTest` still covers dedup; `MempoolAdmissionClaimTest`
  covers the claim decisions. The restart micro retry remains a PostgreSQL
  end-to-end gap (no in-memory equivalent can create the persisted row).

### H13 — Micro batch admission could leave claims/reservations or expose a prefix

- File: `bigt-ai-servercore/.../MempoolService.java` (`checkAndAdd`,
  `submitTransactions`, `reserveAdmissionInputs`).
- Lifecycle step: admission / atomicity (plan step 1).
- Observed: the claim and each input reservation were separate writes, and
  `submitTransactions` published each accepted prefix to the drainer before the
  rest of the payload passed.
- Fix: micro admission owns a database transaction across the action claim and
  all input reservations; a batch owns one transaction for the whole payload.
  Accepted transactions are staged and become visible to the drainer only
  after commit. A failed batch aborts the database writes and releases only
  its in-memory guards.
- Evidence: `MempoolDedupTest.partiallyRejectedMicroBatchReleasesTheAcceptedPrefix`
  now exercises the transactional path; the concurrent-drain window is closed
  by construction (no queue insertion before commit).

### H14 — Unwinding an older block could drop a newer live publication

- Files: `l1-order-server/.../OrderPostgreSQLFullBlockStore.java`
  (`invalidatePublishedActions`, `reclaimStalePublishedAction`,
  `resetInvalidatedActionAdmission`),
  `bigt-ai-servercore/.../MempoolService.java` (`reSubmitUnsealed`,
  `claimAction`).
- Lifecycle step: rollback / retry (plan steps 1 and 4).
- Observed: invalidation matched only the transaction hash, and recovery reset
  the current claim unconditionally, so an older unwind could take ownership
  from a newer block.
- Fix: invalidation only drops the claim whose recorded `blockhash` is the
  block being unwound, restarting its lease from the unconfirmation. A DROPPED
  claim whose block was re-adopted is restored to PUBLISHED instead of
  reclaimed. Reorg recovery deletes only a claim whose recorded block is
  missing/invalidated; a live newer publication is kept.
- Evidence: `ActionAdmissionDbTest` adds
  `unwindingAnOlderBlockDoesNotInvalidateANewerPublication` and
  `aReAdoptedBlockRestoresItsDroppedClaim` (PostgreSQL-gated).

### H15 — Pre-activation staked aliases could resolve one way and pay the other

- File: `l1-order-server/.../PredictionState.java` (`reconcileIdentityAliases`).
- Lifecycle step: prediction validation/settlement at activation (plan step 3).
- Observed: voter aliases were merged for payout, but `voteWeights` kept the
  old per-outcome totals, so one stake could count for one side at resolution
  and be paid on the other.
- Fix: the outcome weights are rebuilt from the same canonical voter/amount
  maps used for payout. One identity has one outcome and one merged stake.
- Evidence: `PredictionEngineTest.stakedCheckpointAliasesUseOneWeightAndOnePayoutEntitlement`.

### H16 — The declared BIG offer could absorb the prediction fee

- Files: `l1-order-server/.../PredictionContractExecutor.java` (`fillBurns`),
  `bigt-ai-servercore/.../MempoolService.java`
  (`verifyPredictionFeeSplit`),
  `bigt-ai-servercore/.../BlockSaveService.java` (`declaredBigOffer`).
- Lifecycle step: prediction admission / settlement / fee accounting (plan
  steps 3 and 5).
- Observed: admission checked the fee against the undivided BIG burn, and a
  declaration equal to the whole burn was credited as collateral while fee
  revenue stayed zero.
- Fix: hardened admission requires the verified BIG burn to cover the declared
  collateral plus `FEE_DEFAULT`. Settlement rejects a burn that cannot fund
  both and credits at most the declared collateral, keeping the remainder as
  fee. Fee accounting subtracts the declaration only when the executor's
  hardening rule is active at the next settlement height; below activation the
  historical whole-burn result is preserved. L0 is unchanged.
- Evidence: `PredictionEventAuthenticationTest.aDeclaredBigOfferCannotAbsorbTheAttachedFee`
  and the updated attached-fee/BIG-market cases; `BlockFeeAccountingTest`
  adds the pre-activation case.

### H17 — The combined restart test did not use the production beacon path

- File: `l1-order-server/src/test/.../OrderBeaconRestartDbTest.java`.
- Lifecycle step: confirm → restart → unconfirm → reconfirm (plan step 4).
- Observed: the test called the order and prediction extensions separately,
  used `PARAMS` (hardening at `Long.MAX_VALUE`) at beacon height 10, and never
  injected a missing dependency.
- Fix: the test uses `HARDENED`, registers `OrderMatchingConfirmation`, and
  drives `confirmBlocksSorted` / `unconfirmBlocksSorted`. It removes a
  prediction event block to force a failed unwind, asserts the head,
  predecessor, spend state, payout UTXOs and ticker did not change, restores
  the dependency, retries, then reconfirms and compares the payout hashes and
  UTXOs.
- Atomicity support: `ServiceBaseConfirmation.unconfirmBlocksSorted` now wraps
  an ORDER-store unwind in one transaction (participating in an enclosing
  transaction), so a missing dependency aborts every feature's rollback
  together. L0 keeps its per-block writes.
- Evidence: `OrderBeaconRestartDbTest` (7 tests, PostgreSQL required).

### M2 — Legacy inputless cancellations were searched in the wrong byte order

- File: `l1-order-server/.../OrderPostgreSQLFullBlockStore.java`
  (`adoptPublishedBlockFromStatus`).
- Lifecycle step: legacy claim recovery (plan step 1).
- Observed: the fallback scanned for `txHash.getBytes()`, but a singleton
  block serializes its merkle root with `getReversedBytes()`, so a legacy
  inputless cancel could remain stuck as a null-hash PUBLISHED claim.
- Fix: the scan matches both byte orders; the existing deserialization check
  still proves that the candidate block actually contains the transaction.
- Evidence: `ActionAdmissionDbTest.anInputlessLegacyClaimAdoptsItsSingletonBlock`
  (PostgreSQL-gated).

### M3 — Legacy v1 BIG escrow differed between validation and connection

- File: `l1-order-server/.../OrderValidationSupport.java`
  (`legacyVersionOneEscrow`, `checkFullOrderOpen`, `connectOrder`).
- Lifecycle step: order admission/connection (plan step 1).
- Observed: validation set the v1 offer to the whole burn and then compared it
  to burn minus `FEE_DEFAULT`, while connection used the whole burn, so a v1
  BIG order could never satisfy both.
- Fix: one helper derives the legacy escrow as the verified burn minus the
  attached BIG fee (full burn for non-BIG). Both validation and connection use
  it.
- Evidence: `OrderValidationSupportTest` covers the helper, full
  `checkFullOrderOpen`, and the connected `OrderRecord` with a nonzero
  `FEE_DEFAULT`.

## Findings fixed in the fourth review pass

### H18 — An L0 anchor change leaked into the order/prediction change set

- Files: `layer0-server/.../DispatcherController.java`,
  `bigt-ai-servercore/.../BlockStoreInterface.java`,
  `bigt-ai-servercore/.../DatabaseFullBlockStore.java`,
  `bigt-ai-servercore/.../DatabaseFullBlockStoreBase.java`,
  `bigt-ai-bridge/.../AnchorWatcherService.java`.
- Lifecycle stage: L0 deployment / bridge anchor polling (outside this review's
  order and prediction scope).
- Observed: `getAnchors` gained a `confirmedOnly` option, the shared store
  interface gained a required `getConfirmedAnchorsByChainId`, and the bridge
  watcher sent the new flag. That changes how L0 serves anchors and was not
  needed by any order or prediction fix.
- Fix: the whole anchor change was split out and reverted from this change set
  (`layer0-server` and `bigt-ai-bridge` are back at `HEAD`; the shared store
  interface has no anchor addition). It must be proposed and approved as its
  own L0 change.
- Evidence: `git diff HEAD --name-only -- layer0-server` is empty,
  `git diff HEAD -- .../BlockStoreInterface.java` is empty, and
  `helper/check-layer-deps.sh` still reports OK.

### H19 — Order admission/reservation methods polluted the shared store interface

- Files: `bigt-ai-servercore/.../BlockStoreInterface.java`,
  new `bigt-ai-servercore/.../DurableAdmissionStore.java`,
  `l1-order-server/.../OrderPostgreSQLFullBlockStore.java`.
- Lifecycle stage: storage/layering (plan step 5).
- Observed: about 18 order-only publication-claim and funding-reservation
  methods (plus `ActionAdmissionClaim` and `releaseDurableReservations`) were
  added to `BlockStoreInterface`, with no-op defaults standing in for L0.
  `AGENTS.md` requires that interface to stay chain-agnostic; a no-op default
  is not proof that L0 behaves as before because every caller can still reach
  the method.
- Fix: the capability now lives in the optional
  `DurableAdmissionStore extends BlockStoreInterface`. Only
  `OrderPostgreSQLFullBlockStore` implements it, the table and column names are
  unchanged, and every caller detects it with
  `store instanceof DurableAdmissionStore`. Stores without the capability have
  no claim/reservation methods to call at all.
- Evidence: `BlockStoreInterface` is byte-for-byte identical to `HEAD`; the
  layer guard passes; all admission tests below run through the optional
  interface.

### H20 — Non-durable submissions took the new durable path and changed exception types

- Files: `bigt-ai-servercore/.../BlockService.java` (`batchBlock`),
  `bigt-ai-servercore/.../MempoolService.java`
  (`validateForAdmission`, `admitDurable`).
- Lifecycle stage: admission / publication ownership (plan step 1).
- Observed: the staged durable branch ran for every order-settlement store
  (including one that does not implement durable ownership), assumed a claim
  existing, aborted the batch transaction twice on a conflict, and wrapped a
  `ConflictPossibleException` as `BlockStoreException`, so callers saw a
  different error type.
- Fix: `batchBlock` uses the claim/reservation path only when the store is a
  `DurableAdmissionStore`. Otherwise it restores the historical
  `validateForAdmission` → `insertBatchBlock` sequence with no transaction,
  claims or reservations. The durable path aborts exactly once and rethrows
  runtime conflicts unchanged; checked store failures keep their type.
- Evidence: `BlockServiceSingleQueueTest.nonDurableStoreKeepsLegacyAdmissionAndPersist`,
  `legacyAdmissionRejectionDoesNotPersistTheRow` and
  `durableConflictKeepsItsExceptionTypeAndAbortsOnce`.

### H21 — Shared confirmation code applied the ORDER unwind rules to every store

- Files: `bigt-ai-servercore/.../ServiceBaseConfirmation.java` (veto branch,
  `unconfirm`, `unconfirmBlocksSorted`).
- Lifecycle stage: settlement / rollback / restart (plan step 4).
- Observed: the veto path checked `supportsDurableReservationOwnership()` after
  the method was moved, `unconfirm` called `invalidatePublishedActions`
  unconditionally, and every store's beacon unwind was wrapped in one database
  transaction. On L0 those were new store calls and a new transaction boundary.
- Fix: reservation release on veto, publication-claim invalidation and the
  single-transaction unwind are all gated on `DurableAdmissionStore`. L0 keeps
  its historical per-block confirm/unconfirm calls with no claim writes.
- Evidence: `SettlementVetoConfirmationTest.nonDurableUnwindDoesNotOpenATransaction`
  (no begin/commit/abort) and
  `durableUnwindIsAtomicAndInvalidatesItsClaims` (begin, invalidate, commit,
  no abort).

## Findings fixed in the fifth review pass

### N1 — Rejected transactions were revalidated on L0 resubmission

- Files: `bigt-ai-servercore/.../MempoolService.java` (`checkAndAdd` both
  variants, `claimSeen`/`acceptSeen`/`abandonSeen`).
- Lifecycle step: admission / duplicate retry (plan step 1).
- Observed: the new dedup ordering put the transaction id into an in-flight set
  and recorded it as seen only after validation. That ran on every store,
  including L0. A rejected L0 transaction was therefore validated again on
  resubmission and threw again, where `HEAD` had already recorded the id and
  returned `false`. L0 reaches this through `BlockBatchService`.
- Fix: the ordering is selected from store capability. A store that is not a
  `DurableAdmissionStore` (L0 and other chains) uses the historical
  `isDuplicateResubmission` path unchanged; only the durable path uses
  `claimSeen`.
- Evidence: `MempoolDedupTest.rejectedL0ResubmissionReturnsTheHistoricalResult`
  submits a value-invalid transaction twice and asserts the second submission is
  a silent duplicate with nothing queued. All durable admission tests still pass.

### N2 — The process outpoint map used durable fail-closed semantics on L0

- Files: `bigt-ai-servercore/.../MempoolService.java` (`finishCheckAndAdd`).
- Lifecycle step: admission / double-spend bookkeeping (plan step 1).
- Observed: recording an outpoint changed from overwrite (`put`) to
  `putIfAbsent` for every store. On L0 this only differs when two submissions
  race, but it is still an L0 behaviour change.
- Fix: `finishCheckAndAdd` takes a `durableOwnership` flag. The durable path
  keeps the fail-closed `putIfAbsent`; non-durable stores keep the historical
  `put`.
- Evidence: `MempoolDedupTest.nonDurableOutpointMapOverwritesLikeHead` proves
  the second transaction overwrites the same outpoint owner; the durable
  reservation tests are unchanged.

### N3 — A test convenience changed L0 reward code

- Files: `bigt-ai-servercore/.../ServiceVerifyReward.java`,
  `l1-order-server/src/test/.../OrderBeaconRestartDbTest.java`.
- Lifecycle step: reward verification / reorg unwind (outside order and
  prediction but touched by the fourth pass).
- Observed: `prewarmWorkerStores.clear()` was wrapped in a
  `try/catch (UnsupportedOperationException)` only because the new restart test
  passed an immutable `List.of()`.
- Fix: the production file is back at `HEAD`; the test now passes a mutable
  `new ArrayList<>()`. L0 reward code has no test-driven edit.
- Evidence: `git diff HEAD -- .../ServiceVerifyReward.java` is empty;
  `OrderBeaconRestartDbTest` passes with the mutable worker list.

### N4 — The BIG order escrow was subtracted from fees without an activation gate

- Files: `bigt-ai-servercore/.../BlockSaveService.java` (`declaredBigOffer`).
- Lifecycle step: order settlement / historical replay / fee accounting (plan
  steps 2 and 5).
- Observed: an `OrderOpen` BIG escrow was subtracted from fee revenue on every
  order chain at every height. Replaying a pre-activation block changed its
  stored `fee` value (informational, never read back, but inconsistent with the
  pass's other activation gates).
- Fix: the `OrderOpen` escrow split only applies when hardening is active at the
  next settlement height, using the same rule as the prediction fee split.
  Pre-activation replay keeps the historical whole-burn fee.
- Evidence: `BlockFeeAccountingTest.preActivationOrderOfferKeepsTheHistorical
  FeeResult` and `bigOrderOfferIsEscrowNotFee`.

### N5 — The atomic unwind did not explicitly restore auto-commit

- Files: `bigt-ai-servercore/.../ServiceBaseConfirmation.java`
  (`unconfirmBlocksSorted`).
- Lifecycle step: settlement / rollback (plan step 4).
- Observed: the single-transaction ORDER unwind relied on commit/abort to reset
  the connection, with no explicit reset if finalization failed; other batch
  paths call `defaultDatabaseBatchWrite`.
- Fix: when this call started the batch, the `finally` aborts on failure and
  always calls `defaultDatabaseBatchWrite()` before returning.
- Evidence:
  `SettlementVetoConfirmationTest.durableUnwindIsAtomicAndInvalidatesItsClaims`
  and `durableUnwindAbortsOnPlainMissingDependencyAndResetsBatchMode` track the
  connection's auto-commit flag and assert it is true after both commit and
  abort. `nonDurableUnwindDoesNotOpenATransaction` still shows no begin, commit
  or abort on L0.

### N6 — A plain missing dependency could commit a half-finished durable unwind

- Files: `bigt-ai-servercore/.../ServiceBaseConfirmation.java` (`unconfirm`).
  Audited rollback paths:
  `l1-order-server/.../L1ContractExecutionConfirmation.java` (rethrows the plain
  exception), `l1-order-server/.../OrderMatchingConfirmation.java` (converts it
  to `L1RollbackDependencyException`) and `ServiceBaseOrder` lines 551/594
  (raised while regenerating the match, so converted by the order extension).
- Lifecycle step: settlement / rollback (plan step 4).
- Observed: `unconfirm` ignored every plain `MissingDependencyException`. Inside
  the new single-transaction ORDER unwind that would commit a partially restored
  order/prediction state when a rollback path threw the plain type.
- Fix: for a `DurableAdmissionStore`, the plain exception is rethrown so the
  enclosing unwind aborts; L0 and other stores keep the historical tolerance.
  The audited paths either already convert the failure or propagate it to this
  catch.
- Evidence:
  `SettlementVetoConfirmationTest.durableUnwindAbortsOnPlainMissingDependencyAndResetsBatchMode`
  asserts begin, abort, no commit and no claim invalidation;
  `unconfirmKeepsTheHistoricalL0ToleranceForPlainMissingDependencies` keeps the
  L0 behaviour.

### N7 — Nested-admission comment disagreed with the release code

- Files: `bigt-ai-servercore/.../MempoolService.java` (`checkAndAdd`).
- Lifecycle step: admission / rollback (plan step 1).
- Observed: the comment said a nested call leaves cleanup to the outer caller,
  but the code releases its own claim/reservations exactly in that case.
- Fix: comment corrected. The nested release is deliberate and idempotent; the
  outer transaction still aborts as the failure propagates.
- Evidence: `MempoolDedupTest.partiallyRejectedMicroBatchReleasesTheAccepted
  Prefix` (owned batch) and the unchanged durable admission suites; no behaviour
  change.

### N8 — Fee-rule activation is estimated from the local tip

- Files: `bigt-ai-servercore/.../BlockSaveService.java`
  (`hardenedPredictionFeeRule`), `bigt-ai-servercore/.../MempoolService.java`
  (`hardenedPredictionAdmission`).
- Lifecycle step: prediction admission / settlement / fee accounting (plan
  steps 3 and 5).
- Observed: both call sites decide whether the fee split is active from the
  local confirmed height (next chainlength), while the executor uses the
  confirming beacon's chainlength. Nodes that straddle activation can record a
  different `fee` value for the same event block.
- Accepted risk: the rollout pins the hardening height above the live tip, so
  no block is saved below activation and first settled above it. The `fee`
  value is informational and never read back, so a transient disagreement
  cannot affect consensus, balances or payouts. The admission and settlement
  boundary itself is proved by
  `BlockFeeAccountingTest.preActivationContractOfferKeepsTheHistoricalFeeResult`
  / `bigContractOfferIsCollateralNotFee` and
  `PredictionEventAuthenticationTest.aDeclaredBigOfferCannotAbsorbTheAttachedFee`.

#### N8 follow-up (2026-12-02) — the activation estimate is no longer reachable

D3 re-cut ORDER from genesis with hardening and the v3 money format at block 0.
`BlockFeeAccounting` and prediction admission therefore always take the
hardened split on ORDER; there is no “saved below activation, settled above”
window anymore. `OrderMatchL1ParamsTest` asserts both heights are 0 and active
at chainlength 0 and 1, and that a non-zero height is refused at startup.
Shared `bigt-ai-servercore` code still keeps the legacy branch for L0.

#### ORDER activation guard and dead branches (2026-12-02, updated)

- `OrderMatchL1Params.validateActivationHeights` is called by both ORDER
  constructors (`OrderMatchL1Params`, `OrderMatchL1TestParams`) and throws if
  hardening or money format is not 0.
- The hardening **activation height is no longer consulted** by the ORDER-only
  sites. Because the guard pins it at 0, `isHardeningActive(x)` is exactly
  `x >= 0`, so those sites use the invariant and the `!hardening` arms selected
  by a height are unreachable: `OrderOpenHandler`, `OrderCancelHandler`,
  `SecurityClaimHandler`, `OrderValidationSupport`,
  `PredictionContractEventHandler`, `PredictionContractEventCancelHandler`
  and `PredictionContractExecutor`.
- **Exception — `L1ContractExecutionConfirmation` keeps
  `isHardeningActive`.** `ContractL1ServerStart` also scans
  `l1.contract.confirmation`, and `ContractL1Params` never sets a height (it
  stays at `MAX`). Folding the gate there would switch on rollback
  compensation for every contract event on the **contract** chain, which is
  not part of the reset. Keeping the parameter gate is identical on ORDER
  (height 0) and preserves the contract chain. `grep isHardeningActive
  l1-order-server/src/main` is therefore one deliberate site.
- `PredictionContractExecutor` still threads an internal `hardening` boolean
  that is always `true` from the chain entry point. That parameter is the
  `PredictionEngineTest` seam that pins historical `merge`/`redeem`/dispute
  results; folding it is a separate, test-visible refactor, not dead-code
  removal. A negative beacon chainlength now defers
  (`MissingDependencyException`) instead of running the legacy engine.
- **Pre-v3 payloads are still accepted on ORDER.** The version-1 escrow/price
  derivation is selected by the payload version, not by an activation height,
  so it is reachable on the fresh chain (`OrderOpenInfo` still parses v1/v2).
  Removing it changes which orders are accepted — an open policy decision, not
  a dead branch.
- Evidence: `OrderMatchL1ParamsTest` (6), `SecurityHandlerTest` (7, including
  `aHardeningHeightDoesNotReopenTheLegacyClaimRules`), the rewritten
  `PredictionEventAuthenticationTest` cancellation case, and the full
  `l1-order-server` suite (191 tests, 8 skipped, 0 failures).


### Fifth-pass re-check of H5, H14, H16 and H17

- H5 (when a claim may be taken back): `reclaimStalePublishedAction` still
  requires invalidation evidence — a `DROPPED` claim or a recorded block with
  `solid < 0` / `chainlength < -1` — and a re-adopted confirmed block restores
  `PUBLISHED`. A merely unconfirmed block is never reclaimed.
- H14 (older unwind versus newer publication): `invalidatePublishedActions`
  still matches `blockhash` as well as `txhash`, and reorg recovery only deletes
  a claim whose recorded block is missing or invalidated. A live newer
  publication is preserved.
- H16 (fee split versus declared collateral): hardened `fillBurns` still
  requires a BIG burn to cover the declaration plus `FEE_DEFAULT`, credits at
  most the declaration and keeps the remainder as fee; the admission check uses
  the same split. The `OrderOpen` side is now activation-gated (N4).
- H17 (production unwind path): `OrderBeaconRestartDbTest` still drives
  `confirmBlocksSorted` / `unconfirmBlocksSorted` with the registered
  `OrderMatchingConfirmation`, forces a missing prediction event, and retries.
  The single-transaction unwind now also aborts on plain missing dependencies
  (N6) and resets the connection mode (N5).

## Findings fixed in the sixth review pass

### N9 — A DROPPED claim still waited out the publication lease

- Files: `bigt-ai-servercore/.../MempoolService.java` (`claimAction`),
  `bigt-ai-servercore/src/test/.../MempoolAdmissionClaimTest.java`.
- Lifecycle step: admission / rollback retry (plan step 1).
- Observed: `claimAction` passed `PUBLISHED_CLAIM_LEASE_MS` for both
  `PUBLISHED` and `DROPPED` rows. The store's `DROPPED` branch also requires
  `inserttime <= now - maxAgeMs`, so an action whose block had already been
  unconfirmed by a rollback was retryable only after 30 minutes. That
  contradicted H2/H5 ("retryable immediately") and the store-level tests (which
  used `maxAgeMs = 0` and therefore never exercised the production caller).
- Fix: `claimAction` uses `0L` for a `DROPPED` claim and keeps the lease only
  for a merely older `PUBLISHED` claim. Re-adopting a confirmed block still
  wins: `reclaimStalePublishedAction` restores it to `PUBLISHED` before
  considering a retake, so the zero age cannot take ownership back from a live
  re-confirmed publication.
- Evidence: `MempoolAdmissionClaimTest.aDroppedClaimIsRetakenImmediately` now
  verifies the production path calls
  `reclaimStalePublishedAction(..., 0L)` and never the lease value; the test
  fails without the fix because the mocked reclaim then reports "not taken".

### N10 — A vetoed block left its publication claim PUBLISHED

- Files: `bigt-ai-servercore/.../ServiceBaseConfirmation.java`
  (`confirmBlockTransactionWithType` veto branch),
  `bigt-ai-servercore/src/test/.../SettlementVetoConfirmationTest.java`.
- Lifecycle step: settlement / pre-confirm veto / retry (plan steps 1 and 4).
- Observed: the veto branch marked the block `solid = -1` and released durable
  reservations, but never invalidated its publication claim. The claim stayed
  `PUBLISHED` and could only be reclaimed after the publication lease, even
  though a vetoed block can never confirm. The sender's action therefore
  remained blocked for up to 30 minutes after a deterministic veto.
- Fix: the durable veto branch also calls
  `DurableAdmissionStore.invalidatePublishedActions(block)`, marking the claim
  `DROPPED` in the same step as the reservation release. With N9 the retry is
  then immediate. L0 and non-durable stores still take the unchanged branch.
- Evidence:
  `SettlementVetoConfirmationTest.aDurablePreConfirmVetoInvalidatesItsPublicationClaim`
  asserts both `releaseDurableReservations` and
  `invalidatePublishedActions` are called for a durable store; the test fails
  without the new call. The existing
  `aPreConfirmVetoRemovesTheBlockFromThePersistedSet` still shows the
  non-durable branch only amends the settlement set.

### Sixth-pass re-verification of the earlier areas

- **L0 unchanged, with one exception (corrected):** every new branch in
  `BlockSaveService`, `BlockService`,
  `MempoolService`, `ServiceBaseConfirmation` and `ServiceBaseOrder` is gated
  by `store instanceof DurableAdmissionStore`, `orderSettlementChain()` or the
  hardening height. `BlockStoreService.addNonChain` still defaults
  `manageTransaction=true`; the six-argument overload is only used by
  `saveOwnedBatchBlock`. `accumulateBlockFees`/`declaredBigOffer` return the
  historical result when the chain is not an order chain or hardening is not
  active. `ServiceBaseOrder.assertPayoutConservation` keeps the upper-bound
  predicate unless `orderSettlementChain() && hardenedPayout`.
  `MempoolService.verifyPredictionFeeSplit` returns before any work for L0.
  The exception is `MempoolService.submitTransactions`: its staging/rollback is
  NOT gated, so it now runs on L0 too. The behaviour change is benign — a
  partially rejected payload no longer leaves the accepted prefix queued — but
  "L0 unchanged" was too strong. (Review finding L3,
  `l0-mempool-payment-consensus-review.md`.)
- **Order admission and ownership (H1–H6, H12–H14, N1, N2, N7):**
  `submitTransaction`, `submitTransactions`, `batchBlock`, `claimAction`,
  `saveOwnedBatchBlock` and `reSubmitUnsealed` were re-traced. A claim is only
  released when this admission newly acquired it or owns the enclosing
  transaction; a reservation is released only when newly claimed, except for
  the recovery path that deliberately keeps its earlier owner. A nested
  `checkAndAdd` still aborts through the outer transaction and releases only
  its own in-memory guards. The `FOR UPDATE` publication assert remains before
  `markActionPublished`.
- **Order accounting:** `OrderValidationSupport.legacyVersionOneEscrow` is used
  by both `checkFullOrderOpen` and `connectOrder` (M3). `OrderMath.buyFill`
  still emits `debit = cost + improvement`, `OrderFill` refunds the completed
  BUY residual and clamps SELL expectations, and the payout map remains a
  `TreeMap<ByteBuffer, ...>`. Cancel authorization still has one shared verdict
  and a missing target/owner throws `MissingDependencyException`.
- **Prediction lifecycle:** `beaconChainlength()` is still the single
  pre-confirm/execution selector; `reconcileIdentityAliases` still canonicalises
  votes, staked voters and weights; `fillBurns` still keeps the BIG fee out of
  collateral and refuses a declaration that cannot fund the fee;
  `authenticate` still derives the payout script from the verified key and
  leaves unauthenticated events unspent; legacy branches below activation are
  unchanged. `requireDistinctCommittee` remains a create-boundary rule (the
  handler and `applyEvent`); it is intentionally not applied to historical
  markets at settlement, so a pre-activation market is not made unserviceable.
- **Settlement, rollback and restart:** only a `DurableAdmissionStore` gets the
  one-transaction `unconfirmBlocksSorted`; auto-commit is explicitly restored;
  a plain `MissingDependencyException` aborts instead of committing a partial
  unwind. The order/prediction rollback extensions keep converting or
  propagating as before. `OrderBeaconRestartDbTest` still drives the production
  beacon path.
- **Storage and schema:** `actionadmission` and its `blockhash` column are
  created through `getCreateTablesSQL2` **and** `updateDatabse()` with
  `IF NOT EXISTS`; `spendpendingtxhash` is added with `ALTER TABLE ... ADD
  COLUMN IF NOT EXISTS`; the drop list includes `actionadmission`; table and
  column names are unchanged and no `PREDICTION` store domain exists.

## Earlier findings (still fixed)

### H1 — A publication claim could be reported as acquired with no row

- File: `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java`,
  `claimActionAdmission` (was lines 188–209).
- Lifecycle step: admission / publication ownership (plan step 1).
- Observed: `INSERT ... ON CONFLICT (txhash) DO NOTHING` followed by a `SELECT`
  that found no row returned `new ActionAdmissionClaim(owner, true, now)`. A
  concurrent `releaseActionAdmission`/`resetActionAdmission` can delete the row
  between the two statements, so the caller was told it newly owned a claim that
  did not exist.
- Consequence: the durable caller reserved inputs and inserted a batch row, then
  `saveOwnedBatchBlock` failed `assertActionAdmissionOwner`; the micro caller
  enqueued the transaction, `publisherOwns` returned false and
  `batchTransactionGroup` returned 0 **without requeueing** the already-drained
  transaction. A successful claim therefore did not imply durable ownership at
  the point value was reserved/published.
- Fix: retry the insert/select pair until the persisted row is observed, and
  throw `BlockStoreException` if it cannot be established. A successful
  `newlyAcquired` claim now always corresponds to a row.

### H2 — A PUBLISHED claim permanently blocked retries after a restart

- Files: `bigt-ai-servercore/.../MempoolService.java` (`checkAndAdd` both
  variants), `bigt-ai-servercore/.../BlockService.java` (`batchBlock` durable
  claim), `OrderPostgreSQLFullBlockStore.reclaimStalePublishedAction`.
- Lifecycle step: admission / restart retry (plan step 1).
- Observed: `markActionPublished` left `owner = 'PUBLISHED'` forever. Nothing
  retired it when the writing block was dropped (a reorg, or a crash before the
  confirmation sweep). Because `collectBlock` records no transaction status for
  inputless transactions, an orphaned `ORDER_CANCEL` /
  `CONTRACTEVENT_CANCEL` has no `DROPPED` marker and is also excluded from
  `reMempool`/`reconcileInvalidatedBlock`. After a restart `seenTxIds` is empty,
  so the client retry reached `claimActionAdmission`, got `PUBLISHED`, and was
  refused forever — the resting order could not be cancelled again.
- Fix: `actionadmission` records the publishing `blockhash` and publication
  time. An unconfirmation marks the claim `DROPPED`, so an orphaned action
  (including an inputless cancellation with no transaction-status row) is
  retryable immediately. A PUBLISHED claim is otherwise retaken only when its
  recorded block carries authoritative invalidation evidence (see H5), never
  merely because it is unconfirmed. Both admission paths call this through
  `MempoolService.claimAction`, which reports a successful retake as newly
  acquired so the durable caller inserts its own queue row (an inherited row
  has no queue entry). A live confirmed action is never re-admitted.

### M1 — A durable queue row for an already-published action was retained forever

- File: `bigt-ai-servercore/.../BlockSaveService.java`, `batchBlocks`.
- Lifecycle step: settlement / restart (plan step 4).
- Observed: a crash between `saveOwnedBatchBlock` (which marks PUBLISHED and
  commits the block) and `deleteBatchBlock` leaves the source row. On the next
  run the owner is `PUBLISHED`, so `publisherOwns(action, "DURABLE")` is false
  and the row is added to `retainSourceRows` on every pass: it is never
  published (it already was) and never deleted.
- Fix: `alreadyPublished` recognises a row whose transactions are PUBLISHED with
  a confirmed writing block and drops the queue row. A PUBLISHED row whose block
  is not yet confirmed is retried through `claimAction`, which republishes it
  after the lease instead of retaining it indefinitely.

### L1 — `resetStore` left publication claims behind

- File: `OrderPostgreSQLFullBlockStore.getDropTablesSQL`.
- Lifecycle step: storage (plan step 5).
- Fix: `actionadmission` is dropped with the other ORDER tables, so a reset store
  cannot start with stale `PUBLISHED` claims. The additive `blockhash` column is
  added with `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` in both
  `getCreateTablesSQL2` and `updateDatabse`, matching the additive-column rule.

## Reviewed and found sound

- Durable input reservation: `claimTransactionOutputSpendPending` is a single
  conditional `UPDATE` (unspent and unreserved-or-same-tx), executed on the same
  connection as the batch row inside `beginDatabaseBatchWrite`; only the ORDER
  store implements it. A store that is not a `DurableAdmissionStore` (L0 and
  other chains) keeps its old path.
- Cross-queue exclusivity: MICRO and DURABLE claims come from one table; a
  DURABLE submission refuses a live MICRO claim (60 s takeover only), a MICRO
  submission refuses DURABLE/PUBLISHED, and `saveOwnedBatchBlock` re-asserts the
  owner (`SELECT ... FOR UPDATE`) in the publication transaction before
  `markActionPublished`.
- Order accounting: on an order-settlement chain at/above hardening
  `assertPayoutConservation` requires per-token equality between payouts and
  escrowed-minus-remaining; below activation and on L0 it keeps the historical
  upper bound. `OrderMath.buyFill` splits the
  buyer debit into execution cost plus rounded difference (no lost unit); `OrderFill` refunds the
  residual escrow on buy completion and clamps sell expectations; payout
  ordering is a `TreeMap<ByteBuffer, ...>`, so the payout hash is deterministic.
- Cancel authorization: one verdict (`OrderCancelAuthorization`) is shared by
  the matcher and the pre-confirm; a missing target/owner throws
  `MissingDependencyException` instead of returning "unauthorized"; the hardened
  form verifies the committed payload, not `dataSignature`.
- Prediction gating: hardening and payout rules key on the beacon
  `max(embedded, stored)` chainlength, identical to `ServiceVerifyReward`, so
  pre-confirm and execution select the same rules; below activation the legacy
  branches are preserved byte-for-byte.
- Prediction identity: `authenticate` derives the payout script from the
  verified signing key and canonicalises the beneficiary; committee resolution,
  staked propose/challenge/vote and slash destinations use case-insensitive
  identity matching; `requireDistinctCommittee`/`requireDistinctOutcomes` reject
  duplicate spellings/ids at hardened create and validation, so one key cannot
  satisfy two seats.
- Prediction value: burns are recomputed from UTXOs, not the action JSON;
  hardened settlement requires a BIG burn to cover the declared collateral
  plus `FEE_DEFAULT`, credits at most the declaration, and never refunds the
  fee as collateral; failed but authenticated actions refund their net burns;
  unauthenticated events are left unspent.
- Prediction rollback: the result (`beacon:contract`), predecessor spend and
  event confirmations are written in one DB transaction; rollback restores the
  predecessor only when this beacon spent it and clears the result/chainlength;
  a missing event/cancel/target blocks the unwind
  (`L1RollbackDependencyException`) instead of leaving a partial restore.
- Storage/layering: prediction executor lookup is exact-classname
  (`ContractExecutorRegistry.getExact`); registry writes are idempotent; the
  ORDER admission capability is an optional `DurableAdmissionStore` detected by
  `instanceof`, so L0 has no claim/reservation methods and no no-op defaults;
  `helper/check-layer-deps.sh` passes.

## Acceptance criteria status

| Step | Status | Evidence |
|---|---|---|
| 1. Admission/ownership | Verified, including PostgreSQL | `MempoolAdmissionClaimTest` (5), `MempoolDedupTest` (10, including the L0 dedup and outpoint-overwrite regressions), `BlockServiceSingleQueueTest` (8, including the non-durable legacy path and conflict type), `BlockSaveServiceBatchShapeTest` (7). `ActionAdmissionDbTest` (12, including a double `updateDatabse()` rerun) ran against PostgreSQL with 0 failures and 0 skipped. |
| 2. Order accounting | Verified, including PostgreSQL | `OrderValidationSupportTest` (10), `OrderMatchingConfirmationTest` (2), `OrderPayoutConservationTest` (8). `OrderMoneyDbTest` (6) and `OrderBeaconRestartDbTest` (7) ran with 0 failures and 0 skipped. |
| 3. Prediction lifecycle | Verified, including PostgreSQL | `PredictionEngineTest` (32), `PredictionEventAuthenticationTest` (31). `PredictionCancelDbTest` (4) ran with 0 failures and 0 skipped. |
| 4. Settlement/rollback/restart | Verified, including PostgreSQL | `PredictionRollbackTest` (4); `SettlementVetoConfirmationTest` (7, including L0 no-transaction, ORDER atomic unwind, plain-dependency abort, auto-commit reset and the veto claim invalidation); `OrderBeaconRestartDbTest` (7) performs confirm → restart → failed unwind → retry → reconfirm on the production beacon path. |
| 5. Storage/layer bounds | Verified | `OrderStoreSchemaTest` (3); `mvn -q -DskipTests package`; `helper/check-layer-deps.sh` OK. |
| 6. Fifth-pass regressions (N1–N8) | Verified | `BlockFeeAccountingTest` (6, including the pre-activation order escrow case); `MempoolDedupTest` (10); `SettlementVetoConfirmationTest` (7). `ServiceVerifyReward` and `BlockStoreInterface` are byte-identical to `HEAD`. |
| 7. Sixth-pass regressions (N9–N10) | Verified | `MempoolAdmissionClaimTest` (5, including the zero-age `DROPPED` retake); `SettlementVetoConfirmationTest` (7, including the durable veto claim invalidation). Both tests fail without their production change. |

## Verification record

Run with Temurin JDK 25 (the project's `maven.compiler.release` is 25) and
local PostgreSQL on `localhost:5432` (`root`/`test1234`).

- `mvn -q -DskipTests package` — pass after the sixth-pass edits.
- `mvn -B -pl l1-order-server -am test` — pass: `bigt-ai-core` 466 tests
  (8 skipped by environment assumptions), `bigt-ai-servercore` 324 tests
  (0 skipped), `bigt-ai-bridge` 9 tests, `l1-order-server` 144 tests
  (0 failures, 0 skipped). The PostgreSQL suites actually run:
  `ActionAdmissionDbTest` (12), `OrderBeaconRestartDbTest` (7),
  `PredictionCancelDbTest` (4), `OrderMoneyDbTest` (6),
  `OrderStoreSchemaTest` (3) and `SecuritySnapshotStoreDbTest` (1).
  Sixth-pass targeted run:
  `mvn -B -pl bigt-ai-servercore -am -Dtest=MempoolAdmissionClaimTest,SettlementVetoConfirmationTest -Dsurefire.failIfNoSpecifiedTests=false test`
  — 12 tests, 0 failures, 0 skipped (5 + 7).
- `mvn -B verify` — pass for the full 13-module reactor. `layer0-server`
  ran its scoping/reward/store suites (246 tests, 42 skipped by environment
  assumptions) and the integration set (48 ITs, 0 skipped); the L1 modules
  reran the PostgreSQL suites listed above. No L0 test failure or new skip was
  introduced.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- L0 source: `git diff HEAD --name-only -- layer0-server bigt-ai-bridge` is
  empty.
- Shared store interface: `git diff HEAD -- .../BlockStoreInterface.java` is
  empty; the durable capability lives in `DurableAdmissionStore`.
  `git diff HEAD -- .../ServiceVerifyReward.java` is also empty.

## Residual risks / coverage gaps

- The L0 anchor `confirmedOnly` change is not part of this change set. It was
  split out because it alters L0 deployment; it needs a separate, explicitly
  approved change and its own backward-compatibility test.
- Concurrent submission of one funded transaction through both queues is argued
  from the single table/outpoint owner checks and the `FOR UPDATE` publication
  assert plus the two-connection outpoint test, not from a live end-to-end
  two-process test.
- A legacy PUBLISHED claim with a null block hash is reconciled from the
  transaction-status row, an output row, or (for inputless cancels) a bounded
  scan of action blocks verified by deserializing the candidate. The scan is a
  one-time upgrade cost for those rows; if no block contains the transaction,
  the claim remains conservatively refused.
- A block that is unconfirmed by a reorg is marked `DROPPED` immediately. A
  retry may publish a replacement before the old block is re-adopted; the
  re-adoption restore only prevents a further takeover at that point. The twin
  blocks share the transaction, so only one can confirm, but an inputless
  cancel could appear in two candidate blocks until fork choice settles. This
  remains the conservative fork-choice residual. N9 deliberately favours retry
  latency here (a `DROPPED` claim no longer waits the lease); a block that is
  re-confirmed is still restored to `PUBLISHED` before any retake is decided.
- A pre-confirm veto now invalidates the publication claim immediately (N10).
  The veto itself is deterministic and marks the block `solid = -1`, so the
  claim is never re-adopted unless that block later re-enters the confirmed
  chain; the store's restore step handles that case.
- Fee accounting for a prediction event is computed when the event block is
  saved, before its settlement beacon height exists. It uses the next confirmed
  chainlength as the activation estimate; a block saved below activation but
  first settled above it can therefore differ from the executor's split until
  the hardened activation is pinned above the live tip as the rollout rule
  requires.
- Duplicate outcome token ids / duplicate committee spellings are rejected for
  markets whose create or execution is at/above the activation height. A market
  created with duplicate ids below activation was already unable to initialize
  (negative vault stock), so no historical market becomes newly unserviceable.
