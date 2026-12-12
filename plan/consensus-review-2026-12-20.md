# L0 consensus review — 2026-12-20

This record follows a read-only review of `9b13050c9` (branch `main`). It
audits the fix commits `ccc575fde..9b13050c9` that answered the 2026-12-19
record and adds findings that are in none of the earlier records.

**Result: not safe to cut.** Four of the fixes introduced a new Critical
problem (items 1–4) and one Critical was left open (item 5).

Method: code reading only, split by area (token/tx hash/validation,
stake/churn/slashing, Casper finality/leak, sync/p2p, fork choice/reorg/config,
params/anchor/bridge). **Nothing was built, run or changed, and no finding has
been reproduced.** Every fix below therefore starts with a failing test.

Status column: **re-read** = the cited code was checked a second time against
the claim; **reported** = rests on one area review only.

## Why the last round regressed

Each of the four regressions was covered only by a test of a pure helper or a
mock store, so the test passed while the real path was wrong:

| Fix | Test | What the test misses |
|---|---|---|
| `10002f282` | `LeakVoterWindowTest` | uses slot 9 for epoch 1 (a chain-position slot); real votes carry a wall-clock slot |
| `52e4bcb94` | `SlashingApplicabilityTest` | mock store, three cases; no duplicate-container, exiting or anchor case |
| `d871a6aff` | `SyncRangePageValidationTest` | no honest page with a sibling or out-of-window beacon |
| `62a7061ac` | `TokenInitialIssuanceUniquenessTest` | pure helper only; the two-beacon test was recorded as not written |
| `f21827db2` / `72cb132b4` | `HistoricalSeedWeightTest` | pure static function; never reads the stored key |

**Rule for this round:** every item gets a database-backed test that goes
through the real save → propose → confirm path (or the real sync/p2p entry
point), written first and seen to fail.

## Decisions (pending — none approved yet)

1. **Rule changes / running chain:** Phase B changes L0 block validity. Has L0
   already been cut on this image? If yes, Phase B needs a new genesis; if no,
   it goes in before the cut. Approve per item.
2. **Item 1, definition of "online":** (a) the embedding beacon's chainlength
   falls in the epoch window, or (b) the vote targets epoch e−1 or e on the
   canonical boundary. Recommended: (a) — the simpler chain fact, no extra
   canonical-boundary lookup.
3. **Bridge at the cut (items 20–24):** (a) ship with the bridge off (no vault
   scripts, no fee exemptions), or (b) first design signature collection, a
   multisig vault and the burn path. Recommended: (a). Option (b) also means a
   quorum below 5-of-5 and anchor keys separate from validator keys.
4. **Threat model for item 5:** it needs one dishonest proposer. If a single
   Byzantine validator is out of scope it drops to High.

## Critical

### 1. The inactivity leak treats every validator as offline

- **Origin:** regression from `10002f282` (12-19 High 10).
- **Cause:** `votersInEpochWindow` keeps a vote only if `att.getSlot()` lies
  in `[epoch*slotsPerEpoch, +slotsPerEpoch-1]` (`CasperService.java:5861-5870`),
  and the caller passes a chain epoch, `chainlength / slotsPerEpoch - 1`
  (`PosTransitionService.java:416`, `CasperService.java:3398-3399`). Honest
  votes carry a wall-clock slot: `att.setSlot(slot)` with
  `slot = slotService.getCurrentSlot()` (`ValidatorDutyService.java:544`,
  `:803`), counted from a fixed 2018 origin (`SlotService.java:304`). The two
  ranges never intersect on a re-cut chain.
- **Scenario:** once the delay passes the threshold (16 epochs at 8 slots per
  epoch) the voter set is empty and every validator in the basis is leaked,
  including honest online voters. Everyone drains at the same rate, so relative
  weights never change and 2/3 is never restored. The schedule from
  `4e3d7e4f7` leaves about 24% of a bond after 16 leak epochs.
- **Escape variant:** `verifyEmbeddedAttestations`
  (`ServiceBaseCheck.java:1666-1717`) has no lower bound on the slot and
  `AttestationData.authentic` only requires the slot to be the validator's
  assigned slot of `slot / slotsPerEpoch`. A validator can sign a vote at its
  assigned slot of the small chain epoch, have it embedded, and be the only
  one counted online.
