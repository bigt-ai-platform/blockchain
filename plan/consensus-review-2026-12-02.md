# Consensus review — 2026-12-02 (D1–D7 follow-up)

Scope: the unreviewed `89931b61c` genesis-validator / deterministic-input commit
(D1–D7), the remaining L0 residuals from the 2026-12-01 review, and the ORDER
activation/dead-branch findings in `plan/order-prediction-review.md`.

Decisions carried in from the repository rules:

- L0 and ORDER are fresh-genesis chains; no legacy activation gate is required.
- Phase 1/2 changes below are review, tests and L1-only work. They do not change
  L0 deployment behaviour.
- **Decided 2026-12-02 by the operator:** K10 (slash same-epoch target
  equivocation) is implemented and ships with a new genesis. H11's
  missing-reveal penalty stays an accepted, documented risk (the bias cannot
  move the seed to a chosen value, and a missing reveal is indistinguishable
  from a censored attestation). The ORDER activation height is removed rather
  than left as a guard.

## Status

| ID | Finding | Status |
|---|---|---|
| F1 | Bootstrap window: `anchor == null` keeps the window open | **Reviewed — no defect.** `storedAncestryAnchor` returns the beacon itself when its reward parent is absent, so `anchor == null` is only the null-beacon case. A non-null beacon with an unreadable ancestry closes the window; a young chain with no boundary epoch legitimately stays open. Added explicit tests. |
| F2 | Fork choice: validator-majority current vs stake-majority candidate never settles | **Fixed.** A split where each branch holds a different one-dimensional majority now converges deterministically on the stake-majority branch. The material length lead is also restricted to a pass where neither branch has any majority. |
| F3 | Justification without the wall clock | **Reviewed — no wall-clock input remains** in justification/finality. The fail-closed same-epoch descent check defers on a read error and advancing epochs is unaffected. No new in-process 4–5 node liveness test was added; `PoSTest`, `SyncForkTest` and the servercore finality suites pass. |
| F4 | Genesis validator digest | Covered by `GenesisValidatorGenesisHashTest` (different lists → different genesis hashes; order independent; legacy alias). |
| F5 | Malformed SLH-DSA signature | **Verified.** A present-but-malformed SLH-DSA signature is rejected deterministically; a missing one is accepted. Test added. No production change needed. |
| F6 | K12 process-wide equivocation registries | **Fixed.** Registries are partitioned by store identity (catalog/schema for DB stores, instance for test stores). New two-store isolation test; `resetEquivocationState()` remains for global test reset. |
| F7 | ORDER activation heights | **Fixed.** Both prod and test ORDER parameters must have hardening and v3 money format at 0 or startup throws. Tests cover chainlength 0/1 and the refusal. |
| F8 | ORDER dead legacy branches | **Activation gate removed.** The hardening height is no longer consulted anywhere in `l1-order-server`: every site is the unconditional rule (`isHardeningActive(x)` ⇒ `x >= 0`). The prediction engine's internal mode parameter remains as a test seam, because its `false` arm pins historical settlement results in `PredictionEngineTest`; deleting it is a separate, test-visible refactor (see F11). |
| F9 | N8 fee activation estimate | **Resolved by D3.** Hardening binds from 0, so the fee rule is always active on ORDER; the old “saved below / settled above” window no longer exists. |
| F10 | H11 missing-reveal penalty | **Implemented — full slash + ejection.** A signed commitment followed by an attestation for that epoch with no matching reveal is a complete offence and routes through `BLOCKTYPE_SLASHING`. Detection markers are kept for operators. Operator-accepted risk: a client bug is a full bond loss. See F12. |
| F11 | K10 slash same-epoch target equivocation | **Implemented — fresh-genesis rule.** `SlashingService.isDoubleVote` form (b) is enabled; see F11 below. |

## F1 — bootstrap window

`ServiceBaseCheck.everFinalizedOnAncestry` has three outcomes:

1. `anchor == null` — only when the beacon object is null; there is no proposer
   to authenticate and the predicate reports the window open (the caller has
   already deferred on a missing reward parent).
