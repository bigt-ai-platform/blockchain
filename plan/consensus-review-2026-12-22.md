# L0 consensus review — 2026-12-22

This record follows a read-only review of `288be91fd` (branch `main`). It
audits the fix commits `a387f6692..288be91fd` that answered the 2026-12-21
record and adds findings that are in none of the earlier records.

**Result: not safe to cut.** Six Critical and seven High findings. Eight of
the 22 fix commits either introduced a new defect (items 1, 4, 8) or left the
original one reachable (items 2, 3, 7, 9, 10).

Method: code reading only, split by area (validation/sweep,
stake/slashing/exit, Casper finality/leak/RANDAO, sync/p2p, rewards/fees/fork
choice, anchor/bridge). **Nothing was built, run or changed, and no finding
has been reproduced.** Every fix below therefore starts with a failing test.

Status column: **re-read** = the cited code was checked a second time against
the claim; **reported** = rests on one area review only.

The 12-21 record states that L0 is still pre-cut on this image, so the rule
changes below can ship in the fresh genesis. Each still needs explicit
confirmation (`AGENTS.md`).

## Why the last round regressed

Same five classes as the previous rounds: (a) a validity verdict reads
node-local mutable state, (b) proposer and verifier disagree, (c) wall-clock
versus chain-epoch units, (d) the test covers a pure helper, a mock or a
hand-written row, (e) a swallowed error becomes a silent fallback or a
permanent verdict.

"Seen to fail before the fix" holds for the helpers below, but almost none of
the tests drives the real proposer and the real verifier:

| Fix | Test | What the test misses |
|---|---|---|
| `e2286ad45` | `AnchorCopyBranchTest` | static helper with hand-written `AnchorRecord`s; no copy with an older parent, no re-validation of the original |
| `81c7cbf55` | `ProducerSweepSkipsVerifierRejectedBlockTest` | overrides `checkReferencedBlockForSweep`, so the real predicate never runs |
| `d53ce7b3c` | `BeaconWitnessRejectedTest` | Mockito store; no mutated proposer signature |
| `c936e9402`, `07b26d303` | `LeakVoterWindowTest` | hand-built chain and votes; no vote with an unjustified source |
| `072219026`, `2ca962088` | `ExitNonceReplayDbTest` | helper with a hand-written row; no revert, no same-beacon duplicate |
| `8aeb22d20` | `StakeLifecycleRejectionTest`, `DomainIssuanceReplayDbTest` | pure helper / hand-set rows |
| `7b1178215`, `1dce8a1bf` | `SyncDenseChainlengthPagingTest`, `SyncTargetSelectionTest` | honest stub pager; one n=5 case; no hostile peer |
| `df38c33d2` | `OrderEscrowFeeSurplusTest` | mocked store; no v1 order, no beacon through connect |
| `54387a85f` | `TransactionSizeCapTest` | `transactionTooLarge` only; no executed-sigop test, no beacon with many votes |
| `7b4df811f` | `SingleProposerRotationTest` | static selector |
| `1dce8a1bf` (slash rows) | none | item 1 below has no test at all |
| `1b4d47633` | none | |

The recorded gates (`review-2026-12-21b` … `21h`) ran `Layer0TestParams` with
`bridge.requireFinality=false`, five honest validators and no adversarial
block, so they could not have caught any item below.

**Rule for this round (unchanged):** every item gets a database-backed test
that builds the block through the real proposer and passes it through the real
verifier (or the real sync/HTTP entry point), with an adversarial input,
written first and seen to fail.

## Decisions (pending — none approved yet)

1. **Bridge at the cut (still unanswered from 12-21 decision 4):** on or off,
   and the threat model for the single-key vault. If off, items 3, 25 and 30
   are dormant and move to Phase C.
2. **Item 2, beacon identity:** (a) byte-exact signature bundle only, or
   (b) also key the same-slot gate and attestations on the commitment instead
   of the block hash. Recommended: (a) now, (b) in the same genesis if time
   allows; (b) touches fork choice.
3. **Item 6, pre-confirm veto:** (a) evaluate the veto while building the
   accepted set, on proposer and verifier, or (b) keep the late veto but still
   consume the fee inputs. (a) keeps one predicate; (b) is smaller but leaves
   vetoed blocks confirmed.
4. **Item 9, v1 `OrderOpen`:** reject v1 on the re-cut ORDER chain, or keep v1
   and derive its escrow in `declaredBigEscrow`.
5. **Item 21, leak start:** should the inactivity leak wait for the first
   finalized epoch?
6. **Item 8, SlotData size:** exempt the SlotData transaction from the 1 MiB
   cap, or bound embedded attestations by bytes (and lower the 1024 count to a
   byte-derived number).
7. **Item 7, definition of "online" (refines 12-21 decision 3):** count a vote
   as online only if it would count in `votesForCheckpoint` (canonical target
   and canonical, justified source).

## Critical

### 1. Slashing evidence against a withdrawn validator halts confirmation