- **Status:** re-read (window, caller, vote construction, embed check).
- **Fix (rule change):** decide "online" on the chain axis, per decision 2.
- **Test first:** database-backed leak test whose votes are built by the real
  `ValidatorDutyService` path (wall-clock slots); assert an online voter is
  not leaked and an offline one is.

### 2. A copied initial token issuance halts the chain

- **Origin:** regression from `62a7061ac` (12-19 Critical 1).
- **Cause:** verifiers now reject a replayed index-0 issuance
  (`ServiceBaseCheck.java:3151-3161`) and a beacon naming it is Invalid
  (`ServiceVerifyReward.java:727-731`). The proposer was not taught the rule:
  - the sweep filters on type, missing dependency and conflicts only, with no
    validity check (`ServiceBaseConfirmation.java:737-895`);
  - for index 0 the conflict test returns `NoConflict` in live mode
    (`ServiceBaseConfirmation.java:1692-1694`);
  - a FailState non-beacon block is still stored (`BlockStoreService.java:
    1976-1999`) and `rehabilitateInvalidBlocks` resets it to `solid=0`;
  - the 20-attempt budget `invalidRetryCounts` and `conflictParked` are
    instance fields (`ServiceBaseConfirmation.java:612`, `:619`) on a
    `ServiceBaseConnect` created per proposal (`SlotService.java:1456`), so the
    budget never accumulates.
- **Scenario:** anyone wraps tx0 of a confirmed index-0 issuance in a new
  block with their own fee transaction. Every honest proposer names it every
  slot, every node rejects the beacon, the head and the cutoff do not move.
- **Same class:** any stored block that fails deterministically without being
  a spent-input conflict (item 3 is one; item 16 may be another).
- **Status:** re-read (check, sweep, conflict arm, retry state, verifier
  rejection). Reported: the proposer does not self-validate before broadcast.
- **Fix (local hardening):** run the verifier's referenced-block check on each
  candidate in the sweep and drop failures; make the retry and parked state
  static or persisted.
- **Test first:** two-beacon database test — confirm an issuance, save the
  replay block, propose; assert the proposal does not name it and the chain
  advances.

### 3. Slashing validity reads the node's own stake table

- **Origin:** regression from `52e4bcb94` (12-19 High 12).
- **Cause:** `slashAppliesToActiveValidator` ignores its `anchor` argument,
  scans `store.getAllStakeDeposits()` and requires
  `activation <= targetEpoch && !isSlashed() && !isExiting()`
  (`ServiceBaseCheck.java:4023-4043`). A false result is a permanent FailState
  (`:1041-1055`); only `TransientCheckException` defers.
- **Scenarios:**
  - Two reporters build containers X1 and X2 for one offence (the reporter is
    embedded, so the hashes differ). X1 applies and sets the row slashed. Every
    beacon naming X2 is now Invalid, with the same re-offer loop as item 2. The
    designed "duplicate container is a deterministic no-op"
    (`StakeService.java:3335-3340`) is never reached.
  - After an EXIT is confirmed, `isExiting()` makes every later proof against
    that validator invalid: exit first, never be slashed.
  - Rows are global, not branch-keyed, and some applies swallow exceptions
    (`PosTransitionService.java:375-376`), so two nodes can disagree on the
    verdict.
  - With no target epoch the fallback is `getEpochForSlot` of a wall-clock
    slot, which makes the check trivially true.
- **Status:** rule re-read; halt duration and the divergence case reported.
- **Fix (rule change):** derive applicability from
  `getActiveStakeDepositsOnAncestry(targetEpoch, anchor)`; an already-slashed
  validator is a valid no-op at apply; an exiting validator stays slashable
  until its withdrawable epoch; "not derivable" is transient.
- **Test first:** database test with two containers for one offence in
  consecutive beacons, and one with EXIT confirmed before the container.

### 4. Range sync rejects honest pages

