# L0 consensus review — 2026-12-19

This record follows a read-only review of `ccc575fde` (branch `main`). It
**reopens V3 and S1** from the 2026-12-18 record and adds findings that are in
neither the 12-17 nor the 12-18 record.

Method: code reading only, split by area (fork choice/reorg, Casper finality,
stake/slashing, block validation, sync/p2p, params/anchor/bridge). **Nothing
was built, run or changed, and no finding has been reproduced.** Every fix
below therefore starts with a failing test.

Status column: **re-read** = the cited code was checked a second time against
the claim; **reported** = rests on one area review only.

## Decisions (pending — none approved yet)

1. **Running chain:** is `f4dca89aa` or later deployed on a multi-node L0 with
   a bridge-active node and a non-zero `Coin.FEE_DEFAULT`? If so, item 2
   triggers on the first peg-in and goes before everything else.
2. **Rule changes:** Phase B changes block acceptance from genesis. Approve
   per item, and decide whether they ship with a new genesis.
3. **Bridge exemption (item 2):** vault script in the genesis parameters
   (recommended), or drop the exemption and make peg-in/release pay the fee
   (contradicts approved decision 3 of the 12-18 record).
4. **Leak curve (item 9):** is the per-epoch quadratic factor intended? If
   yes, item 9 reduces to the 4x frequency mismatch on 8-slot epochs.

## Critical

### 1. A confirmed token issuance can be replayed and minted again

- **Cause:** for an index-0 issuance `hasConflictDependencyChainlength` returns
  `NoConflict` whenever `checkChainlength` is true, which is the live mode
  (`ServiceBaseConfirmation.java:1692-1694`). The only `false` callers are
  dead or API-only. `SettlementReferences.validateDeclared` checks conflicts
  inside the declared set and on spent outpoints only, skips coinbase
  transactions (`:130`) and returns true when no outpoint is claimed
  (`:145-147`). `ServiceVerifyReward.java:782-788` is an intra-set check.
- **Domain tokens:** `DOMAINISSUANCE` returns `ConflictWithConfirmed`, but
  `hasConflictDependency` tests `re > ConflictWithConfirmed` in the live mode
  (`:1657-1658`), so it is not a conflict either.
- **Signature:** the multisig covers only `tx.getHash()`
  (`ServiceBaseCheck.java:3286-3291`); tx 0 is an input-less coinbase, so the
  same signed issuance is valid in any block.
- **No other guard:** `checkFullTokenSolidity` has no "already issued" rule;
  `confirmToken` (`ServiceBaseConfirmation.java:2637-2658`) does not check for
  duplicates; `tokens` is keyed by `blockhash`; `checkTokenUnique`
  (`ServiceBaseCheck.java:3950`) is called only from
  `TokenCreationService.createToken`.
- **Scenario:** anyone copies a confirmed issuance into a new `TOKEN_CREATION`
  block with their own fee transaction. The next beacon confirms it and the
  full amount is minted again, repeatably. For index > 0 an honest proposer
  excludes the replay through the node-local `tokens.spent` row; a malicious
  proposer can include it and verifiers do not check.
- **Status:** re-read for index 0. Not checked: a duplicate-transaction-hash
  guard elsewhere. A two-beacon test must confirm it first.
- **Fix (rule change):** ancestry-scoped uniqueness of (tokenid, tokenindex)
  and (domain, name, index) in `validateDeclared` or the confirm path, not the
  node-local `tokens.confirmed` flag; bind the issuance to its block or reject
  an already-confirmed coinbase transaction hash.

### 2. Bridge blocks are valid only on the node that created them (regression, V3 `f4dca89aa`)

- **Cause:** the CROSSTANGLE fee exemption calls `isVaultSpend` →
  `store.isVaultOutput` (`ServiceBaseCheck.java:520`, `:4094`;
  `DatabaseFullBlockStore.java:3213`), which reads the `vault` table. On L0 the
  only writer is `BridgeService.processPegIn:328`, on the node that served the
  HTTP request (`DispatcherController.java:117`). It is never derived from
  chain data.