- **Origin:** regression from `1dce8a1bf` (12-21 item 21, slash rows).
- **Status:** re-read for verify, apply and rethrow. The ledger rebuild of the
  validator after its row is deleted is reported.
- **Cause:**
  - Verify passes: `slashAppliesToActiveValidator`
    (`ServiceBaseCheck.java:4208-4229`, called from 1117-1122) judges the
    offence position on the ancestry. A validator that exited and withdrew
    after the offence still reads as active there; with no local row,
    `addLedgerStakeCandidates` rebuilds it from the STAKE block and the
    activation fact (`stakeconf` / `stakeact` rows are never deleted).
  - Apply throws: `processWithdrawals` deletes the stake row
    (`StakeService.java:~5255`); `applySlashing` then finds
    `getStakeDeposit(pubkey) == null` and throws `TransientCheckException`
    (3463-3470).
  - The batch aborts: `PosTransitionService.java:1041-1044` rethrows the
    transient and `saveChainConnected` aborts (`BlockStoreService.java:1703-1707`).
- **Scenario:** a validator signs a same-slot double vote, keeps the second
  vote private, exits, waits out the delay, withdraws, then submits (or lets
  anyone submit) the SLASHING container. Every node has deleted the row, so no
  node can ever confirm a beacon referencing the container. No applied marker
  is committed, so re-wrapped containers of the same evidence stay valid.
- **Cost:** none; the bond is already withdrawn. There is no recency bound on
  evidence (`ServiceBaseCheck.java:1138-1142`).
- **Not traced:** whether the proposer sweep ever stops naming the container;
  the bodies of `branchBondAmount` and `isExitedOnAncestry` for a released
  bond.
- **Fix:** at verify, "this bond generation is already released on this
  ancestry" is a deterministic Invalid. At apply, the same condition is a
  no-op with an applied marker. Keep the transient only when no release can be
  derived.
- **Type:** L0 rule change.
- **Test first:** real DB; stake, double-vote, exit, withdraw, submit the
  container, confirm through `PosTransitionService`.

### 2. Beacon hash is still malleable by anyone

- **Origin:** 12-21 item 3; fix `d53ce7b3c` is incomplete.
- **Status:** re-read for acceptance of the variant. The fork-choice effect
  after acceptance (`GhostService`) is not traced.
- **Cause:**
  - `SignatureBundle.deserialize` (`crypto/pq/SignatureBundle.java:90-108`)
    has no trailing-byte, entry-set or exact-version check.
    `PQScriptUtils.verifyPQ` (176-196) only looks up the ML-DSA entry.
  - `BeaconCommitment.compute` (60-66, 94-100) zeroes the proposer signature,
    so the edited copy still verifies (`ServiceBaseCheck.java:1539-1547`).
  - `slotDataTransactionCanonical` (1237-1249) re-encodes the same raw
    signature bytes, so it passes. The witness ban does not apply: no witness
    field is used.
- **Scenario:** a non-staker copies an honest beacon B, appends bytes to
  `proposerSignature` (or adds an unknown-algorithm entry), recomputes the
  merkle root and header, and grinds until `hash(B') > hash(B)`.
  `sameSlotGateEntry` (`ServiceVerifyReward.java:293-329`) and the
  same-chainlength gate prefer the higher hash and unconfirm B's interval.
  Attestations name B's hash, so nodes and votes split by arrival order. This
  repeats every slot. Equivocation slashing does not apply (same commitment,
  innocent proposer).
- **Related:** the proposer itself can re-sign one commitment for unlimited
  non-slashable variants if ML-DSA signing is non-deterministic (provider not
  read).
- **Fix:** require `deserialize(sig).serialize()` to equal the bytes, with
  exactly the algorithms in the key bundle and the exact version (decision 2a).
  Better: key the gates and attestations on the commitment (decision 2b).
- **Type:** L0 rule change.
- **Test first:** pad a real proposer signature and feed both beacons through
  `ServiceVerifyReward` on a real DB.

### 3. The anchor-copy rule is still node-local and can be bypassed

- **Origin:** 12-21 item 1; fix `e2286ad45` is wrong.
- **Status:** re-read. Not traced: whether reorg reconnect re-runs the check,
  and whether gossip/sync ingest writes rows at save.
- **Cause:**
  - The verdict reads `store.getAnchorsByChainId`
    (`L0AnchorHandler.java:176-181`). Rows are written at save time on the
    batching node (`BlockSaveService.java:286/364/403`, `notifyCrosstangle`)
    and at confirm elsewhere, and are never deleted on unconfirm.
  - "Same branch" uses the CROSSTANGLE block's own `prevBlockHash`
    (192-230), which the author picks, not the confirming beacon's ancestry.
- **Scenario (bypass):** a copy X2 whose parent is one beacon older than X1's
  parent passes (`descendsFrom(P2, P1)` is false). An anchor-only block is
  fee-exempt (`ServiceBaseCheck.java:576`) and needs no stake.