- **Origin:** regression from `d871a6aff` (R4 page rule).
- **Cause:** the server returns every block whose height lies between the min
  and max height of rows with chainlength in the window
  (`DatabaseFullBlockStoreBase.java:138-141`), with no filter on chainlength or
  canonicity. `isValidRangePage` requires every beacon in the page to have
  chainlength in `[start, end]` and `prevRewardHash` equal to the previous
  beacon in the page (`SyncBlockService.java:2213-2216`).
- **Scenarios:**
  - A sibling beacon shares a parent with the canonical one; whichever sorts
    second fails the link check.
  - A block confirmed by beacon `start` with height at or below beacon
    `start-1` pulls that beacon into the window; its chainlength is below
    `start`.
- **Consequence:** every honest peer returns the same page, each gets
  `recordFailure` and is quarantined after three; the next cycle starts from
  the same chainlength. The node cannot sync past it.
- **Status:** rule and SQL re-read. The precondition is stated by the code's
  own comments (`SyncBlockService.java:2053-2060`, `:2183-2185`) but was not
  observed at runtime — the first test settles it.
- **Fix (local hardening):** require a linked run of beacons covering the
  requested range among the page's beacons and ignore the rest (they are
  re-validated on connect).
- **Test first:** database-backed page from a store holding a sibling beacon
  and an older referenced block.

### 5. A replayed token reissue is accepted by verifiers

- **Origin:** open remainder of 12-19 Critical 1 (the fix covers index 0 only).
- **Cause:** for token index > 0 the spent check exists only in proposer
  conflict routines; `getTokenSpent` is read only in `ServiceBaseConfirmation`
  (`:1701`, `:1801`, `:1812`, `:2648`), never in `ServiceBaseCheck` or
  `ServiceVerifyReward`. `confirmToken(true)` overwrites the previous token's
  spender (`ServiceBaseConfirmation.java:2640-2644`).
- **Scenario:** reissue R (index 1, possibly `tokenstop=true`) is confirmed.
  A dishonest proposer wraps R's signed transaction in a new block R′ and names
  it. All verifiers accept; R's amount is minted again, bypassing `tokenstop`
  and the multisig. Honest proposers exclude R′ only through local state.
- **Status:** re-read (no verifier-side read, confirm overwrite). Reported:
  `SettlementReferences.validateDeclared` is TXOUT-only.
- **Fix (rule change):** FailState when
  `getTokenIssuingConfirmedBlock(tokenid, tokenindex)` is a different block,
  for every index; apply the same proposer filter as item 2.
- **Test first:** two-beacon database test naming R′ directly in a hand-built
  beacon.

## High

### Stake and finality

6. **Early activation through parent choice plus churn deferral** (12-19
   Critical 3 still incomplete; rule change; base step re-read, rest reported).
   The base activation is bucketed by the STAKE parent's epoch and a genesis
   parent gives 0 (`StakeService.java:669`); solidity has no parent-age bound.
   The guard at `StakeService.java:1030` compares two parent-derived values.
   If apply churn-defers the deposit, the fact 0 is still written and the
   reader exposes a ledger-only stake as active for all earlier epochs. Fix:
   derive the fact from the confirming beacon's epoch with apply's counting;
   never expose a fact for a queued transition.
7. **F6 never fires** (rule change; re-read). `stakeConfirmingChainlength`
   reads key `<stake>` (`StakeService.java:1169`); both production writers
   pass a beacon and write `<stake>:<beacon>` (`:1000`,
   `PosTransitionService.java:109`, `CasperService.java:5405`). So
   `chainEpochOfBlock` (`DatabaseFullBlockStore.java:4315-4320`) returns -1 and
   a re-staked seed still changes earlier epochs' weight. Fix: resolve the
   position from the branch-keyed rows on the anchor.
8. **Leak defers forever once finality is more than 4096 beacons behind**
   (rule change; reported). The scan hits `EVER_FINALIZED_MAX_STEPS`,
   `leakFinality` returns null and the caller writes `pending_<epoch>`
   (`CasperService.java:3825-3841`, `:3384-3397`). The mechanism that restores
   2/3 stops exactly when it is needed. Fix: carry the persisted finality
   state forward instead of rescanning.