2. anchor readable, no finality — open (bootstrap is legitimate).
3. anchor not readable, walk stops early, or the walk cap is hit — closed
   (`AncestryFinality.complete == false`).

Tests added in `BootstrapWindowPredicateTest`:

- `aBeaconWithNoStoredAncestryClosesTheWindow` — the reward parent and the
  beacon are both missing on a mature chain, so the walk cannot start.
- `anIncompleteAncestryWalkKeepsTheBootstrapWindowClosed` (existing) — a
  missing block in the middle of the ancestry.
- `anUnreadableEverFinalizedScanIsReportedAsIncomplete` (existing) — a read
  failure reports `complete = false`.

The null-block/peer-hint test remains the explicit control for case 1.

## F2 — fork-choice split convergence

`GhostService.decideAdoptHybrid` is now the single decision point. A review
follow-up (2026-12-02) found the first version still deadlocked: a longer
branch with **no** majority and a shorter branch with a one-dimensional
majority each kept its own tip, because "the current branch has a majority ⇒
keep" is not antisymmetric. The decision now uses the deterministic branch
order for that case in both directions.

| candidate | current | result |
|---|---|---|
| validator + stake | anything | adopt |
| anything | validator + stake | keep |
| stake only | validator only | **adopt** (split → stake branch) |
| validator only | stake only | keep |
| any one-dimensional majority, other side none | | deterministic fork order |
| both sides the same one-dimensional majority | | deterministic fork order |
| nothing / nothing | nothing | deterministic fork order |