- **Scenario (split):** once X2's row exists, re-validating X1 is Invalid
  (`descendsFrom(P1, P2)` is true). Nodes with and without the row disagree on
  the beacon naming X1.
- **Also:** the 64-row `LIMIT` in `getAnchorsByChainId`
  (`DatabaseFullBlockStore.java:~3104`) has no tie order; a copy with a
  non-beacon parent defers forever (`descendsFrom` cannot parse it).
- **Scope:** only matters if anchors are posted (decision 1).
- **Fix:** decide "already anchored" from the confirming beacon's reward-chain
  ancestry, as a conflict point; never from the local table.
- **Type:** L0 rule change.
- **Test first:** confirm X1, then an older-parent copy, then re-verify the
  beacon naming X1 through the real connect path; add a reorg across the
  anchor.

### 4. One malicious sync peer disables fallback and can exhaust the heap

- **Origin:** regression from `7b1178215` (12-21 items 13, 14).
- **Status:** re-read. Not read: whether the 600 s stall watchdog interrupts
  the fetch thread.
- **Cause:**
  - `isDensePageFailure` (`SyncBlockService.java:2464-2484`) matches any
    message containing `blocksfromchainlength`. Every `OkHttp3Util` error
    embeds the request URL, so every error on that endpoint matches.
  - The catch at 2281-2283 rethrows before trying other candidates and without
    `recordFailure`.
  - `fetchChainRangePaged` (558-607) has no `isValidRangePage` check and no
    total byte or block cap; `MAX_DENSE_PAGES` is 100,000 (`:1442`).
- **Scenario:** a peer advertises tip+1 and becomes preferred. It answers with
  any error envelope or HTTP 500: the cycle aborts every time and the peer is
  never quarantined. Or it serves distinct junk blocks with an advancing
  cursor: the list grows until the heap is gone (default `-Xmx3g`).
- **Fix:** typed error code for the dense condition, not message text;
  validate every page; cap total bytes and blocks; fall back and quarantine in
  paged mode.
- **Type:** local hardening.
- **Test first:** hostile HTTP stub — error envelope, then junk pages with an
  advancing cursor; assert fallback to the honest peer and a bounded list.

### 5. `blocksFromNonChainHeight` is unbounded and unauthenticated

- **Origin:** predates the range; `7b1178215` bounded only the paged
  chain-length form.
- **Status:** re-read.
- **Cause:** `BaseDispatcherController.java:514-526` passes the caller's
  `limit` straight to `BlockService.blocksFromNonChainHeigth` (333-342) and to
  SQL (`DatabaseFullBlockStoreBase.java:1124-1150`). No clamp, no byte budget.
  `ipcheck` and `permissioned` default to false.
- **Scenario:** POST `{"cutoffHeight":"0","limit":"2147483647"}` loads every
  non-beacon block into a list and then into base64 JSON. A few parallel
  requests are an out-of-memory crash on any validator.
- **Fix:** clamp `limit` and add a byte budget, as in the paged form.
- **Type:** local hardening.
- **Test first:** real store with a few thousand rows; assert the response is
  bounded for a hostile `limit`.

### 6. Fee of a pre-confirm-vetoed block is minted while its inputs stay unspent

- **Origin:** predates the range.
- **Chain:** ORDER verified; L0 plausible (the shared `TokenCreationHandler`
  has the same veto shape; reachability not traced).
- **Status:** ordering re-read (`ServiceBaseCheck.java:3008-3051`,
  `ServiceBaseConfirmation.java:2528-2552`). The cancel-with-input example is
  reported.
- **Cause:**
  - The reward check sums `computeFeeSurplus` over every `ri.getBlocks()`
    entry (`ServiceBaseCheck.java:3008-3051`); the accepted set is built from
    signature, EXIT/STAKE authorization and full solidity only
    (`ServiceVerifyReward.java:672-737`), and the payout is re-checked against
    it at 797.
  - `checkPreConfirm` runs later, inside `confirmBlockTransactionWithType`
    (`ServiceBaseConfirmation.java:2528-2552`), sets `solid=-1` and returns
    before the spend at 2557. It is the only `checkPreConfirm` call site in
    main code.
  - Cancel authorization is deliberately not part of full validation
    (`OrderValidationSupport.java:277-284`); it is decided at
    `OrderCancelHandler.java:37`.
- **Scenario:** a validator with 10% of stake publishes an `ORDER_CANCEL` for
  any order with its own key as signer, a 1,000,000 BIG input and no outputs.
  Full validation passes. An epoch-start beacon lists it; the pool rises by
  1,000,000 and is minted to voters. The veto leaves the input unspent. The
  attacker gains 100,000 BIG, still holds the input, and repeats every epoch
  with a fresh block. The only bound is `rewardTotal <= activeStake` (3113).
- **Same shape:** policy-ineligible `ORDER_OPEN`, the funding veto
  (`StablecoinTransferHandler.java:81-104`), prediction and security handlers.