9. **One failed duty-state read silences a validator until restart** (local;
   reported). `markDutyStateReliable()` is called only from
   `restoreDutyState()`, which runs only in `init()`
   (`ValidatorDutyService.java:170`, `:229`); failures at `:231`, `:282`,
   `:445` are permanent. Also `proposeBeaconBlock` still runs when
   `recordProposed` fails (`:640-641`). Fix: retry the restore on later ticks;
   abort the proposal when the record write fails.
10. **Slashing history is evictable and the prune has gaps** (local;
    reported). 4096 filler votes that differ only in source epoch push the
    real vote out (`SlashingService.java:283-298`). The 18-epoch cut is two
    epochs short of the embeddable range, is relative to the validator's own
    newest target, and runs before the surround check (`:264-281`). Fix: key
    history by (target epoch, target checkpoint); prune against the chain
    epoch with 20 epochs retained; check before pruning.

### Configuration that can fork

11. **`pos.forkOrderLengthLead` is still per-node** (rule change; re-read).
    `NetworkParameters.java:229` defaults from the JVM property; no production
    params class calls the setter and nothing commits or compares it. Feeds
    `GhostService.java:983`, `:1008`, `BlockStoreService.java:2280`, `:2715`.
    Fix: constant in `Layer0Params` and the ORDER params, property removed.
12. **`pos.singleProposer` and `pos.slotIntervalMs` have a tautological
    startup check** (local; re-read). `Layer0NetworkConfiguration.java:26-29`
    copies the node properties into the params, then `SlotService.java:197`
    compares the property with that copy. Fix: set both in the params class;
    the property may only confirm.
13. **`bigtangle.fee.default`** (`Coin.java:63`) is a JVM property that feeds
    fee validity (reported; `helper/prod/prod-order.sh:201` already warns).
    Same treatment as item 12.

### Sync and p2p

14. **An error reply from the preferred peer skips fallback and quarantine**
    (local; re-read). `OkHttp3Util.java:184`, `:226-229` throw
    `RuntimeException`; `fetchChainRangeWithFallback` catches only
    `IOException` and `ProtocolException` (`SyncBlockService.java:2160-2166`).
    One peer answering any error envelope stalls sync. Fix: catch per
    candidate and record a failure, **but still surface the dense-page error**
    — halving currently works only because of this bug.
15. **A page with no beacons counts as progress** (local; re-read).
    `SyncBlockService.java:2197-2199`, `:2153-2156`. Fix: require the beacons
    for the requested chainlengths (same change as item 4).
16. **Low adverts set the sync target** (local; function re-read).
    `supportedChainLength` (`SyncBlockService.java:2238-2265`): `[L, N]` with
    N > 2L returns L; two equal low adverts win over honest peers one block
    apart; two equal high adverts win too. Fix: never exclude downward on low
    adverts; verify a claimed head; exclude self and dedup by host.
17. **A window above 2000 rows cannot be synced at step 1** (local; partly
    re-read). The server throws past 2000 rows
    (`DatabaseFullBlockStoreBase.java:1048`); the client rethrows when
    `step == 1` (`SyncBlockService.java:2027`). The window is by height, so
    cheap blocks at one height band can block a chainlength for every future
    syncing node. Fix: cursor paging inside a chainlength.
18. **Attestations with a garbage signature are cached and relayed** (local;
    relay site re-read). `processVote` is `void` and rejects by returning;
    `P2PRelayService.java:669-672` then caches and returns true. Dedup is on
    raw JSON bytes, so every byte variant is a new object. Fix: `processVote`
    returns accept/reject; dedup on the signed content.

### Token and transaction hash

19. **`dataSignature` is outside the transaction hash** (rule change;
    reported; V2 remainder). Merkle leaves are `tx.getHash()`
    (`Block.java:540-542`), so two nodes can hold same-hash token blocks with
    different signature bytes and different verdicts; the stored-bytes repair
    only replaces while `solid < 0`. Fix: commit `dataSignature` (witness-style
    root); locally, do not persist a FailState copy keyed only by hash.

### Bridge and anchor (all re-read unless marked)

20. **Anchor signing needs all five validator private keys on each L1
    poster.** `Layer0Params` fixes the signers as the five L0 validator keys
    with `ANCHOR_SIGNERS_REQUIRED = 5`; `AnchorService.postAnchor` signs only
    with keys in its local `anchor.priKeyHexList`. One offline key stops all
    anchors and there is no rotation without a new genesis.