- **Peg-in and release cannot pay a fee:** both are exactly 1:1
  (`BridgeService.java:254`, `:287`, `:504-506`).
- **Scenario:** with `FEE_DEFAULT > 0`, peers reject every peg-in and release
  with `NoFeeException` (`ServiceBaseCheck.java:619`,
  `BlockStoreService.java:1962`), while the bridge node keeps them and can
  reference them from its own beacon. The mesh splits or stalls on the first
  peg-in.
- **Why tests pass:** `saveBlockPermissive` saves CROSSTANGLE with
  `batch=true` (`BlockSaveService.java:262`, item 15); `BridgeServiceTest` is
  single-node; `CrosstangleFeeExemptionTest` mocks the store.
- **Side effect:** `isVaultOutput` ignores the transaction hash; on the bridge
  node output 0 of every transaction in the source or peg-in block counts.
- **Status:** re-read.
- **Fix (rule change):** make the exemption a pure function of block +
  referenced UTXOs using a vault script in the genesis parameters next to
  `ANCHOR_CHAIN_PUBKEYS` (peg-in: `PegInInfo` tx, 1-in/1-out paying the vault
  script; release: every input's previous output carries the vault script),
  plus a minimum amount. Drop the `vault` table from validation.
- **First test:** two stores; peg-in on A, deliver the block to B, assert the
  same verdict. Repeat for the release.

### 3. A churn-deferred STAKE becomes active immediately (regression, S1 finish `1a8d45406`)

- **Cause:** `recordStakeConfirmation` writes a `stakeact` fact from the fold
  before the transition is applied (`StakeService.java:1015-1029`;
  `PosTransitionService.java:109` runs before `:133`). The fold derives the
  epoch from the STAKE's own parent (`AncestryFold.java:291-292`,
  `StakeService.stakeRecordFromBlock:664`), and the replay keeps the base
  activation or adds the delay to that parent-derived epoch
  (`AncestryChurnReplay.java:84-101`).
- **Scenario:** a STAKE with a genesis or old beacon parent gets a small
  activation epoch. When apply defers it for churn
  (`PosTransitionService.java:960-968`) no row exists, so
  `recordStakeActivation` (`StakeService.java:955-957`) never overwrites the
  fact, and `addLedgerStakeCandidates` accepts any fact `>= 0`
  (`DatabaseFullBlockStore.java:4193-4199`). Churn cap and activation delay
  are bypassed. The fact is rewritten at the deferred apply, so the same
  `(epoch, anchor)` read changes over time.
- **No guard:** the K4 parent check has no freshness bound
  (`ServiceBaseCheck.java:2322`).
- **Limit:** only while the chain is under 4096 beacons (item 8).
- **Status:** re-read.
- **Fix (rule change):** derive the fact from the confirming beacon's epoch
  with the same churn accounting as apply; write none for a deferred STAKE.
  Align the replay's seed count and churn usage with apply
  (`AncestryFold.java:311-312` vs `PosTransitionService.java:851-903`).

### 4. Range sync rejects honest pages (regression, R4 `3ddc73f01`)

- **Cause:** `SELECT_BLOCKS_CHAINLENGTH_SQL` returns every block in the height
  window (`DatabaseFullBlockStoreBase.java:138-141`), but the page check fails
  any page containing a non-beacon block (`SyncBlockService.java:2097-2126`),
  and the failure becomes `IOException` (`:2066-2070`).
- **Scenario:** a fresh node's first page always contains genesis
  (`BLOCKTYPE_INITIAL`), so it retries the same range forever. Any later range
  with a transfer, stake, exit, slashing or sibling block fails the same way.
- **Spec note:** the R4 spec in the 12-18 record mandates beacon-only pages;
  the spec is wrong against the server contract.
  `SyncRangePageValidationTest` uses synthetic beacon-only pages.