- **Not traced:** whether a generic rule forbids inputs on `ORDER_CANCEL`;
  whether the honest sweep lists such blocks (a proposer at slot-in-epoch 0
  does not need it).
- **Fix:** decision 3.
- **Type:** consensus-rule change (ORDER; L0 if reachable).
- **Test first:** epoch-start beacon naming an unauthorized `ORDER_CANCEL`
  with an input; assert total BIG supply before and after.

## High

### Finality

#### 7. Leak "online" ignores the vote's source

- **Origin:** 12-21 item 8; fix `c936e9402` is incomplete.
- **Status:** re-read.
- **Cause:** `votersInEpochWindow` (`CasperService.java:5971-5991`) checks the
  target against the canonical boundary but not the source. Justification
  requires a canonical, justified source (`votesForCheckpoint`, 3013-3021;
  also 3965-3972).
- **Scenario:** five equal validators, two Byzantine. The two vote the
  canonical target with an unjustified source every epoch. Honest votes reach
  60%, below `3v > 2t`; the two count as online, are not slashable and are
  never leaked, so finality never recovers.
- **Fix:** decision 7.
- **Type:** L0 rule change (changes leaked amounts).
- **Test first:** votes built by `ValidatorDutyService` with an unjustified
  source, through the real leak path.
- **Note (reported):** honest-offline risk under the current window for S=8 is
  about 1/64 of epochs at embedding lag 2; the real lag was not traced.

#### 8. The 1 MiB transaction cap also hits the beacon's own SlotData transaction

- **Origin:** latent regression from `54387a85f` (12-21 item 15).
- **Status:** re-read for the cap and the missing proposer bound. The ~218
  threshold assumes a 4,627-byte ML-DSA-87 signature (provider not read).
- **Cause:** `ServiceBaseCheck.java:375-382` applies `transactionTooLarge`
  (2538-2544) to every transaction of every block. Each embedded attestation
  carries a full signature (`SlotDataCodec.java:77-95`). The proposer's only
  bound is a count of 1024 (`CasperService.java:2351`). `MAX_TX_BYTES` is used
  nowhere in the proposer or mempool.
- **Scenario:** the active set reaches about 220 validators and a beacon gap
  leaves that many latest votes un-embedded. The next honest beacon is Invalid
  on every node (`ServiceVerifyReward.java:476-480`, non-retryable). The votes
  stay un-embedded, so the next proposer rebuilds the same set. The chain
  halts. Not reachable with five validators, but the rule ships from genesis.
- **Fix:** bound embedded attestations by serialized bytes in the proposer
  (local); make the cap consistent for the SlotData transaction (decision 6).
- **Type:** proposer bound is local; cap scope is an L0 rule change.
- **Test first:** a beacon with 250 embedded votes through the real proposer
  and verifier.

#### 10. RANDAO late-commitment grind is still open

- **Origin:** 12-21 item 9; `1f6ced286` + `e75892e3f` add the predicate but do
  not enforce it (comment only at `ServiceBaseCheck.java:1782-1788`), as the
  12-21 status section already records.
- **Status:** re-read.
- **Fix (reported design):** the seed fold ignores (not rejects) a commitment
  embedded at or after the cutoff; the first commitment per validator and
  epoch wins; the duty commits one epoch earlier. Enforcing the existing
  predicate as written invalidates honest boundary votes.
- **Type:** L0 rule change.

### Rewards (ORDER)

#### 9. Version-1 `OrderOpen` escrow is paid twice

- **Origin:** 12-21 item 4; fix `df38c33d2` is incomplete.
- **Status:** partly re-read (`SlotService.java:1262-1330`,
  `OrderValidationSupport.java:88-97, 405-415`). The cancel-refund insertion
  in `ServiceBaseOrder` (~890-899) is not read.
- **Cause:** a v1 payload has no offer fields, so `declaredBigEscrow` returns
  0 while validation and connect book escrow = burn − fee
  (`legacyVersionOneEscrow`). `OrderOpenHandler.java:55` rejects only v3; v1
  is explicitly supported (`StablecoinPolicySupport.java:404-408`).
- **Scenario:** a v1 BIG order burns 1,001,000. The reward pool gains
  1,001,000 and connect books a refundable escrow of 1,000,000: +1,000,000 BIG
  per order.
- **Fix:** decision 4.
- **Type:** consensus-rule change (ORDER).
- **Test first:** a v1 BIG order through a real beacon; assert total supply.

### Sync and HTTP

#### 11. A full page can never be fetched

- **Status:** reported.
- **Cause:** the server's 48 MiB raw page budget
  (`DatabaseFullBlockStoreBase.java:1023`) is base64 in
  `GetBlockListResponse`, about 64 MiB plus JSON, over the 64 MiB client cap
  (`OkHttp3Util.java:150, 167`). The client resends the same `limit`, and the
  over-cap `IOException` counts as a failure against each honest candidate
  (`SyncBlockService.java:2266-2268`).