21. **The vault is one key.** A single P2PKH script (`l0-operator-0`) serves
    all seven chains, and no L0 rule ties a vault spend to a confirmed burn.
22. **Peg-out is unreachable.** `postAnchor` passes `burn = null`; `setBurn`
    and `new AnchorBurn(` appear only in tests and the parser. The `vaultRef`
    namespace also differs between L0 (source UTXO) and L1 (vault output).
23. **Peg-in replay guard uses the wrong chain id.**
    `BridgeService.vaultExists` (line 353) queries L0's own chain id; records
    are saved under the L1 destination id. A re-submitted peg-in saves a second
    competing fee-free block before the insert fails.
24. **Two fee-free block shapes.** A copied anchor in a new sole-anchor block
    (rows are keyed by block hash, so copies coexist), and a 1-in/1-out payment
    of `BRIDGE_VAULT_MIN_AMOUNT = 1` to the vault script
    (`ServiceBaseCheck.isVaultSpend`).
25. **Nested batch inside beacon connect** (local; reported).
    `L0AnchorHandler.java:187-190` → `BridgeService.java:520` →
    `BlockSaveService.java:265` → `BlockStoreService.java:1917-1920` forces
    `manageTransaction=true` and commits mid-connect. Reachable when a
    finalized anchor block is re-referenced, or with
    `bridge.requireFinality=false` (the harness setting).
26. **The production parameters have never run on a mesh.** The harness uses
    `Layer0TestParams` with the legacy anchor fallback; nothing checks at
    startup that `bridge.vaultPubKeyHex` matches the genesis vault script.

## Medium (reported unless marked)

- A slash is skipped permanently on a node without the local row: the applied
  marker is written anyway (`StakeService.java:3433`, `:3934-3945`).
- `stakeact` is keyed by STAKE hash, not branch, and is rewritten
  unconditionally at apply (`StakeService.java:959`, `:1016`).
- Withdrawal residue from `3cf3f4f85`: candidates and stale-deposit
  reconciliation still read node-local rows (`StakeService.java:5135`,
  `:5197-5236`).
- `activateValidator` is still reachable on the order and payment servers and
  `helper/prod/add-validator.sh:665-686` still calls it.
- The slashing evidence snapshot still falls back to a node-local read
  (`StakeService.java:2704`).
- Active-set walk stops silently at 4096 beacons
  (`DatabaseFullBlockStore.java:3860-3886`).
- Null `domainNameBlockHash` or `amount` throws instead of failing
  (`ServiceBaseCheck.java:3257`, `:3094`); if `Token.parse` can yield null this
  is another item-2 halt.
- Name/domain uniqueness and the tokenid-owner signature are not enforced by
  verifiers (`ServiceBaseCheck.java:3326-3332`).
- Surround-vote refusal: after a reorg below a justified checkpoint a
  validator abstains until the new branch justifies at or above its old source
  (`ValidatorDutyService.java:345-346`).
- `adoptFinalizedAnchorLocked` sets `finalized = true` on justification-only
  evidence, with the quorum counted by requester URL
  (`CasperService.java:1387-1388`, `SyncBlockService.java:1071`).
- P2P: the orphan pool has no byte bound and a re-delivered block counts as
  rejected; the block cap is 16 MiB against a 20 MiB consensus maximum; the
  response cap is not coordinated with the page contract; the watchdog
  replacement queues behind the stuck worker.
- Legacy `GossipProtocol` TCP port: no connection cap or rate limit, a
  100,000-frame queue per peer, unauthenticated Kafka broker adverts (re-read).
- Anchor handler: any non-store failure retries forever with no quarantine
  (`L0AnchorHandler.java:192-200`).
- `Layer0ParamsCutInputsTest` checks five chains while the maps hold seven.

## Checked and dropped

- Anchor re-confirm cannot throw: the insert is `ON CONFLICT DO NOTHING`.
- A vault release whose input is not stored is deferred before the fee gate
  runs (`ServiceBaseCheck.java:492-496`), not failed.

## Fix audit (`ccc575fde..9b13050c9`)