- **Status:** re-read. P2P by-hash sync may mask it for small gaps.
- **Fix (local):** validate only the beacon subsequence (range and links) and
  tolerate other blocks. Test with a real `blocksFromChainLength` page.

## High

| # | Finding | Where | Fix type | Status |
|---|---|---|---|---|
| 5 | Decompressed-size cap is checked after full inflation; a gzip bomb still exhausts memory (regression, R4 `ccc575fde`) | `OkHttp3Util.java:152-185`, `:233-246` | local | re-read |
| 6 | P2P caches attestation bytes before parsing, pools rejected blocks as orphans, and relays objects whether or not they were accepted; caches are count-bounded only | `P2PRelayService.java:614`, `P2PNode.java:642-673` | local | re-read |
| 7 | SX-4 incomplete: far-future slack is 10 epochs but history is pruned 8 epochs behind the validator's own newest target, so one in-bound vote wipes its slashing history | `CasperService.java:3024`, `SlashingService.java:247-264` | local | re-read |
| 8 | `AncestryFold.walk` throws past 4096 beacons and the caller swallows it; the S1 writer goes silent on a mature chain | `AncestryFold.java:151`, `:203-205`, `StakeService.java:1030` | local, changes consensus-visible results | re-read |
| 9 | Inactivity leak applies a cumulative-shaped quadratic factor every epoch, 4x as often with 8-slot epochs; reported arithmetic leaves ~9% of a bond after 8 leak epochs | `InactivityLeakMath.java:31-56`, `CasperService.java:3400-3446` | rule | constants re-read, arithmetic reported |
| 10 | Honest online validators are counted as leak non-voters when their one assigned slot misses the chain-epoch window or the boundary embed | `ValidatorDutyService.java:626-630`, `CasperService.java:5847-5861` | rule | reported |
| 11 | A re-stake that apply rejects still gets an activation fact: a listed validator with an unguarded bond that no slash binds to | `StakeService.java:740-743`, `AncestryFold.java:340-349` | rule | reported |
| 12 | SLASHING validity ignores applicability; apply no-ops without a local row and still marks the evidence applied | `ServiceBaseCheck.java:950-1048`, `StakeService.java:3424` | rule | reported |
| 13 | Withdrawal tranche size is computed from the node-local stake table | `StakeService.java:5126-5134` | rule | reported, not fully traced |
| 14 | A block with one valid `LayerAnchor` is fee-exempt as a whole and anchors are replayable (stateless `validateAnchor`); dormant while `ANCHOR_CHAIN_PUBKEYS` is empty | `ServiceBaseCheck.java:520`, `AnchorService.java:230-287` | rule | re-read |
| 15 | `saveBlockPermissive` marks CROSSTANGLE blocks validated without the generic UTXO/fee/sigop/bond-guard pass, contradicting its "fail-closed" comment | `BlockSaveService.java:262`, `BlockStoreService.java:2023` | local | re-read |
| 16 | A 1000-chainlength window holding more than 2000 blocks can never be fetched; no step halving | `DatabaseFullBlockStoreBase.java:1018-1055` | local | server cap re-read; client step and density reported |

Fix directions:

- **5:** enforce the cap inside the inflate loop, abort at `max + 1`.
- **6:** validate before `remember` and before relay; relay only accepted
  objects; byte budgets for orphans, recent caches and outboxes; per-type size
  cap for attestations; evict `seenVotes`; peer misbehaviour score.
- **7:** prune against the node's own finalized/chain epoch; keep history for
  at least slack + inclusion window.
- **8:** derive incrementally from a finalized checkpoint; throw
  `TransientCheckException` instead of swallowing.
- **9:** per-epoch increment proportional to delay, scaled by
  `slotsPerEpoch / 32`.
- **10:** assign the attestation slot per chain epoch, or count any authentic
  vote embedded in the window.
- **11:** fail validation for a STAKE whose key has a live exiting/slashed
  generation, or write no `stakeconf`/`stakeact`; delete facts with the row.