- **Also:** off-by-one at the page limit — `pages++ < MAX` then
  `pages >= MAX` throws on an exact fit (`:565, 601`).
- **Fix:** size the server budget from the encoded length; treat over-cap as a
  "smaller page" signal, not a peer failure.
- **Type:** local hardening.

#### 12. Two colluding peers can cap the sync target below the honest tip

- **Origin:** 12-21 item 25; fix `1dce8a1bf` is incomplete.
- **Status:** reported (arithmetic on `SyncBlockService.java:2401-2439`).
- **Scenario:** n=4, adverts `[0, 0, N, N+1]` give 0; n=5,
  `[N/2, N/2, N, N+1, N+2]` gives N/2. Both exclude every honest peer
  (`:1526`) when honest adverts differ. Inflation up to 2× is unfiltered, so
  tip+1 wins the tie (`:1540-1543`), which feeds item 4.
- **Fix:** never cap below the node's own finalized height or a
  quorum-supported value; treat an advert as a hint that must be proven by a
  validated page.
- **Type:** local hardening.

#### 13. Unbounded HTTP surfaces

- **Status:** reported.
- **13a.** Unpaged `blocksFromChainLength` has no SQL `LIMIT` and no byte cap
  (`DatabaseFullBlockStoreBase.java:138-141, 1096-1111`); the row-count check
  runs after the driver has buffered the result set (pgjdbc fetch behaviour
  not read).
- **13b.** No body cap, and an unbounded work queue behind `max(32, 8×cpu)`
  handlers (`BaseDispatcherController.java:91-92, 144-158`).
  `cancel(true)` does not stop JDBC. `getBlocksByHashList` takes an unbounded
  hash list (`BlockService.java:300-331`).
- **13c.** `staticsticCalls` is reset only by `calcDenied`, which runs only
  when `ipcheck` is on (`ScheduleProtectService.java:32`). With defaults every
  request leaks an `ApiCall`; the key and `reqCmd` are attacker-sized and the
  `HashMap` is unsynchronised (`UserDataService.java:78-90`).
- **Fix:** `LIMIT` plus byte cap or retire the unpaged form; body limit,
  bounded queue with rejection, per-command size caps; bound and synchronise
  the statistics map.
- **Type:** local hardening.

## Medium (reported unless marked)

Stake, slashing, exit:

14. **Node-local verdicts for 12-21 items 33/34.** The EXIT nonce check reads
    a global live row (`StakeService.java:996-1010`, written at confirm
    5068-5071) and the STAKE lifecycle rule reads the node's live row
    (`ServiceBaseCheck.java:2491-2501`), not the parent ancestry. The nonce-row
    delete on revert is swallowed (5153-5163), so one node can reject a
    re-wrapped exit its peers accept. Fix: make the delete failure transient
    (local); derive both verdicts from the ancestry (rule change).
15. **Same-beacon blind spot.** References are checked one by one against
    pre-beacon state (`ServiceVerifyReward.java:676-737`). Two wrappers of one
    signed exit, or EXIT plus STAKE for one key, both pass and confirm; apply
    drops one silently (`StakeService.java:742-751`). Deterministic, so not a
    fork. Whether duplicates consume churn slots is not traced. Fix:
    intra-beacon conflict check in sweep and verifier (rule change).
16. **Activation fallback (12-21 item 5 incomplete).** `AncestryFold` returns
    -1 or skips on a read failure (`:455, 468, 480-481, 513-514`) and the node
    silently stores apply's value (`StakeService.java:772-775`). The window
    also buckets every STAKE at the confirming epoch (`:486-488`) while live
    apply counts per apply-epoch (`PosTransitionService.java:960-977`); the
    size of that difference is not recomputed. Fix: transient on read failure
    (local); align bucketing (rule change).
17. **Slashing check exceptions.** Any non-transient runtime exception inside
    the ancestry read returns FailState (`ServiceBaseCheck.java:1133-1137`),
    a permanent Invalid on that node only. Fix: fail only on proof-shape
    errors; defer on everything after authentication.

Finality and rewards:

18. **Fee split accepts any target (re-read).** `votersForEpoch`
    (`CasperService.java:6015-6029`) checks only the epoch, so a
    garbage-checkpoint voter is paid. Rule change.
19. **Long-stall leak state.** After more than 4096 blocks without finality
    the leak depends on a node-local `fstate_<e-1>` row
    (`CasperService.java:2815-2818, 3853-3866`) that cannot be re-derived.
20. **Transient reads and vote relay (`1b4d47633` incomplete).** A blanket
    `catch (Exception)` turns deterministic failures (malformed `fstate_` or
    stake rows) into defer-forever. `processVote` returns true for stale and
    slashable votes (1635-1640, 1672-1675); relay dedups before ML-DSA, so
    there is no storm, but the vote key includes signature bytes, so
    forged-signature variants each reach ML-DSA (100/s per peer), there is no
    peer penalty, and HTTP `submitAttestation` verifies before the duplicate
    check.