Only two-dimensional consensus is adopted outright. The split resolves to the
stake branch. Every other combination follows the fork order **in both
directions**: "the branch with any majority keeps" is not antisymmetric, so a
longer unsupported branch and a shorter majority branch would each hold their
own tip forever (the review's finding). Since the order is a total order over
the two branches, both nodes pick the same winner. A one-dimensional majority
therefore gains nothing beyond the order it would have had in a tie.

The material length lead remains a fast path and now requires that neither
branch holds any majority; the fall-through produces the same outcome through
the order.

Evidence:

```bash
mvn -B -pl bigt-ai-servercore -am test \
  -Dtest='ForkChoiceHybridGateTest,ForkChoiceFinalityStillSafeTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
# 6 tests, 0 failures
```

`ForkChoiceHybridGateTest` now asserts the split outcome in both directions and
contains the full hybrid-decision table. `SyncForkTest` (9), `VoteDirectionReconcileTest`,
`ParallelBranchReconcileTest` and `PoSTest` were re-run as the L0 controls.

## F6 — K12 per-store equivocation state

`CasperService` used six JVM-static maps/sets. They are now one
`EquivocationState` per store key:

- DB stores: `catalog/schema` (stable across the new wrapper each
  `StoreService.getStore()` call creates);
- other stores: the store instance (test doubles, in-memory stores);
- null: one shared unknown-store partition.

`restoreState()` clears only the current store's partition. `pruneEquivocationState`
prunes only that partition. The durable `eq_` / `ceq_` rows were already
per-database and are unchanged.

Evidence:

```bash
mvn -B -pl bigt-ai-servercore -am test \
  -Dtest='TwoContextEquivocationIsolationTest,EquivocationExclusionTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
# 10 tests, 0 failures
```

`TwoContextEquivocationIsolationTest` proves a conflict in store A does not
condemn the same validator in store B, and that resetting one store leaves the
other intact. Existing `EquivocationExclusionTest` still covers durable marker
load, gossip-vs-chain evidence and the finality exclusion.

## F5 — post-quantum policy

`PQSignaturePolicyTest.aMalformedSlhSignatureIsRejectedDeterministically` adds
a valid ML-DSA-87 signature plus a 4-byte “SLH-DSA” entry. Both verification
passes return false; the present signature is never silently ignored. The
existing tests still prove that ML-DSA-only blocks verify and that the removed
activation property has no effect.

## F7/F8 — ORDER

`OrderMatchL1Params.validateActivationHeights` is called by both ORDER
constructors and refuses a non-zero hardening or money-format height. The tests
exercise chainlength 0 and 1 (active) and a deliberately mutated parameter
(refused).

The hardening **activation height** has been removed from `l1-order-server`.
Because the guard pins the height at 0, `isHardeningActive(x)` is exactly
`x >= 0` on every ORDER parameter object, so each site was replaced with that
invariant instead of the height lookup:

| File | Old condition | New condition |
|---|---|---|
| `OrderOpenHandler` | `params.isHardeningActive(chainlength) && tx.size() != 1` | `chainlength >= 0 && tx.size() != 1` |
| `OrderCancelHandler` | `params != null && params.isHardeningActive(chainlength)` | `params != null && chainlength >= 0` |
| `SecurityClaimHandler` | `withStore && base != null && isHardeningActive(chainlength)` | `withStore && base != null && chainlength >= 0` |
| `OrderValidationSupport.enforceSingleton` | `chainlength >= 0 && params != null && isHardeningActive` | `chainlength >= 0 && params != null` |
| `L1ContractExecutionConfirmation` | `params != null && isHardeningActive(beaconChainlength)` | **left as-is** — this class is also loaded by the contract chain (`ContractL1ServerStart` scans `l1.contract.confirmation`), whose `ContractL1Params` keeps the historical `MAX` height. Keeping the parameter gate confines the rollback-compensation change to ORDER, where the startup guard pins it to 0. |
| `PredictionContractEventHandler` / `…CancelHandler` | `boundary >= 0 && (params == null \|\| isHardeningActive(boundary))` | `boundary >= 0` |
| same, `checkPreConfirm` | `params == null \|\| !isHardeningActive(chainlength)` (defer) | `params == null \|\| chainlength < 0` (defer) |
| `PredictionContractExecutor` entry | `isHardeningActive(beaconChainlength)` | `beaconChainlength >= 0`, then `hardening = true` |

The negative-height case is preserved deliberately: it is the
"chainlength not authoritative yet" deferral, not a legacy rule. A negative
beacon chainlength in `executeContract` now throws
`MissingDependencyException` (defer the beacon) instead of silently running the
legacy engine.

`PredictionContractExecutor` still threads a `hardening` boolean through its
private settlement methods. That boolean is now always `true` from the chain
entry point, but it is also the seam `PredictionEngineTest` uses to pin the
historical result of `merge`, `redeem`, dispute and vote paths. Folding those
arms is a mechanical but test-visible change to money-path code; it is listed
as residual 3 rather than bundled with the height removal.

`grep -rn isHardeningActive l1-order-server/src/main` is now one site: the
contract-chain-shared `L1ContractExecutionConfirmation`, deliberately gated.
Every ORDER-only site uses the invariant.

N8: D3 puts hardening at 0, so `BlockFeeAccounting` and prediction admission
always take the hardened split on ORDER. The old activation-estimate residual
is closed by construction.

Two tests pinned the removed behaviour and were rewritten to assert the new
invariant rather than deleted:

- `SecurityHandlerTest.aHardeningHeightDoesNotReopenTheLegacyClaimRules` — a
  parameter object carrying a later height still yields the hardened verdict
  for the short-payout and denylisted-address defects.
- `PredictionEventAuthenticationTest.aPersistedCancellationConfirmedAtARealHeightAcquiresAuthority`
  — a cancellation confirmed at any real height is authoritative; only an
  unknown (negative) chainlength defers it.

## F11 — K10 slashing (new consensus rule)

`SlashingService.isDoubleVote` form (b) — same validator, same target epoch,
two different **non-zero** target checkpoints — is now slashable. The predicate
is the single source of truth: it is used by the receive path
(`CasperService.processVote`), by `ServiceBaseCheck` when it validates a
`BLOCKTYPE_SLASHING` block, and by `StakeService.applySlashingBlock` when it
applies one, so every node validates the same evidence.

Why it is safe now, when the 4-node prodsim once slashed all four honest
validators on form (b):

1. `ValidatorDutyService` abstains unless the target is the cached,
   chain-derived canonical checkpoint (`isCanonicalCheckpoint`), so no honest
   attestation carries a transient node-local target.
2. The signing guard (`sameEpochConflict` / `guardWouldRefuse`) refuses a
   second attestation in the same target epoch with a different target
   checkpoint or source epoch, so an honest key cannot produce the pair.

`noteVoteTarget` still runs before the slashing gate. A slashing block only
bites when it confirms; until then the validator must contribute to no
justification or finalization count.

Evidence:

```bash
mvn -B -pl bigt-ai-servercore test -Dtest='PosConsensusHardeningTest,EquivocationExclusionTest'
# 55 tests, 0 failures (the form (b) cases now assert slashable)
mvn -B -pl layer0-server -am test \
  -Dtest='PoSTest#testSameEpochTargetEquivocationIsSlashed+testSlashingBlockConsensus'
# 2 tests, 0 failures (same slot/head, different target checkpoint → bond confiscated)
```

**New genesis required.** A pre-reset chain already contains honest
same-epoch target pairs (the 2026-10-02 epoch-2528 race). Enabling form (b) on
that history would let a proposer include the old pair as evidence and slash
honest validators retroactively. The rule therefore applies only to a chain
re-cut from genesis; there is no activation height.


## F12 — H11 missing reveal: detection + full-slash penalty

### The offence (complete from two signatures)

`RandaoService.isWithholding(prev, cur)` is true when:

1. `prev` carries a **non-empty commitment** for the validator's next target
   epoch (`cur.targetEpoch == prev.targetEpoch + 1`), and
2. `cur` is the **same validator's** attestation for that epoch with the reveal
   absent, or present but not the commitment's preimage.

This needs no chain walk and no inclusion assumption: both attestations are
signed, so the pair proves the offence by itself. It is also censorship-safe —
a proposer that drops the reveal-bearing attestation leaves no signed
empty-reveal attestation to present as evidence, and an honest client always
writes the reveal (the secret is derived from the key material, so a key that
can sign can always reveal). A validator with no prior commitment (joined that
epoch, or a pre-H11 attestation) is never an offender.

### Penalty: full slash + ejection (operator decision, 2026-12-02)

The operator approved the full slash rather than a graded burn. The offence
routes through the existing `BLOCKTYPE_SLASHING` path, so it uses the proven
confiscate/eject, evidence-idempotency and reorg-revert machinery instead of a
new, container-less transition:

- `CasperService.processVote` runs `SlashingService.checkRandaoWithholding`
  after the double/surround checks and proposes one slashing block per pubkey;
- `ServiceBaseCheck` accepts a pair where either direction satisfies
  `isWithholding`, and `StakeService.applySlashingBlock` applies the same
  check, so every node validates identical evidence;
- the prior commitment must survive a restart, so the slashing-state record now
  persists the commit/reveal fields (append-only; 9-field legacy rows still
  parse).

`submitSlashing` already deduplicates proposal per pubkey, and the evidence
hash makes the apply idempotent.

**Operational risk, stated explicitly:** a client bug that publishes a
commitment and then omits the reveal is now a **full bond loss and ejection**
for every validator running that client. A graded burn would have limited that
blast radius; the full slash does not. The 4–5 node drill is therefore required
before deployment.

### Detection (also kept as an operator signal)

`RandaoService` still derives the deterministic withholder set while computing
the seed and persists one durable row per `(boundary epoch, validator)`:

```
randao/withheld_<10-digit boundaryEpoch>_<pubkey hex> = "empty" | "invalid"
```

This is diagnostic only (no consensus read); it is what makes a withholding
spree visible even when no node happened to hold both attestations. Ops
surface: `RandaoService.withheldAtBoundary(B, store)` and
`RandaoService.withholdingCount()`.

Evidence:

```bash
mvn -B -pl bigt-ai-servercore test -Dtest='RandaoWithholdingEvidenceTest'
# 8 tests, 0 failures: the exact offence predicate, detection through the
# slashing history, plus the six boundary-set cases (honest / empty / invalid /
# censored / no commitment / two-node determinism)
mvn -B -pl layer0-server -am test \
  -Dtest='PoSTest#testMissingRevealIsSlashed+testSameEpochTargetEquivocationIsSlashed+testSlashingBlockConsensus'
# 3 tests, 0 failures: the pair is slashed end-to-end through a consensus block
```

Retroactively safe: pre-H11 attestations carry no commitment, so the predicate
cannot fire on old history. It ships with the same fresh genesis as K10.

### Review follow-ups (2026-12-02)

An independent review of the working tree found and this pass fixed:

1. **Fork-choice deadlock (F2):** the length lead no longer bypasses a
   one-dimensional candidate, and the remaining cases use the deterministic
   branch order in both directions. `ForkChoiceHybridGateTest` asserts both
   directions explicitly, including the "current majority, candidate none"
   case that used to return `false`.
2. **Contract-chain leak (F7):** `L1ContractExecutionConfirmation` is loaded by
   `ContractL1ServerStart` (which scans `l1.contract.confirmation`), and
   `ContractL1Params` keeps `hardeningChainlength = MAX`. Folding the gate there
   would have switched on rollback compensation for the **contract** chain,
   which is not part of the reset. It keeps `isHardeningActive`; `ContractL1ParamsTest`
   pins the assumption. ORDER behaviour is unchanged (height 0).
3. **Docs vs rule:** the `RandaoService` marker javadoc now says explicitly that
   the rows are diagnostic and that the offence is enforced by `isWithholding`
   through `BLOCKTYPE_SLASHING`.
4. **Seed-cache replay cost:** the withholder replay is memoized per
   `(seed cache key, store identity)`, so a per-slot cache hit no longer re-reads
   every marker row.
5. **Store identity:** a failed catalog/schema read no longer falls back to the
   wrapper instance (a fresh wrapper per `getStore()` call would leak an
   `EQUIVOCATION_STATES` entry and lose the evidence); it uses one shared
   unknown-DB partition, memoized per store instance where the read succeeds.

### Second review pass (2026-12-02)

- `GhostService`: the material-lead comment and the `decideAdoptHybrid` javadoc
  now describe the actual behaviour. Every non-consensus case uses the
  deterministic branch order **when it is available**; when `preferCandidate`
  returns null (split at/below the last finalized checkpoint, or unreadable fork
  data) both sides keep their tip on purpose — pre-finality history is not
  reordered by order alone. That is a convergence delay, not the
  majority-keeps deadlock this pass fixed.
- `CasperService.storeKey`: a failed identity read returns the shared fallback
  for that call only and is **not cached**, so a transient failure cannot pin a
  long-lived store to the wrong partition. The next successful read caches the
  real key.
- `RandaoService` replay memo: non-database stores are keyed by identity
  (`IdentityHashMap`), not by `System.identityHashCode` in a string, so a hash
  collision cannot skip a diagnostic write.

## Verification

| Command | Result |
|---|---|
| `mvn -B -pl bigt-ai-servercore test -Dtest='PosConsensusHardeningTest,EquivocationExclusionTest'` | 55 tests, 0 failures |
| `mvn -B -pl l1-order-server test` | **191 tests, 0 failures, 8 skipped** |
| `mvn -B -pl layer0-server -am test -Dtest='PoSTest#testSameEpochTargetEquivocationIsSlashed+testSlashingBlockConsensus'` | 2 tests, 0 failures |
| `mvn -B -pl bigt-ai-servercore test` | **520 tests, 0 failures, 0 skipped** (F12 detection + the withholding offence predicate) |
| `mvn -B -o clean verify` | **BUILD SUCCESS** — core 477 (8 skipped), servercore 520, bridge 16, evm 27, layer0 206 + 92 IT (9/1 skipped), l1-order 191 (8 skipped), contract 6, payment 3, social 60; 0 failures/errors |
| `helper/check-layer-deps.sh` | `layer-dependency guard: OK` |
| `git diff --name-only -- layer0-server/src/main` | `DispatcherController.java` — the missing-reveal acceptance in `submitSlashingProof` (H11); no other L0 production file changed |
| `grep -r isHardeningActive l1-order-server/src/main` | one site: the contract-chain-shared `L1ContractExecutionConfirmation`, deliberately gated |

The first two full runs exposed two pre-existing time/health flakes, neither
caused by this change set:

- `BridgeServiceTest` failed once with `service is not ready`; it passes in
  isolation (20 run, 1 skipped) and in the final full run.
- `ValueRealLeakDigestDbTest` failed when its two `populate()` calls straddled a
  wall-clock second. The fixture now sets fixed block times on the stake and
  boundary blocks, so the two stores always start from the same chain. This is
  a test-only determinism fix; production code is unchanged.

The third flake is now fixed:
`ParallelBranchReconcileTest.lowerHashSameChainlengthSiblingIsRefused` failed
once at `expected a lower-hash sibling at cl 5` because the fixture built up to
32 siblings with the wall clock and no explicit time — two attempts could
produce the same block, so the "find a lower hash" loop could search the same
candidate forever. Each attempt now passes a distinct `timeOverride`, the loop
makes 64 attempts (2^-64 chance none sorts below the marker), and the assertion
reports how many blocks were built. Five consecutive runs are green.

One full run failed with `NoClassDefFoundError` for `SpentBlock`,
`BlockStoreException` and `BlockStoreInterface` inside two `l1-order-server`
test classes. That was a build-concurrency artifact — `bigt-ai-core` and
`bigt-ai-servercore` class files were rewritten (158 + 218 files) while those
test JVMs were loading them. A clean rebuild passed, and every subsequent run
has been clean. Do not edit the tree while `mvn verify` is running.

Verification note: run layer0 with `-am` (or after `mvn install`). A bare
`-pl layer0-server` resolves the **installed** `bigt-ai-servercore` jar, which
can predate the change under test and produce a false failure.

Not run in this pass: the 4–5 node Docker prodsim drill. The fork-choice change
must be exercised on the drill before deployment; the expected drill is “stop 2
of 5 → finality stalls with no fork; restart → all 5 converge and finality
resumes”.

## Residual risks / open findings

1. **K10 slashing is genesis-bound.** The rule itself is implemented, but it is
   only correct on a chain re-cut from genesis. A deploy that keeps existing
   history must not run this image. The slashing drill (duplicate key, then the
   bond is confiscated on every node) has not been run on a real mesh.
2. **H11 missing reveal** — **fixed** with the full slash (F12). Remaining
   risk is operational: a client that commits but fails to reveal loses the
   whole bond on every validator running it. The commit/reveal drill has not
   been run on a real mesh.
3. **Prediction engine mode seam** — `PredictionContractExecutor` still carries
   a `hardening` boolean, always `true` from the chain entry point. Its `false`
   arm pins historical settlement results in `PredictionEngineTest`; removing
   it is a separate refactor that must rewrite those expectations, not just
   delete the parameter.
4. **ORDER still accepts pre-v3 payloads.** The version-1 escrow/price
   derivation is selected by the PAYLOAD version, not by an activation height,
   so it remains reachable on the fresh ORDER chain (`OrderOpenInfo` still
   parses v1/v2). Removing it would change which orders are accepted, so it is
   left and recorded here as an open policy decision: should a fresh ORDER
   chain reject version < 3 outright?
5. **Fork-choice split** — the new stake-wins split is tested at the decision
   level and through the existing L0 fork tests, but still needs the coalition
   drill on a real mesh.
6. **Justification liveness** — no new 4–5 node in-process liveness test was
   added; the existing `PoSTest` and finality suites are the current evidence.

## Third pass — L0 and ORDER consensus review (2026-12-02 evening)

Two independent read-only reviews (L0 and ORDER) produced eleven findings; the
critical and high ones were re-verified in the code before any change. The
operator approved fixing all of them. L0 items are consensus/wire changes and
ship with the fresh genesis; every node must run the same image.

### ORDER (L1-only)

| ID | Finding | Fix |
|---|---|---|
| M-D | Every security action/claim block failed `checkFull`: an unconfirmed block has chainlength -1 and `SecurityActivation.isActive(-1)` is false. | `checkFull` runs only the stateless checks plus the chain allow-list (`SecurityActivation.isAllowed`); height and mutable-store rules bind at `checkPreConfirm`. |
| H-A | A BIG-collateral prediction event that burns less than its declaration plus the fee passed block validation (only the mempool checked it), threw inside settlement and aborted the whole beacon, stranding honest events' spent collateral. | `PredictionContractEventHandler.checkPreConfirm` applies the same predicate as the executor before inputs are spent; `collect` skips such an event (`UnderfundedCollateralException`) instead of aborting. |
| M-F | A prediction cancel was accepted at pre-confirm when its target event was missing locally, so UTXO sets diverged. | The target is a solidity dependency (`checkFull` returns MissingPredecessor, the ORDER-cancel pattern); pre-confirm raises MissingDependency instead of accepting. A target that never arrives keeps the cancel unsolid, so it cannot stall a beacon. |
| H-B | `getTokenID(id).get(0)` read an arbitrary row (no `ORDER BY`, conflicting issuances and reissues) for order pricing/decimals and prediction market config. | `CanonicalToken`: confirmed row with the lowest token index, else lowest index then block hash. EVM and contract-chain lookups are unchanged. |
| H-C | The security supply cap summed this node's confirmed unspent outputs at `checkFull` time. | Cumulative issuance along the immutable `prevblockhash` chain, capped at the smaller of the issuance's and the index-0 charter's authorized amount. Redemptions no longer free capacity (cap on issuance, not outstanding). |
| M-E | Nullifier and action-sequence uniqueness read flushed `confirmed` flags only, so two duplicates referenced by one beacon both confirmed. | `ServiceBaseConfirmation.isQueuedForConfirmation` (read-only, chain-agnostic, unused by L0) lets the security lookups count a block confirmed earlier in the same pass. |

### L0 (genesis-bound)

| ID | Finding | Fix |
|---|---|---|
| L0-1 | With more than 40 references, `selectOldest` kept the 40 with the oldest **local insertion time**, so nodes confirmed different subsets from one beacon. | Rank by DAG height then block hash; a missing evaluation defers. Height is block data (the height check is not enforced, so a creator can lower it — the same grindability as a hash order). |
| L0-3 | `transactionSignaturesValid` returned `true` when the input read threw. | Raises MissingDependency (retryable) instead. |
| L0-2 | Attestation signatures named no chain: a key validating on L0 and ORDER produced a cross-chain "double vote". | Validators sign `signingHash(params) = H("bigtai/attestation/v1" ‖ network id ‖ chain id ‖ messageHash)`; `getMessageHash()` stays the identity. The static Casper walks fail closed without a chain policy (`CasperService.useAttestationPolicy` for non-Spring callers). Bump the tag version on any future reset that keeps keys. |
| L0-4 | The beacon time window used the node's `pos.slotIntervalMs` / `pos.maxClockSkewMs`. | `NetworkParameters.getMaxSlotIntervalMs()` / `getBeaconClockSkewMs()` (12000 ms, today's production values); `SlotService` refuses a larger `pos.slotIntervalMs`. Faster test networks get a looser upper bound, but every node computes the same verdict. |
| L0-5 | The slashing-penalty denominator, the inactivity-leak basis/finality set and the epoch-reward cap read this node's mutable `slashed`/`exiting`/`confirmed` columns (the reward cap at the local tip). | All use `getActiveStakeDepositsOnAncestry` anchored on the block's own chain (slashing parent beacon, leak boundary beacon, reward beacon's previous reward). |

### Residual after this pass

- L0-1's height ordering is still chosen by the block creator (the height check
  in `checkFullBlockSolidity` is commented out). Enforcing it is a separate
  block-acceptance change.
- `transactionSignaturesValid` still skips an input whose UTXO is not known
  locally (solidity guarantees presence; changing it could stall beacons).
- `CasperService.attestationPolicy` is process-wide; two chains in one JVM share
  it (pre-existing K12-style limitation).
- The drills listed above (slashing, commit/reveal, fork-choice coalition) are
  still required before deployment, now on an image that also carries L0-1..5.