- **12:** check applicability at validation against the confirming beacon's
  ancestry; write the branch `posslash` record without a local row.
- **13:** compute the cap from the anchor-derived active set at that epoch.
- **14:** exempt only a block whose sole transaction is the anchor with no
  inputs and outputs; replay rejection belongs with the M anchor-key item.
- **15:** `batch=false`; ships with item 2.
- **16:** halve the step on this error, or truncate at a chainlength boundary
  and return a continuation.

## Medium

- **Token rules** (`ServiceBaseCheck.java`):
  - `signnumber = 0` lets anyone reissue (`:3301`; only `< 0` is rejected at
    `:3428`). Rule change: require `>= 1`.
  - Amount mismatch (`:3063-3072`) and empty name (`:3411-3414`) are rejected
    only when `throwExceptions` is true. Rule change: return FailState.
  - A store error during reissue validation is swallowed (`:3233-3236`) and
    becomes a permanent fail verdict; fail-open when the previous token has
    `signnumber == 0`. Local: propagate as retryable.
- **Fork choice** (`BlockStoreService.java`, `GhostService.java`):
  - Reconcile does not evict chain caches on `ChainLockLostException`
    (`:2833-2837`). Local.
  - The justified-descent veto runs only when local GHOST agrees
    (`:2152-2163`, `:2281-2289`). Consensus-adjacent; needs confirmation.
  - Reconcile repairs checkpoints only at the next pass (`:2812-2825` vs
    connect `:2435-2444`). Local.
  - Reconcile discovery follows only the highest-hash child
    (`:2876-2898`). Local.
  - `pos.forkOrderLengthLead` and the attestation lookback are per-node JVM
    properties feeding `decideAdoptBranch`. Move to `NetworkParameters`.
  - `descendsFromFinalizedAnchor` is permissive when the finalized block is
    not stored (`GhostService.java:1140-1141`); callers defer today.
- **Finality:** surround refusal can leave honest validators abstaining after
  a justified-checkpoint regression (`ValidatorDutyService.java:312-322`,
  `:804-815`); plausible, not traced. Decide first whether fork choice may
  leave a justified checkpoint's subtree.
- **Duties and endpoints:**
  - Proposal slashing protection is fail-open on a failed read or write
    (`ValidatorDutyService.java:202-259`). Local.
  - `activateValidator` writes validator state on one node
    (`DispatcherController.java:391-399`, `StakeService.java:4100-4110`).
    Remove, as was done for `processWithdrawal`.
- **Slashing:** proposal-slash evidence falls back to a node-local snapshot
  (`StakeService.java:2691-2695`). Rule: defer or reject.
- **Sync and gossip:**
  - `callTimeout` equals the read timeout (`OkHttp3Util.java:~369`), so slow
    honest pages fail on every retry.
  - Attestation dedup is keyed on raw JSON bytes
    (`P2PHashCodec.java:16-18`); `submitAttestation` has none.
- **Bridge:**
  - `saveAnchor` is first-writer-wins per `(chainId, l1Height)` at SAVE time
    (`DatabaseFullBlockStore.java:3040`); extends the M anchor-key item.
  - `processReceivedAnchor` reads only tx 0 with non-canonical fallback
    (`AnchorService.java:489-510`) while `checkFull` uses `parseCanonical`.
  - `L0AnchorHandler.confirm` swallows non-`BlockStoreException` errors
    (`:194`).
  - Unconfirmed: `processPegOut` → `saveBlockPermissive` may commit inside the
    beacon-confirm transaction when `bridge.requireFinality=false`
    (`helper/fulltest/remote.sh:582`).
- **Params:** `NetworkParameters.MAX_DEFAULT_BLOCK_SIZE` is a mutable
  `public static int`; `Coin.FEE_DEFAULT` comes from the per-node system
  property `bigtangle.fee.default`.

## Checked, nothing critical

- **Finality:** 2/3 arithmetic, vote dedupe, source justification, signature
  domain binding, slashing evidence authenticity.