21. **Leak start.** The leak begins at epoch 17 on a chain that has never
    finalized (`CasperService.java:3870, 2623, 3419`). Decision 5.
24. **`declaredBigEscrow` inputs (re-read).** It reads the node's own head for
    the hardening test, caches by block hash in a static map
    (`FEE_SURPLUS_CACHE.get(block.getHash())` at `SlotService.java:1208` runs
    before the null check at 1213), and maps any exception to 0.
26. **SOCIAL rotation residuals.** Turns are per key, not per stake (k keys
    yield k/(n+k) of the windows); an offline validator costs 8 consecutive
    slots; `expectedProposerPubkeyForEvidence` returns null when the unused
    seed is null; `evidenceSnapshot` falls back to the node-local row
    (`StakeService.java:2760`); rotation is not enforced in the bootstrap
    window.
27. **Caps on replay.** The size and sigop caps apply from genesis, so any
    existing transaction over 1 MiB fails replay (ORDER and SOCIAL chain data
    not checked). Executed sigops are skipped on the batch path
    (`ServiceBaseCheck.java:388-399`) and exceptions are ignored (541-543).

Proposer sweep:

22. **Deadlock-break winner.** Still named without the verifier predicate
    (`ServiceBaseConfirmation.java:871-877, 994-1018`). If the verifier
    rejects it, every proposer names it again while the mempool is otherwise
    idle. Local.
23. **Parking.** Node-local and permanent (`:668-682, 695-697, 3106`); a
    tip-relative FailState parks a block that is valid on another branch; the
    set is cleared wholesale at 4096 entries; persist failures are swallowed;
    never-validatable candidates are skipped but not parked, so they are
    re-checked every slot inside the 1.5 s budget. Not a fork (the verifier
    ignores `solid`, `ServiceVerifyReward.java:725`). Local.

Anchor and bridge:

25. **Anchor quarantine (`00896b7b5`; re-read).** After five failures the node
    confirms without the row or with a stale `confirmed` flag
    (`L0AnchorHandler.java:232-280`), which feeds item 3. The counter is never
    cleared on success and also counts unconfirm failures.
30. **Vault fee exemption (re-read).** The release shape leaves outputs
    unconstrained and is free for whoever holds the single vault key
    (`ServiceBaseCheck.java:4482-4501`). This is the 12-20 bridge threat-model
    question (decision 1).

Network:

28. **P2P (off by default, `p2p.enabled:false`).** `knownInventory.add` runs
    before validation (`P2PNode.java:626`), so a mutated body with a valid
    header hash poisons the real block (whether the hash covers only the
    header is not read). `SoTimeout(0)` after handshake plus a payload buffer
    allocated from the declared length up to 32 MiB and no per-IP cap on 64
    slots pins about 2 GB. `PeerRateLimiter.windows` is unbounded.
29. **Unauthenticated HTTP.** `updateSubtangle` takes no signature
    (`BaseDispatcherController.java:560-568`); `addAccessGrant` /
    `deleteAccessGrant` are open when unpermissioned (730-746); `processPegOut`
    iterates all anchors (L0 `DispatcherController.java:122-145`);
    `adjustHeight` (485-490). `ipcheck` trusts `X-FORWARDED-FOR` and
    allow-lists `127.0.0.1` (`UserDataService.java:60-64, 131-145`). Handlers
    not traced.
31. **Node-local quarantine after a failed reorg (plausible).** A
    non-retryable `VerificationException` during reconnect quarantines the
    cursor (`ServiceVerifyReward.java:1698-1701`); the same-slot and
    same-height refusals (`:320, :412`) depend on node-local markers;
    non-atomic callers commit partial progress (`:1656-1660`). Overlaps the
    open `rejectedBlocks` item.

## Still open from earlier records

- **Unvalidated fetch paths:** `requestBlock` hash unchecked
  (`SyncBlockService.java:423-456`); `remoteOnOurChain` true on non-404 errors
  (`:1728-1743`); `peerFinalizedChainLength` raised by one peer
  (`:1372-1376`); checkpoint quorum keyed by URL, self not excluded
  (`:1169-1190`).
- **Resource bounds:** orphan pool 5000 × 16 MiB with no byte bound, below the
  20 MB consensus maximum (`P2PNode.java:52, 673, 685-700`); legacy gossip has
  no connection cap and an accept error ends the listener
  (`GossipProtocol.java:103-116, 269`); `MSG_KAFKA_ADVERT` broker set never
  shrinks (`:154-165, 190-196`); `submitSlashingProof` runs two ML-DSA
  verifications before `claimProof` (L0 `DispatcherController.java:307-329`).
- **Finality:** `adoptFinalizedAnchorLocked` justification-only finalize;
  surround-refusal abstention; deep-anchor fold.
- **State:** node-local withdrawal `rel_<epoch>` rows and cursor (no verified
  double-pay path found); seed fallback and evidence seed (12-21 items 36,
  37); proposer reference set (12-21 item 29).