| Commit | Verdict |
|---|---|
| `850b176f4` gzip fallback removal | correct |
| `0fa9d8058` token signature/amount | correct |
| `431965040` reconcile repair, retryable reissue read | correct |
| `8fca0d60e`, `15e61264f` anchor keyed by block hash | correct |
| `dd3b84a54` anchor fail-closed | correct for the symptom; no quarantine |
| `4e3d7e4f7` leak scaling | correct; about 76% of a bond drains in 128 slots past the threshold |
| `93c95a15a` genesis vault scripts | correct as a rule |
| `383933e95` V2 tx hash | correct for what it commits; item 19 remains |
| `3cf3f4f85` withdrawal cap | partial |
| `f09e8e557` re-stake generation | incomplete, latent (fold reader is off) |
| `4857520b5` dense-page halving | incomplete (item 17) |
| `3810cdc9a` relay only accepted | incomplete (item 18) |
| `1c3244ed4` duty fail-closed | incomplete (item 9) |
| `41b46e8fe` slashing prune | incomplete (item 10) |
| `77f639178`, `609a9f7cc`, `0fd18d1a7` activation fact | incomplete (item 6) |
| `f21827db2`, `72cb132b4` F6 | inert (item 7) |
| `40eaca9f6` fork-order lead | incomplete (item 11) |
| `ed64977c6` production signers and vault | values in place; items 20–21 |
| `62a7061ac` replay check | incomplete; causes item 2, item 5 open |
| `d871a6aff` sync target and page rule | wrong in part (items 4, 15, 16) |
| `10002f282` in-window voter | wrong (item 1) |
| `52e4bcb94` slashing applicability | wrong (item 3) |

## Plan

One commit per item, failing database-backed test first.

### Phase A — local hardening (no rule change)

1. Item 2: proposer runs the verifier's check; retry and parked state static
   or persisted.
2. Item 4, then items 14–17 together (item 14 must keep the dense-page error
   visible).
3. Items 18, 9, 10.
4. Item 12 (and item 13 if approved as constants).
5. Item 25 and item 23.

### Phase B — rule changes (decision 1; one image for all nodes)

Items 1, 3, 5, 6, 7, 8, 11, 19, and a uniqueness rule for the fee-free shapes
in item 24.

### Phase C — bridge (decision 3)

Either disable for the cut, or design items 20–22 first.