- **Fork choice:** R1 (`9e00ef64e`, `1e3dedaf5`), R2 (`82de76cf3`) and R3
  (`b99eaaaab`) landed correctly; no path crosses finality; `decideAdoptBranch`
  is antisymmetric on identical inputs.
- **Election/RANDAO:** seed and snapshot are chain-derived; a censoring
  proposer cannot manufacture withholding evidence.
- **Stake:** proof of possession, EXIT chain binding, no double or early
  release, no full-value withdrawal of a slashed bond.
- **Validation:** L0 CROSSTANGLE conservation, negative outputs, beacon mint,
  fee double-pay by re-reference.
- **Dismissed:** an anchor replay does not throw at confirm (the duplicate
  insert is ignored), so there is no beacon-connect DoS.

Not reviewed in depth: `GossipProtocol`, `PeerManager`, `MempoolService`
(partly), `GenesisValidatorSeeds`, the script interpreter beyond `CHECKSIG`.

## Status of earlier items

| ID | Status | Notes |
|---|---|---|
| V1 | implemented; production keys pending | `ANCHOR_CHAIN_PUBKEYS` empty, `ANCHOR_SIGNERS_REQUIRED = 1`. Item 14 becomes live when keys land. |
| V2 | open | Re-confirmed: `Transaction.getHash` omits memo, `dataSignature`, PQ bundles. |
| V3 | **reopened** | Item 2 (node-local exemption), item 14 (whole-block anchor exemption). |
| S1 | **reopened** | Writer landed in `1a8d45406` but is wrong (item 3) and dead on long chains (item 8). |
| R1 | done | `1e3dedaf5`. |
| R3 | done | `b99eaaaab`. |
| R4 | partial; two regressions | `309724d6f`, `3ddc73f01` (item 4), `ccc575fde` (item 5). Open: median/quorum target, peer penalty, watchdog replacement, ancestor-link check, unvalidated fetch paths (`requestBlocks`, `requestBlock`, `requestNonChainBlocks`, empty-candidate path), spec tests. |
| M | partial | `cedd6a10c` done. Open: anchor record key, `EVER_FINALIZED_MAX_STEPS = 4096`, funding-walk bound, in-memory quarantine. |
| C3, S4 | open | Two-store tests. |
| F5, F6 | open (rule) | Unchanged. |
| SX-5 | deferred | Nothing worse found. |

## Order of work

One commit per item, failing test first. Gate: `mvn -q -DskipTests package`,
`mvn -B verify`, `helper/check-layer-deps.sh`, then the 5-node
`helper/fulltest/run-tests.sh` and `fault-drill-5.sh`.

**Phase A — local, no rule change**

1. Item 4: sync page validation.
2. Item 5: cap inside the inflate loop.
3. Item 16 and the range-page timeout.
4. Item 7: slashing-history prune.
5. Item 6: P2P validate-before-relay and byte budgets.
6. Proposal guard fail-closed; remove `activateValidator`.
7. Reissue store error retryable; evict caches on lock loss; checkpoint repair
   after the reconcile commit.

**Phase B — rule changes, each needs explicit confirmation**

1. Item 1 plus the three token rules (two-beacon replay test first).
2. Items 2, 14 and 15 together (two-store peg-in and release test first).
3. Items 3, 8, 11, 12, 13 and the snapshot fallback as one stake-derivation
   series.
4. Items 9 and 10: leak rate and participation.
5. Veto consistency; fork-choice properties into `NetworkParameters`.

**Phase C — remaining open items** from the 12-18 record, in its order.

## Acceptance

- Each Critical/High item has a test that fails at `ccc575fde` and passes
  after its fix; items 2, 3, 12 and 13 use two stores.
- The 5-node harness includes a cold-start node syncing from genesis (item 4)
  and, once item 2 lands, a peg-in and release with a non-zero fee.
- No Phase B item is implemented before its decision above is recorded here.