- **Bridge:** 12-20 items 20–22 (5-of-5 anchor signers = validator keys, one
  P2PKH script for all seven `BRIDGE_VAULT_SCRIPTS`, no burn / peg-out path).
- **Config:** no startup check ties `bigtangle.fee.default` to the params fee;
  `pos.forkOrderLengthLead` no-arg callers (`GhostService.java:428`);
  `PredictionContractExecutor.java:668-671` falls back to `Coin.FEE_DEFAULT`
  when store or params is null (reachability not traced).
- **Mitigated:** `activateValidator` in the order/payment dispatchers is gated
  by API key or loopback (`BaseDispatcherController.java:205-207, 876-917`).

## Fix audit (`a387f6692..288be91fd`)

| Commit | 12-21 item | Verdict |
|---|---|---|
| `d53ce7b3c` | 3, 18 | Incomplete: witness fields rejected on both beacon paths, same malleability through the signature bundle (item 2) |
| `81c7cbf55` | 2, 12, 17 | Incomplete: sweep and verifier share one predicate; deadlock-break winner and parking remain (22, 23) |
| `7b1178215` | 13, 14 | Paged server bound correct; client side is a regression (4, 11); unpaged form untouched (13a) |
| `8dc36d0fd`, `0a7114b88`, `b89ced224` | 10 | Correct on the verdict path; no startup check ties the script to params |
| `48563c7de` | 5 | Incomplete (16) |
| `ad77afefa` | 6 | Correct for its goal; no "already released" check, which feeds item 1 |
| `b61f9d251` | 7 | Correct, low confidence (`recordVote` not re-read; persistence is best-effort) |
| `c936e9402`, `07b26d303` | 8 | Incomplete (7); the leak-boundary part is test-only |
| `ae2976428`, `07b26d303` | 11 | Correct for the stated shape; 30 remains |
| `df38c33d2` | 4 | Incomplete (9, 24) |
| `e2286ad45` | 1 | Wrong (3) |
| `7b4df811f` | 16 | Correct as a rule (26) |
| `1f6ced286`, `e75892e3f` | 9 | Not enforced (10) |
| `1b4d47633` | 19–31 | Incomplete (20) |
| `1dce8a1bf` | 2, 21, 25, 27 | Item 2 verifier half correct (node-local caveat: a lagging node defers where a caught-up node rejects); 21 is a regression (1); 25 incomplete (12); 27 only `submitTransactions` |
| `00896b7b5` | 23, 32 | 32 correct with a tautological test; 23 incomplete (25) |
| `072219026`, `2ca962088` | 33 | Incomplete (14, 15) |
| `8aeb22d20` | 34, 39 | 39 correct; 34 incomplete (14, 15) |
| `54387a85f` | 15 | Incomplete, latent regression (8, 27); no proposer or mempool bound |

Checked, nothing critical: proposer vote filter matches
`verifyEmbeddedAttestations`; threshold `3v > 2t`; bootstrap window one-way;
`fstate_` rows boundary-keyed; all references validated before any confirm; a
FailState beacon is never stored; `GhostService.decideAdoptBranch` guard
order, chain-derived branch stake and fork-point denominator;
`planEpochRewards` split; P2P frame decode bounds; `GenesisValidatorSeeds`
runs only on a genesis-only store.

## Plan

One commit per item; the failing test lands first in the same commit series.

### Phase 0 — reproduce

Failing database-backed tests through the real proposer and verifier (or the
real sync/HTTP entry point):

- **1:** stake, double-vote, exit, withdraw, submit the container, confirm
  through `PosTransitionService`.
- **2:** pad a real proposer signature; feed both beacons through
  `ServiceVerifyReward`.
- **3:** confirm X1, then an older-parent copy, then re-verify the beacon
  naming X1.
- **4, 5:** hostile HTTP stub (error envelope, then junk pages with an
  advancing cursor); a `limit=2147483647` request.
- **6, 9:** epoch-start beacon naming an unauthorized `ORDER_CANCEL` with an
  input, and a v1 BIG order; assert total BIG supply.
- **7, 8:** votes built by `ValidatorDutyService` with an unjustified source;
  a beacon with 250 embedded votes.

None of these is reproduced. If a test cannot be made to fail, record why and
drop or downgrade the item.

### Phase A — local hardening (no rule change)

- Items 4, 5, 11, 12, 13.
- Item 8 (proposer half): byte bound on embedded attestations.
- Item 14 (delete half): nonce-row delete failure is transient.
- Item 16 (read half): transient instead of -1.
- Items 17, 20, 22, 23.
- Item 24: null check before the cache read; exceptions propagate as
  transient, never 0.
- Items 25, 28, 29, 31.

### Phase B — rule changes (fresh genesis; one image for all nodes)

- L0: items 1, 2, 3 (if the bridge is on), 7, 8 (cap scope), 10, 14, 15, 16
  (bucketing), 18, 21.
- ORDER: items 6, 9.
- SOCIAL: item 26 (stake weighting).