### Gate after each phase

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
helper/fulltest/run-tests.sh      # 5-node
helper/fulltest/fault-drill-5.sh
```

Add one long-chain test that crosses 4096 beacons: the harness stops at about
160, so `MAX_ANCESTRY_WALK`, `EVER_FINALIZED_MAX_STEPS` and
`FORK_POINT_MAX_STEPS` are never exercised.

## Not covered

- Wallet, multisig and `l1-order-server` signing against the V2 hash;
  `UtilGeneseBlock` genesis hash under V2.
- `RandaoService`, election snapshot readers, `GenesisValidatorSeeds`.
- The script interpreter beyond `CHECKSIG`.
- `PegOutRetryService`, `PegInWatcherService`.
- Whether a re-referenced STAKE, EXIT or anchor block has its handler applied
  twice.
- The pending-leak drain bound.

## Implementation status — 2026-12-20

Every item that can be implemented in this repository is implemented on
`main`, each with a test that was seen to fail before the fix (database-backed
where the item touches real store/fold paths).

| Item | Commit | Evidence |
|---|---|---|
| 1 leak online-ness | `c036f90a4` | `ValueRealLeakExitTest` (real wall-clock votes), `LeakVoterWindowTest` |
| 2 proposer verifier check | `aa9c305f6` | `ProducerSweepSkipsVerifierRejectedBlockTest` |
| 3 slashing applicability | `db397e6ba` | `SlashingApplicabilityDbTest` (slashed/exiting at the tip) |
| 4/15 honest pages | `69c738eb3` | `SyncRangePageSiblingDbTest` (real `blocksFromChainLength` page) |
| 5 reissue replay | `92c982629` | `TokenReissueReplayDbTest` (real `tokens` row) |
| 6 activation fact | `b4acb3003`, `65d82882b`, `6741004e4` | `DeepChainActivationFactDbTest` (genesis parent, late confirm), `ChurnReplayEquivalenceDbTest` |
| 7 F6 branch key | `ccff6d4d5` | `ReStakeHistoricalWeightStoreDbTest` |
| 8 finality carry-forward | `3ffbf8a95` | `LeakFinalityCarryForwardDbTest` (4,200 beacons) |
| 9 duty-state retry | `209c1f8ef` | `DutyStateRetryTest` |
| 10 history key/prune | `9997d1ade` | `SlashingHistoryEvictionTest` |
| 11 fork-order lead | `5adbb7b29` | `ChainClockConfigurationTest` (property cannot change it) |
| 12 clock/election params | `0112f6349` | `ChainClockConfigurationTest`, L1 params tests |
| 13 fee parameter | `0112f6349` | SOCIAL=0 / others=1000 in the params tests |
| 14 peer error fallback | `bb30bc26f` | `SyncPeerRuntimeErrorFallbackTest` |
| 16 low adverts/self/dedup | `bb30bc26f` | `SyncTargetSelectionTest` |
| 17 dense window paging | `0753274f4` | `ChainlengthCursorPagingDbTest`, `SyncDenseChainlengthPagingTest` |
| 18 relay accepted only | `9e5561b64` | `P2PRelayVoteKeyTest`, `CasperFutureSlotVoteTest` |
| 19 witness signatures | `99b2be21a` | `TransactionWitnessCommitmentTest` |
| 23 peg-in chain id | `90cc3b1c8` | `PegInReplayGuardChainIdTest` |
| 24 fee-free shapes | `f2122215a` | `VaultSpendFeeExemptionTest`; anchor copies rejected in `L0AnchorHandler` |
| 25 nested batch | `90cc3b1c8` | `NestedBatchBlockSaveTest` |
| 26 vault/genesis startup | `85d515a9d` | `VaultGenesisScriptMatchTest` |

### Deliberate choices

- **Item 1** uses decision 2(a): "online" is the embedding beacon's
  chainlength in the epoch's casting window `[e*S+1, (e+1)*S]`, derived from
  the confirming beacon's ancestry.
- **Item 8** carries the previous epoch's persisted `fstate_` forward when the
  4096-beacon scan is truncated, instead of a new checkpoint state model; the
  row is boundary-keyed and deterministic.
- **Item 19** is a witness-style commitment: `getHash()` stays the signed
  message, `getWitnessHash()` adds `dataSignature`/`pqSignatureBundle`, and the
  block merkle root uses the witness hash. Unsigned transactions keep their old
  leaf, so the genesis coinbase is unchanged.
- **Item 24** makes a peg-in exempt only as a true 1:1 lock and rejects a
  copied anchor once the original is recorded.

### Still open (bridge protocol, decision 3)

Items 20–22 need a protocol decision, not a local fix:

- **20**: 5-of-5 anchor signers are genesis-fixed; one offline key stops anchors
  and rotation needs a new genesis. This is the approved cut configuration.
- **21/22**: a single-key vault has no L0 rule tying a spend to a confirmed L1
  burn, and `postAnchor` still passes `burn = null`, so peg-out is inert. Locked
  collateral cannot be released (fail-safe, no theft), but the bridge is
  one-way until a burn/collection design and a withdrawal path exist.

Item 26 closes the "production params never ran" gap that is testable here
(startup refuses a vault script that differs from genesis). The remaining
deployment step is unchanged: run the mesh on `Layer0Params` for the real
genesis and execute `run-tests.sh` + `fault-drill-5.sh` against it.

### Gate

`mvn -B verify -Dsurefire.excludes='**/benchmark/**'` passes on the final tree
(including `layer0-server` integration tests after a clean rebuild), and
`helper/check-layer-deps.sh` reports OK. The 5-node harness and fault drill are
run against the rebuilt image below.

5-node mesh on `layer0-server:review-2026-12-20a`:

- `run-tests.sh`: all tests passed.
- `fault-drill-5.sh`: passed — pre-outage cl=100 epoch=1; with 2/5 validators
  down the three live nodes advanced 105→107 with no rival finality; after
  restart finality resumed epoch 1→4 and all five agree on
  `53949f2f5f83bc3d…`.