### Phase C — bridge (decision 1)

Item 30, 12-20 items 20–22, and items 3 and 25 if the bridge is off at the
cut.

### Gate after each phase

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
helper/fulltest/run-tests.sh      # 5 nodes
helper/fulltest/fault-drill-5.sh
```

New harness cases, required before Phase B is called done:

- the Phase 0 cases kept as permanent adversarial tests;
- exit-then-slash after withdrawal (item 1) and a mutated-beacon replay
  (item 2) on the five-node mesh;
- a hostile sync peer in the mesh (items 4, 12);
- at least one mesh run on production `Layer0Params` with
  `bridge.requireFinality=true`, longer than 4096 beacons.

## Not covered

- `BlockStoreService` reconcile (2590-2870) and its connect-path twin, and
  `walkBranchTip`: the area notes were lost, so treat fork-choice reorg below
  a justified checkpoint as unreviewed.
- Whether the same-slot gate's supersede-unconfirm
  (`ServiceVerifyReward.java:559-565`) rolls back when later validation
  throws; reorg internals (`:1278-1930`), `enforceAcceptedReferenceReward`,
  `SettlementReferences`, `dagBlockHashesFrom`.
- Slashing economics (penalty, correlation penalty, whistleblower and refund
  mints, `StakeService.java:4212-4760`); SLASHING revert symmetry;
  `processWithdrawalsThrough` across a reorg; `churnCapReachedUsed`.
- `jstate_` / `justified_` rows after a reorg; `adoptFinalizedAnchorLocked`;
  `recheckDeferredBlocks` and deferred-block bounds; confirm-batch retry
  scheduling.
- Mempool and batch-builder behaviour for an oversized transaction;
  `Block.writeHeaderFields` coverage; duplicate-leaf merkle mutation.
- `requestNonChainBlocks`; Kafka stream decode; `P2PHandshake`,
  `VersionMessage`, `AddrMan` bounds.
- L0 burn shapes (CROSSTANGLE, STAKE, EXIT) in the fee pool; exited or slashed
  reward recipients; monotone beacon heights for the re-reward window.
- `Layer0Params.java` and `MainNetParams.java` beyond grep; L1 contract and
  EVM execution. Lead, not a finding: on the generic contract chain
  `checkFormalContractEvent` has no burn tie while `ContractEngine.java:141-145`
  refunds the declared value on cancel.
- Runtime behaviour: nothing was built or run.

## Implementation status — 2026-12-22 (first pass)

| Item | Commit | Test |
|---|---|---|
| 2 canonical proposer signature bundle | `8a9a8c535` | `SignatureBundleCanonicalTest` |
| 5 clamp non-chain page limit | `8a9a8c535` | controller clamp |
| 1 released-bond slash no-op | `8a9a8c535` | applied-marker no-op path |
| 8 byte-capped embedded votes (180) | `8a9a8c535` | `AttestationByteCapTest` |
| 4/11/12 paged sync hardening | `bd183f814` | `SyncDenseChainlengthPagingTest`, `SyncTargetSelectionTest` |
| 7 leak needs a justified source | `bd183f814`, `52eca2342` | `LeakVoterWindowTest`, `ValueRealLeakExitTest`, `PoSTest` |
| 3 anchor copy on confirming ancestry | `696b67d09` | `AnchorCopyBranchTest` |
| 6 pre-confirm veto in accepted set | `696b67d09` | reward/sweep predicates |
| 9 v1 order escrow | `87bc87449` | `OrderEscrowFeeSurplusTest` |
| 13 HTTP surface bounds | `87bc87449` | paging/hash-list/stats bounds |
| 10 RANDAO late commitment ignored | `cd695279d` | `RandaoLateCommitmentIgnoredTest` |

### Gate

- `mvn -B verify` passes; layer guard OK.
- `layer0-server:review-2026-12-22a`, `…22b`, `…22c`, `…22d`, `…22e` and
  `…22f`: `run-tests.sh` all passed; `fault-drill-5.sh` passed (5-node
  resume/convergence). `…22f` carries the item 29/36 Medium batch; the drill
  resumed epoch 1→2 and all five agree on `309f50e6…`.
- The drill's PostgreSQL healthcheck now probes TCP (`127.0.0.1`), not the
  unix socket: the socket is briefly up during `initdb`, which let compose
  release a server into a connection-refused gap.

### Still open from this record

- Critical: all six are fixed (1–6).
- High: all fixed (7–13). Item 10 closes the grind in the seed fold; the
  duty-horizon change (committing one epoch earlier so late-slot validators
  still contribute entropy) is an entropy optimisation and remains a separate
  consensus-parameter decision.
- Medium: 17–32 fixed; 29 (proposer reference set) and 36 (pre-boundary seed
  fallback) fixed in `f574e6446`. Item 15 (verification cost) remains an
  economic decision; item 37's acceptance path already uses the evidence
  container's ancestry, and the legacy tip-seeded method only gates local
  evidence submission.
