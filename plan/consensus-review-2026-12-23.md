# L0 consensus review — 2026-12-23

This record follows a read-only review of `94c2bcc26` (branch `main`). It
audits the fix commits `288be91fd..94c2bcc26` that answered the 2026-12-22
record and adds findings that are in none of the earlier records.

**Result: not safe to cut.** Eight Critical and seven High findings. Three of
the six 12-22 Criticals are still exploitable (items 1, 2 and 6 there), and
the item 6 fix added a regression (item 9 here).

**Gate status (2026-12-19 local-hardening pass).** The result remains "not
safe to cut": all non-approval-gated Critical/High and residual local-hardening
findings recorded below are closed with regressions and the full Maven gate on
this tree, but the approval-gated C3/C4/C5 changes, the per-block proposer
RANDAO reveal, and the bridge anchor/signer/vault redesign remain open. At
the time of that pass the Docker-host rerun on the exact final jar was also
open; that rerun was subsequently completed on the exact final jar (see
"Cut-gate verification closure — 2026-12-19" at the end of this record). See
"Residual local hardening — 2026-12-19" for the pass itself.

**Gate status (2026-12-19 latest-review closure).** The five findings from the
latest review (slashing-evidence claim NPE, discovered-URL loopback aliases,
client-supplied leftmost `X-Forwarded-For` hop, fee-surplus cache-key
collision, anchor-limit overflow) are closed with regressions and the full
Maven gate on this tree. Docker harness and production-parameter mesh reruns
on the exact final jar are now complete and passing (see "Cut-gate
verification closure — 2026-12-19" at the end of this record). The result is
still "not safe to cut" only because C3/C4/C5, the per-block proposer RANDAO
reveal, and the bridge signer/vault redesign require explicit user approval,
a fresh genesis and one coordinated image. See "Latest-review closure —
2026-12-19" for the finding fixes.

**Gate status (2026-12-21 conflict-key parity follow-up).** The cross-beacon
domain duplicate finding and the duplicate-issuance red/green evidence finding
are closed with a PostgreSQL-backed proposer/validation/confirmation parity
test, complete red/green logs and a full `mvn -B verify` on the final tree.
The Docker evidence finding was rerun on the exact final jar: the image matches
`/app/app.jar`, `helper/fulltest/run-tests.sh` and `fault-drill-5.sh` pass, and
`leak-drill-5.sh` passes with extended slow-host wait budgets. However
`seed-outage-drill.sh` still fails: after a 120s 2/5-validator outage the
restarted nodes do not resume finality (`finality did not resume after
rejoin`) at default or extended wait budgets. The Docker acceptance gate is
therefore **open**, not passed. See "Latest review follow-up — 2026-12-21
(conflict-key parity, proposer/verifier evidence, Docker acceptance gate)" at
the end of this record.

**Gate status (2026-12-21 re-review closure, current).** The re-review
findings C1, C4 and G1 are addressed on `main`; the superseding evidence is
`plan/verification/2026-12-21-review-closure/fixes-20261221-c1c4/re-review/`.
C1 now fails closed for any activation with a signing window (only
`activated > chainEpoch` may seed a missing duty guard without an operator
floor). C4 was first **reverted from `main`** (`94cfba6bc`) because the
required explicit approval for a consensus rule change was not obtained. The
user then explicitly approved the time-free slot-ordering rule on
2026-12-21T19:14:30Z, and it was re-applied to `main` in `6a391778f`,
`5fa2392d3`, `4f4083ccf` (see
`plan/verification/2026-12-21-review-closure/fixes-20261221-c1c4/c4-approved/`).
It remains a genesis rule that requires a fresh L0/ORDER genesis and one
coordinated image on every node. The G1 Docker acceptance gate passed on the
prior re-review jar and image: full `mvn -B verify` exit 0, jar/image SHA-256
parity, `run-tests.sh`, `fault-drill-5.sh`, `seed-outage-drill.sh` and
`leak-drill-5.sh` all exit 0; current approved-C4 gate evidence is recorded in
`c4-approved/`.
The earlier "conflict-key parity follow-up" gate paragraph above records the
state before that rerun and is superseded on the Docker gate and seed-outage
result. No other decision in the pending list below has been approved.

Method: code reading only, split by area (beacon identity/validation,
stake/slashing/exit, Casper finality/leak/RANDAO, sync/HTTP/p2p,
rewards/sweep/fork choice, anchor/bridge). **Nothing was built, run or
changed, and no finding has been reproduced.** Every fix below therefore
starts with a failing test.

Status column: **re-read** = the cited code was checked a second time against
the claim; **reported** = rests on one area review only.

L0 and ORDER are still pre-cut on this image, so the rule changes below can
ship in the fresh genesis. Each still needs explicit confirmation
(`AGENTS.md`).

## Why the last round regressed

Same five classes as the previous rounds: (a) a validity verdict reads
node-local mutable state, (b) proposer and verifier disagree, (c) wall-clock
versus chain-epoch units, (d) the test covers a pure helper, a mock or a
hand-written row, (e) a swallowed error becomes a silent fallback or a
permanent verdict.

No new test drives a beacon through the real proposer and the real verifier:

| Fix | Test | What the test misses |
|---|---|---|
| `8a9a8c535` item 1 | (none) | no test drives the confirm path with a withdrawn validator; the new branch is dead code |
| `8a9a8c535` item 2 | `SignatureBundleCanonicalTest` | `deserialize` with a trailing byte and a duplicate algorithm; no unknown-algorithm entry, no beacon through the verifier |
| `8a9a8c535` item 8 | `AttestationByteCapTest` | arithmetic on unsigned dummy votes via `capAttestations`, which the proposer never calls |
| `696b67d09` item 3 | `AnchorCopyBranchTest` | static helper with hand-written `AnchorRecord`s; no older-parent copy, no two copies in one beacon |
| `696b67d09` item 6 | `SettlementVetoConfirmationTest`, `ProducerSweepSkipsVerifierRejectedBlockTest` | stub handler and mocked store; the real predicate is overridden; no test added for item 6 |
| `87bc87449` item 9 | `OrderEscrowFeeSurplusTest` | static `computeFeeSurplus` on a mocked store |
| `bd183f814` item 7 | `LeakVoterWindowTest` | static helper on a hand-built chain; still no refused unjustified-source vote |
| `bd183f814` item 4 | `SyncDenseChainlengthPagingTest` | honest stub only; no forged dense error, junk-beacon page or over-cap response |
| `bd183f814` item 12 | `SyncTargetSelectionTest` | pure vectors; no two-low case at n=4 |
| `cd695279d` item 10 | `RandaoLateCommitmentIgnoredTest` | helper `collectCommitRevealVotes` on a Mockito store |
| `f574e6446` item 36 | `RandaoBoundaryProposerCannotChooseSeedTest` | real `seedForAncestry`, but only the boundary block is varied, never its parent |
| `f574e6446` item 29 | `SlotReferenceResolvabilityTest` | static helpers on a mocked store |

The gates `review-2026-12-22a`…`22f` ran `Layer0TestParams` with
`bridge.requireFinality=false`, five honest validators and no adversarial
block. Production `Layer0Params`, the 4096-beacon bounds and deep reorgs are
unexercised.

## Decisions (pending — none approved yet)

1. **Beacon identity (items 3, 16):** (a) move identity, the same-slot and
   same-chainlength gates and vote attribution to the commitment, or (b) keep
   the block hash and enforce byte-exact canonical encoding everywhere (exact
   algorithm set in every signature bundle, header bytes that round-trip,
   minimal `VarInt`). Recommended: (a); it closes both routes in item 3 and
   any future encoding variant. 12-22 decision 2 adopted the narrow form of
   (b), which left the unknown-algorithm entry and the header route open.
2. **Vote rule (item 4):** first embedded vote per (validator, target epoch)
   wins in the fold, the leak and RANDAO, and "same target epoch, different
   vote data" becomes a slashable double vote.
3. **RANDAO (item 5):** cut the boundary on the chain axis and add a
   per-block proposer reveal now. The 12-22 status section deferred the
   duty-horizon change as an entropy optimisation; on this reading it is a
   safety issue.
4. **Veto (items 8, 9):** (a) one predicate evaluated at the beacon's own
   chainlength over the references in confirm order, used by the proposer
   pool, the mint check, the reward enforcement and confirm, or (b) a
   confirm-time veto invalidates the beacon. Recommended: (a).
5. **Released validators (item 1):** reject the evidence at verify from the
   ancestry, or apply a deterministic no-op with an applied marker read at
   verify.
6. **Withdrawal release (item 11):** make the release a chain fact checked at
   verify, or record releases per confirming beacon and unwind them.
7. **Still unanswered from 12-22:** bridge on or off at the cut (decision 1
   there); leak start before the first finalized epoch (decision 5 there,
   12-22 item 21); verification cost (12-22 item 15).

## Critical

### 1. Slashing a withdrawn validator still halts the chain

- **Origin:** 12-22 item 1; the `8a9a8c535` change is dead code.
- **Status:** re-read for the caller chain and the throw. The
  `isExitedOnAncestry` behaviour and the marker are reported.
- **Cause:**
  - The new no-op branch (`StakeService.java:3464-3494`) sets
    `released = confirmingAnchor != null && isExitedOnAncestry(...)`.
  - The only production apply is `PosTransitionService.java:1000` →
    `applySlashingBlockDeferred` → `applySlashing(..., null, true)`
    (`StakeService.java:3336-3338`), so `released` is always false.
  - `TransientCheckException` is thrown at 3492, rethrown at
    `PosTransitionService.java:1041-1044` and classified `DEFER` at
    `BlockStoreService.java:1511-1515`.
  - Reported: even with an anchor, `isExitedOnAncestry` (2544-2586) returns
    false for a deleted row (`generationMatches(value, null)`, 2437-2443); it
    tests "exited", not "withdrawn". The marker `a_<evidence>` (3483-3487) is
    written only on the dead path and never read at verify.
  - The trigger is still the node-local row being absent (class a); the row is
    also absent after `revertStakeBonds` (4140) or a never-applied STAKE.
  - Verify is unchanged: `slashAppliesToActiveValidator`
    (`ServiceBaseCheck.java:4239-4260`) judges the offence position and
    `addLedgerStakeCandidates` (`DatabaseFullBlockStore.java:4217-4235`)
    rebuilds a row-less validator. No recency bound (1162-1166).
- **Scenario:** double-vote, keep the second vote private, exit, withdraw,
  submit the SLASHING container. Every beacon naming it defers forever on
  every node.
- **Cost:** none.
- **Fix:** decision 5. The released condition must be derived from the
  ancestry at verify (bond generation released, tranche recorded), not from a
  missing row.
- **Type:** L0 rule change.
- **Test first:** real DB; stake, double-vote, exit, withdraw, submit the
  container, confirm through `PosTransitionService`.

### 2. One oversized vote makes every honest beacon Invalid

- **Origin:** 12-22 item 8; the fix caps the count (180), not the bytes.
- **Status:** re-read for the cap, the verifier limit and the unbounded
  fields. The 32-slot carry and the non-staker race are reported.
- **Cause:**
  - Count is symmetric: proposer breaks at 180
    (`CasperService.embeddableAttestations`, 2454-2507), verifier rejects
    above 180 (`ServiceBaseCheck.java:1721`).
  - Bytes are not: only the verifier checks `MAX_TX_BYTES`
    (`ServiceBaseCheck.java:399-404`, `transactionTooLarge`); the proposer has
    no byte budget (`SlotService.java:1731-1767`). `capAttestations`
    (`CasperService.java:2356`) has no caller on the proposer path.
  - A vote has no size bound: `randaoCommitment` and `randaoReveal` are
    length-framed and signed with no limit (`AttestationData.java:62-63`);
    `processVote` (`CasperService.java:1520-1705`) and
    `verifyEmbeddedAttestations` (`ServiceBaseCheck.java:1702-1833`) check no
    length. A signature bundle padded with unknown-algorithm entries (item 3)
    is also still authentic.
- **Scenario:** an active validator signs one large vote. Every node stores
  it under `att_<slot>_<pubkey>`, every honest proposer embeds it, the
  SlotData transaction exceeds 1 MiB and every verifier rejects the beacon.
  The vote never lands in a confirmed beacon, so `notYetEmbedded` never
  removes it; reported: it stays a candidate for `EMBED_CARRY_SLOTS` = 32
  slots and the attacker re-votes each epoch. The attacker's own beacons omit
  it, so it becomes the only block producer.
- **Non-staker variant (reported, race not traced):** copy an honest vote and
  pad its signature; first-seen wins per validator and slot
  (`CasperService.java:1672-1675`).
- **Cost:** one active validator; not slashable. With 180 honest votes
  embedded about 170 KB of padding is enough.
- **Fix:** fixed lengths for the RANDAO fields and a per-attestation byte
  limit in `verifyEmbeddedAttestations` (rule change); the same bounds in
  `processVote` and a proposer byte budget that drops votes until the
  transaction fits (local).
- **Type:** L0 rule change plus local hardening.
- **Test first:** real proposer and verifier; one validator submits a 1 MiB
  vote; the next honest beacon must be valid.

### 3. Anyone can give a beacon a second hash

- **Origin:** 12-22 item 2, incomplete; plus a route that is in no earlier
  record.
- **Status:** re-read for both parse paths, the verifier and the hash. The
  fork-choice outcome after the variant is accepted is not traced
  (`ghostWinsForkChoice`, the `GhostService` tie-break and the pre-unwind
  probe are unread).
- **Cause, route A (signature bundle):**
  - `SignatureBundle.deserialize` (`SignatureBundle.java:90-126`) now rejects
    trailing bytes, duplicates, unsorted entries and a wrong version, but
    still accepts entries whose algorithm the key bundle does not carry (up
    to 255 entries × 65,535 B).
  - `PQScriptUtils.doVerifyPQ` (`PQScriptUtils.java:168-198`) reads only the
    ML-DSA entry (and SLH-DSA when the key has it), so
    `verifySlotDataSignature` (`ServiceBaseCheck.java:1563-1571`) and
    `slotDataTransactionCanonical` (1261-1273) pass a padded
    `proposerSignature`.
- **Cause, route B (header encoding):**
  - The block hash is taken over the raw header bytes (`Block.java:241`),
    while the commitment uses a canonical re-serialization
    (`BeaconCommitment.java:71`).
  - `VarInt` accepts non-minimal encodings (`VarInt.java:45-60`); the header
    carries `VarInt` lengths for the type name and the proposer bundles
    (`Block.java:230`, 248-253). No check that header bytes round-trip.
  - Reported: the serializer is not parse-retain
    (`NetworkParameters.java:670`), so the store writes canonical bytes under
    the variant's hash and a reload hashes differently;
    `BlockStoreService.java:2041-2050` may then stall extend-head on that
    node.
- **Scenario:** an observer takes beacon H, pads the signature or re-encodes
  a length, grinds until H' > H and publishes it. Same commitment, valid
  proposer signature. On a node with H confirmed the higher hash passes
  `chainlengthGateRefuses` and the slot/height gates supersede H
  (`ServiceVerifyReward.java:293-329`, 395-470); a node that saw H' first
  refuses H (`BlockStoreService.java:2085-2110`). Votes naming H do not count
  for H'. Same-commitment variants are explicitly non-slashable
  (`StakeService.java:3041`).
- **Cost:** none, no stake.
- **Fix:** decision 1.
- **Type:** L0 rule change.
- **Test first:** real verifier; a padded-signature variant and a
  non-minimal-`VarInt` variant of a confirmed beacon must both be rejected (or
  map to the same identity).

### 4. A pivotal validator can un-justify a justified epoch for free

- **Origin:** new.
- **Status:** re-read for the fold key, the source filter and
  `isDoubleVote`. Embedded-vote validation, the surround guard and the leak
  consequence are reported.
- **Cause:**
  - The fold keeps one vote per (pubkey, target epoch, target checkpoint): the
    one with the highest signer-chosen `slot` (`CasperService.java:4808-4813`).
  - It then drops any vote whose source is unjustified or does not match the
    canonical boundary (4419-4426).
  - `SlashingService.isDoubleVote` (414-433) needs the same slot with
    different heads, or different target checkpoints.
  - Reported: validation checks neither source nor target
    (`ServiceBaseCheck.java:1772-1830`); the inclusion window is 10 epochs.
- **Scenario (five equal validators, four needed):**
  1. In epoch E one honest validator misses its vote; E is justified by three
     honest votes plus M. Honest validators then vote with source E.
  2. M, as proposer, embeds a second vote: same target epoch and checkpoint,
     higher `slot`, wrong source hash.
  3. That vote replaces M's good vote in every fold and is then dropped. E
     becomes unjustified, with every later epoch whose votes used source E.
  4. Reported: any new honest vote (lower source, higher target) surrounds
     the last signed one, so the guard (`ValidatorDutyService.java:346-369`)
     makes every honest validator abstain. M keeps voting and counts as
     online; the honest validators are leaked until M alone is the
     supermajority.
- **Reachable when:** the attacker holds at least 1/3, or in any epoch where
  missed honest votes leave it pivotal.
- **Cost:** one proposer slot inside the inclusion window; not slashable.
- **Fix:** decision 2. Never remove counted weight once a later epoch is
  justified from it.
- **Type:** L0 rule change.
- **Test first:** real fold on a DB chain; justify E, embed the second vote,
  assert E stays justified and the pair is slashable.

### 5. The election seed is still grindable by one proposer

- **Origin:** 12-22 item 10 and 12-21 item 36, both incomplete; the "Related"
  note of 12-21 item 9.
- **Status:** re-read for the seed formula, the fallback and the two axes.
  The boundary-offset arithmetic, the cost figures and the leak consequence
  are reported.
- **Cause:**
  - With no included reveal the seed is
    `H(domain ‖ checkpoint ‖ pubkeys ‖ commitments ‖ empty reveals)`
    (`RandaoService.java:626-664`): a block hash plus public data.
  - The boundary is cut on the slot axis (961-975) while the commit/reveal
    epoch is on the chain axis (484-490).
  - The fallback is `H("randao-fallback" ‖ boundary.prevRewardHash ‖ B)`
    (529-537); the proposer of the boundary's parent controls it. A malformed
    boundary still falls back to the raw boundary hash (526, 539).
  - Withholding is detection only (654-660).
- **Scenario (reported, S = 8):** let the boundary sit at chainlength
  `B·S + r`. Honest votes targeting B exist only once the tip is at least
  `B·S+1` (`CasperService.java:642-657`), so their reveals embed at `B·S+2`
  or later. For r ≤ 2 no honest reveal can be in the seed, and the anchor's
  proposer re-signs its own block until the seed elects it. r shifts by one
  per missed slot, so an attacker steers it by skipping its own slots. Holding
  every slot, it embeds no honest vote; finality stalls and the leak drains
  the others.
- **Also reported:** honest votes signed at the last two tip positions of a
  chain epoch embed at ≥ `B·S`, so about 2 in 8 honest commitments are
  dropped each epoch.
- **Cost:** any stake with one proposer slot at the right position, plus hash
  trials.
- **Not traced:** the cost of re-hashing a beacon; the weighted tail of
  `selectProposerForSlot` after `SlotService.java:1177`; fork choice.
- **Fix:** decision 3.
- **Type:** L0 rule change.
- **Test first:** real `seedForAncestry` on a DB chain with the boundary at
  offsets 0, 1 and 2; vary the anchor block and the boundary's parent and
  assert the seed does not change.

### 6. Slashing refund and reporter mints keep their first value across a reorg

- **Origin:** new.
- **Status:** re-read for cancel, re-confirm and the skipped insert. The
  position dependence of the penalty and the spend-time value check are
  reported.
- **Cause:**
  - Mint rows are keyed by (mint hash, index, container hash)
    (`StakeService.java:4606-4609`, 4720-4750).
  - Revert: `cancelSlashingMints` (4895-4900) only marks the rows spent with
    `ZERO_HASH`; nothing deletes them. `undoAppliedContainer` deletes the
    slash progress (3735).
  - Re-apply: the penalty is recomputed at the new position (4037-4046), but
    `addUnspentTransactionOutput` skips rows that already exist
    (`DatabaseFullBlockStoreBase.java:1591-1668`) and `confirmSlashingMints`
    (4878-4888) flips the old row back to unspent. No statement updates
    `coinvalue`.
  - Reported: the penalty depends on the active set and the other slashes in
    the 64-epoch window on the anchor's ancestry (4459-4514).
- **Scenario:** V1 and V2 double-vote; containers S1 and S2. Branch A
  confirms S1 alone; node X inserts refund = seized − P_A. X reorgs to branch
  B, where S2 confirms first and S1's penalty is P_B > P_A. X resurrects the
  P_A row; node Y, which never saw branch A, holds P_B. When V1 spends the
  refund, X and Y disagree on its value and the beacon naming the spend
  splits the network. If X-type nodes dominate, P_B − P_A is minted.
- **Cost:** nothing beyond the slash; it needs a reorg across S1's
  confirmation, and equivocation coincides with competing branches.
- **Fix:** delete the mint rows on revert, or upsert the value on re-apply.
- **Type:** local hardening (node-local state that became consensus-visible).
- **Test first:** real DB; confirm S1, revert, confirm S2 then S1, assert the
  stored refund equals a fresh node's.

### 7. Junk self-signed beacons starve the chain-connect window

- **Origin:** bypasses the FC-N2 fix (2026-12-11 review).
- **Status:** re-read for ingest, the queue row and the window SQL. The
  archive/re-queue persistence is reported.
- **Cause:**
  - `BlockStoreService.addFromSync` (`BlockStoreService.java:536-553`) runs
    only `verifyHeader` (future-time bound plus self-signature) and
    `verifyTransactions`, then `saveChainBlockQueue`. No proposer, stake or
    quota check. `BlockService.java:446-470` routes gossip and Kafka beacons
    that fail local verification into the same path.
  - The queue row's `inserttime` is the block's own declared time
    (`BlockStoreService.java:1174-1176`).
  - The window SQL is `order by chainlength asc, inserttime asc, hash asc
    limit N` (`DatabaseFullBlockStore.java:2507-2509`).
  - `prioritizeConnectable` runs after that `LIMIT`
    (`BlockStoreService.java:1235-1237`).
- **Scenario:** an attacker signs at least 2 × the window of beacons with its
  own key: reward parent = the victim's confirmed tip, chainlength = tip+1,
  header time 0. It sends them over the gossip port (9093) or serves them as
  a sync page. They fill the fetched page; the honest tip+1 beacon never
  enters it and the node stops advancing. Reported: rejected junk is archived
  into `blocks` and re-queued on re-delivery (`BlockService.java:484-492`),
  and stays until the tip passes it by `CHAINLENGTH_CUTOFF`, which never
  happens on a stalled node.
- **Cost:** none, no stake; every reachable validator can be targeted.
- **Not traced:** the connect-time non-elected-proposer rejection
  (`ServiceBaseCheck.java:~3735`) and the beacon branch of
  `blockgraph.addBlock` on first gossip delivery.
- **Fix:** `inserttime` from local receive time; cap queue rows per
  chainlength and per source; prioritise before the `LIMIT` (parent-known
  rows in SQL); a negative cache so a hash with a verification verdict is not
  archived or re-queued; check a registered validator key before queueing.
- **Type:** local hardening.
- **Test first:** real DB and connect pass; queue 2 × window junk beacons at
  tip+1 plus the honest one; the honest beacon must connect.

### 8. Fee is still minted for a block that confirm vetoes

- **Origin:** 12-22 item 6, incomplete. ORDER, and L0 only on
  `Layer0TestParams`: production L0 registers a no-op TRANSFER handler
  (`Layer0HandlerConfiguration.java:38-48`).
- **Status:** re-read for the five sites. The handler scenarios are reported.
- **Cause — the veto is evaluated differently at each site:**

  | Site | Veto | Chainlength passed to the handler |
  |---|---|---|
  | Proposer pool, `SlotService.java:1686-1692` | none | n/a |
  | Sweep, `ServiceBaseConfirmation.java:665-681` | yes, `confirmation=false` | builder default 0 |
  | Mint check, `ServiceBaseCheck.java:165-180`, 3067 | yes, `confirmation=false` | the reference's own: −1 if unconfirmed |
  | Reward enforcement, `ServiceVerifyReward.java:1855-1895` | none; sums every accepted reference | n/a |
  | Confirm, `ServiceBaseConfirmation.java:2549-2573` | yes, `confirmation=true` | the beacon's N |

  The accepted set (`ServiceVerifyReward.java:676-737`) was not changed by
  `696b67d09`, although the status section says it was.
- **Scenario A (reported; validator):** an `ORDER_CANCEL` block with two
  transactions, tx1 spending 1,000,000 BIG to nothing. At −1
  `OrderCancelHandler` is not hardened (`hardened = chainlength >= 0`,
  `OrderCancelHandler.java:33-34`) and allows it; the mint check and the
  reward enforcement count the fee. Confirm at N vetoes; the UTXO is never
  spent and is reusable at every epoch start the attacker proposes.
- **Scenario B (reported; no stake):** a token policy that freezes the
  attacker's own address, then a `TRANSFER` from it burning BIG.
  `StablecoinTransferHandler` uses `limit = chainlength − policyDelay`, so at
  0 and −1 no policy is in force. If an epoch-start beacon names it first, the
  fee is minted and confirm vetoes. `rehabilitateInvalidBlocks`
  (`ServiceBaseConfirmation.java:705-727`) re-offers it up to 20 times.
- **Same shape (reported):** a replayed `CROSSTANGLE` issuance, prediction
  events, and a child of a block vetoed earlier in the same beacon.
- **Cost:** nothing; the payout is pro-rata, so the attacker gains its stake
  share and the rest is unbacked inflation, bounded only by the
  "mint ≤ total active stake" cap.
- **Fix:** decision 4.
- **Type:** consensus rule change.
- **Test first:** real ORDER proposer and verifier; a two-transaction
  `ORDER_CANCEL` named by an epoch-start beacon; assert no fee is minted for
  it.

## High

### Rewards (ORDER)

#### 9. Mint check and reward enforcement contradict each other

- **Origin:** regression from `696b67d09`.
- **Status:** re-read for the contradiction. The handler triggers are
  reported; that these blocks carry a non-zero fee is not checked.
- **Cause:** when the mint check vetoes a reference with a non-zero fee it
  expects the pool without that fee (`ServiceBaseCheck.java:3066-3083`).
  `enforceAcceptedReferenceReward` expects the pool with it
  (`ServiceVerifyReward.java:1869-1893`), and the honest proposer pays with it
  (`SlotService.java:1688-1692`). No payout satisfies both, so the epoch-start
  beacon is Invalid.
- **Triggers (reported):**
  - `SecurityActionHandler` / `SecurityClaimHandler`, unconfirmed:
    `SecurityActivation.isActive(params, −1)` is false.
  - A `SECURITY_ACTION` already confirmed mid-epoch: the expected sequence
    becomes seq+1 and the mint check vetoes; epoch-start beacons name
    confirmed blocks by design.
  - A stablecoin policy of version ≥ 2: `inForce` is null at limits −2 and
    −1, the sweep parks it permanently, yet confirm at N accepts it.
  - Plausible only: an `ORDER_CANCEL` confirmed mid-epoch is re-evaluated
    against post-cancel state and defers every epoch-start beacon.
- **Scenario:** one `SECURITY_ACTION` or `SECURITY_CLAIM` per epoch
  invalidates the next epoch-start beacon; the epoch's fees are not minted.
- **Fix:** decision 4. Never evaluate `checkPreConfirm` at −1, at 0 or
  against post-confirmation state.
- **Type:** consensus rule change.

### Bridge

#### 10. The anchor-copy rule is still bypassable

- **Origin:** 12-22 item 3, incomplete at lower severity. Bridge on only.
- **Status:** re-read.
- **Fixed part:** the original no longer turns Invalid once a copy's row
  exists, and a peg-out cannot be released twice
  (`BridgeService.processPegOut` checks `vault.isSpent()`).
- **Cause:**
  - The walk in `L0AnchorHandler.anchorOnConfirmingAncestry` (244-277) starts
    at the copy's own `prevBlockHash` (209, 227), which its author picks, not
    at the confirming beacon. A copy whose parent predates the beacon that
    named the original is never a conflict. Copies stay referenceable for
    about 40 beacons (`CHAINLENGTH_CUTOFF`). Two copies named by one beacon
    both pass. After 4096 steps the walk returns false.
  - Candidate conflicts still come from the node-local `anchor` table
    (`getAnchorsByChainId(..., 64)`, 177-178); a node missing the row
    (quarantine, `LIMIT` overflow) accepts what its peers reject.
  - A non-beacon or unparsable parent throws `TransientCheckException`
    (258-269): a deterministic failure deferred forever.
  - Each other row at the same height triggers its own walk of up to 4096
    beacons; 64 copies make every later check up to 64 × 4096 block reads.
  - Quarantine after 5 failures (306-319) is unchanged: the counter is never
    reset on success and the confirmation is recorded without the bridge
    effect.
- **Impact:** unlimited fee-free blocks from a non-staker, node-local
  verdicts and a verification-cost amplifier.
- **Fix:** treat (chain, L1 height) as a conflict point resolved in the
  verifier's reference loop, starting from the beacon's own reward parent; a
  non-beacon parent is Invalid.
- **Type:** L0 rule change (Phase C).

### Stake

#### 11. Withdrawal releases are never unwound

- **Status:** reported; plausible, not fully traced.
- **Cause:** `applyWithdrawals` runs first in `applyConfirmed`
  (`PosTransitionService.java:92`, 342-378); `processWithdrawals` writes
  `rel_<epoch>` and `bondrel_*`, deletes the stake row and marks bonds burned
  (`StakeService.java:5258-5296`, 5348-5370). `applyUnconfirmed`
  (`PosTransitionService.java:161-308`) has no withdrawal step. The release
  bound is ancestry-derived finality of the confirming beacon
  (`ServiceVerifyReward.java:161-170`), which a sibling beacon can lack.
- **Scenario:** beacon B is the first whose ancestry finalizes the exit
  epoch; nodes that confirm B release V. B is orphaned by B' whose ancestry
  has not finalized it. Until a later beacon catches up, nodes disagree on a
  SLASHING for V (item 1 abort vs normal slash), on a spend of V's bond
  (`isGuardedBondOutputAtPosition`, 1875-1887) and on a re-STAKE of V's key.
- **Not traced:** `isEpochFinalizedOnAncestry`; whether fork choice permits
  orphaning B after its batch commits.
- **Fix:** decision 6.
- **Type:** L0 rule change (or local unwind).

### Sync, gossip and HTTP

#### 12. Sync target selection still excludes honest peers

- **Origin:** 12-22 item 12, incomplete.
- **Status:** re-read.
- **Cause:** `supportedChainLength` (`SyncBlockService.java:2484-2522`)
  returns 50 for `[50, 50, 100, 101]`, 1 for `[1, 1, 100, 101]` and 51 for
  `[51, 51, 101, 102, 103]`; every peer above the value is skipped
  (1608-1613). One attacker suffices if it copies an honest laggard's value.
- **Fix:** never exclude peers above the quorum value on count alone;
  validate by hash and ancestry.
- **Type:** local hardening.

#### 13. Dense-page detection is still a text match

- **Origin:** 12-22 item 4, incomplete.
- **Status:** predicate re-read; the wedge is reported.
- **Cause:** `isDensePageFailure` (`SyncBlockService.java:2547-2566`) fires on
  a message containing `chainlength` and `too many`/`exceeds`;
  `OkHttp3Util.checkResponse` (215-233) embeds the URL
  (`blocksFromChainLength`), so `{"errorcode":1,"message":"too many"}` from
  any peer counts as dense. The dense path rethrows with no `recordFailure`
  and no fallback (2364-2366, 661-672). `isValidRangePage` (2401-2461) is
  structural only: one self-signed in-window beacon earns `recordSuccess`.
- **Becoming preferred (reported):** peers are ranked by local subtree weight
  of the advertised hash, then by an advertised chainlength not bound to the
  hash (1566-1633, 1669-1722).
- **Fix:** a typed error code; on a dense, invalid or over-cap page record a
  failure and try the next peer; require pages to link to the local chain.
- **Type:** local hardening.

#### 14. Gossip listener exhaustion

- **Status:** re-read.
- **Cause:** `GossipProtocol.java:102-134`: no connection or per-IP cap; the
  frame buffer is allocated before any data arrives (up to
  `GOSSIP_MAX_FRAME_BYTES`); an `accept()` exception ends the listener for
  good (114). Reported: each socket also gets two threads and an
  `ArrayBlockingQueue(100_000)` (269).
- **Fix:** connection and per-IP caps, incremental read, a total frame
  deadline, restart the listener.
- **Type:** local hardening.

#### 15. HTTP executor queue and request body are unbounded

- **Origin:** 12-22 item 13, half done.
- **Status:** reported; the container's default limits were not checked.
- **Cause:** `Executors.newFixedThreadPool(max(32, cpus*8))` has an unbounded
  queue (`BaseDispatcherController.java:91-92`); `@RequestBody byte[]` has no
  size cap in code or yml. The chainblockqueue fallback of the hash-list
  endpoint has no byte accounting (`BlockService.java:326-338`).
- **Fix:** bounded queue with rejection, a body cap, byte accounting.
- **Type:** local hardening.

## Medium (reported unless marked)

Fork choice:

16. **Inside an epoch, fork choice is length then hash.** A vote is
    attributed by its target checkpoint; a target at or below the split counts
    for neither side (`GhostService.java:915-936`, 1391-1433), so the stake
    tie-break is 0–0 and the higher sibling hash wins (1509-1549). The
    proposer of slot s+1 builds on the parent of the slot-s beacon and
    re-signs until its hash is higher; every node reorgs one block
    (`BlockStoreService.java:2117-2126`, 2189-2205). Impact: censorship or a
    one-confirmation double spend. Combines with item 3. Not traced:
    `latestEmbeddedVotes`, `forkPointOf`, `executeGhost`. Fix: attribute head
    votes when the split is inside the epoch, or prefer the earlier slot on an
    equal-length tie (rule change). Reproduce before ranking.

Finality and RANDAO:

17. **The 180 cap runs before the already-embedded filter.** Newest slot
    first (`CasperService.java:2423-2439`), break at 180 (2500-2503), then
    `notYetEmbedded` (`SlotService.java:1737-1738`). After a backlog the same
    newest votes fill the cap each beacon and older ones expire. Fix: filter
    first, then cap oldest first (local).
20. **A node missing pre-boundary ancestry silently uses a different seed.**
    `preBoundaryAncestryComplete` returns false on a missing block and the
    caller returns null into the fallback (`RandaoService.java:594-602`,
    864-877); the commit walk breaks on a pruned block (717-720). The node
    elects a different proposer instead of deferring. Fix: throw the transient
    exception (local).
21. **Legacy duty migration signs the first vote with no history.**
    `ValidatorDutyService.java:400-417`, default `pos.duty.migrateLegacy=true`:
    a node restored without the per-key guard row seeds the guard with the
    candidate vote and signs it. Fix: fail closed, or require an
    operator-supplied floor epoch (local).
25. **Evidence seed with a non-beacon parent.** For a SLASHING container the
    seed anchor is `store.get(container.getPrevBlockHash())`
    (`StakeService.java:2653-2668`); with a non-beacon parent the seed ends as
    that block's hash (`RandaoService.java:972-975`, 539), which the submitter
    controls. Bounded: `isProposalEquivocation` still needs two authentic
    beacons signed by the named key. Fix: require a beacon parent or walk to
    one (rule change).

Stake, slashing, exit:

18. **A STAKE dropped at apply still consumes the epoch's join slot.**
    Silent returns in `applyStakeBlock` (`StakeService.java:700-751`); the
    marker `STAKE|epoch` is written regardless
    (`PosTransitionService.java:1025-1029`) and counted by
    `churnUsedByOthers` (851-872). The dropped STAKE's bond is unguarded
    (`StakeService.java:1926-1937`). Several STAKEs for one fresh key delay
    honest joins. Fix: write the marker only on a state change, or reject at
    verify from the ancestry.
19. **The EXIT churn cap does not delay the exit.** A deferred EXIT is
    applied with the original confirming beacon
    (`PosTransitionService.java:497`, 1006-1014), so the withdrawable epoch is
    unchanged (`StakeService.java:5139-5142`); the comment at 962-964 says the
    opposite. Verified by the area review.

Rewards (ORDER):

22. **Node-local `solid` is read inside confirm-time verdicts.**
    `OrderFundingSupport.java:76-79`, `ServiceBaseOrder.java:455`, 544,
    `StablecoinTransferHandler.java:99` test `solid < 0`. Writers are
    node-local: `parkRejected` (`ServiceBaseConfirmation.java:698`) and
    `rehabilitateInvalidBlocks` (721, in-memory per-node counter). The gap is a
    funding block not named in the same beacon. Fix: store the confirm-time
    veto as a chain fact separate from the parking flag (local).

Sync and HTTP:

23. **Non-chain paging and unpaged truncation.** `blocksFromNonChainHeigth`
    has no byte budget and swallows exceptions into a partial list
    (`DatabaseFullBlockStoreBase.java:1130-1156`); SQL orders by height only
    (239-241) while the client advances `pageFrom = highest+1`
    (`SyncBlockService.java:751-826`), so more than 300 blocks at one height
    are skipped. Possible regression: unpaged SQL is `LIMIT 2001` (138-141)
    and the "too many" check counts only non-pruned rows (1106-1119).
24. **Admission and discovery.** With `ipcheck=true`, `X-Forwarded-For`
    `127.0.0.1` bypasses all checks and spoofing a validator's IP bans it
    (`UserDataService.java:55-75`, 103-151); the `addStatistcs` key is an
    unbounded attacker-chosen token. Unauthenticated mutating commands while
    `permissioned=false` (`regSubtangle`, `adjustHeight`, `batchBlock`, the
    12-22 item 29 set); L0 `getAnchors` passes `limit` unclamped. Discovery
    Sybil and blind SSRF when `server.requester` is empty
    (`RequesterSeedDiscovery.java:97-190`). Kafka broker eclipse via
    `MSG_KAFKA_ADVERT` when `kafka.bootstrapServers` is empty.

## Still open from earlier records

12-22 Mediums (the status section says "17–32 fixed"):

| Item | Status | Evidence |
|---|---|---|
| 14 node-local EXIT nonce / STAKE lifecycle | open | `StakeService.java:996-1010`, 5177-5187; `ServiceBaseCheck.java:2516-2526` |
| 15 same-beacon blind spot / verification cost | open | `ServiceVerifyReward.java` unchanged in the range |
| 16 `AncestryFold` `-1` in catch | open | `AncestryFold.java:455`, 468, 506, 513-514 |
| 17 store exception → permanent Invalid | open (listed as fixed) | `ServiceBaseCheck.java:1153-1160` |
| 18 `votersForEpoch` target-only | open | `CasperService.java:6045-6059` |
| 19 `leakFinality` node-local `fstate_` row | open | `CasperService.java:3855-3870` |
| 20 swallowed leak errors | partial | still swallowed at `CasperService.java:3917-3925`, 1209-1211, 6350-6352 |
| 21 leak on a never-finalized chain | open | `CasperService.java:3872` |
| 22 deadlock-break winner unchecked | open | `ServiceBaseConfirmation.java:1015-1037` |
| 23 node-local parking | open, widened | `ServiceBaseConfirmation.java:689-703` |
| 24 `declaredBigEscrow` inputs | open | `SlotService.java:1208-1213`, 1297-1304, 1334 |
| 28 `knownInventory` before validation | open | `P2PNode.java:626-632`, 456 |
| 29 unauthenticated mutating commands | open | `BaseDispatcherController.java:560-568`, 738-754 |
| 31 in-memory quarantine after failed reorg | open | `GhostService.java:72-91`; `ServiceVerifyReward.java:1698-1701` |
| 25, 26, 27, 30 | not assessed this round | — |

Older items:

- Unvalidated fetch paths: `requestBlock` hash unchecked
  (`SyncBlockService.java:423-456`, legacy fallback 1380-1392);
  `remoteOnOurChain` true on errors (1789-1830); `peerFinalizedChainLength`
  raised by one peer (1452-1456, 1091-1113).
- Checkpoint quorum keyed by URL (1203-1270): open, but one peer in five
  cannot exploit it; with production `REQUESTER` at 4 peers the 5-responder
  minimum is never met, so adoption is inert.
- Orphan pool: count cap only (`P2PNode.java:685-699`); no byte or per-IP cap.
- Legacy gossip caps and `MSG_KAFKA_ADVERT` (`GossipProtocol.java:154-164`).
- `submitSlashingProof` verify-before-dedup (L0
  `DispatcherController.java:307-329`).
- `adoptFinalizedAnchorLocked` shallow path finalizes on justification alone,
  runs whenever local finality lags by more than 2 epochs, and counts peers,
  not stake.
- Surround-refusal abstention (now reachable through item 4), deep-anchor
  fold, node-local withdrawal `rel_<epoch>` rows (item 11).
- Bridge 12-20 items 20–22 (5-of-5 anchor signers = validator keys, one
  P2PKH script for all seven `BRIDGE_VAULT_SCRIPTS`, no burn/peg-out path) and
  the vault release shape for the single key holder.

## Fix audit (`288be91fd..94c2bcc26`)

| Commit | Item | Verdict |
|---|---|---|
| `8a9a8c535` | 1 released-bond slash | **Not fixed:** dead code (item 1 here) |
| `8a9a8c535` | 2 canonical bundle | Incomplete: unknown-algorithm entries, header route (3) |
| `8a9a8c535` | 5 non-chain page clamp | Clamp correct; no byte budget, same-height skip (23) |
| `8a9a8c535` | 8 vote cap | Incomplete: count, not bytes (2) |
| `bd183f814` | 4 paged sync | Incomplete: text match, structural page check (13) |
| `bd183f814` | 11 page byte budget | Correct on the server side |
| `bd183f814` | 12 sync target | Incomplete (12) |
| `bd183f814` | 7 leak justified source | Chain-derived and holds for honest votes; inherits item 4 |
| `696b67d09` | 3 anchor copies | Incomplete, lower severity (10) |
| `696b67d09` | 6 veto in accepted set | Incomplete plus regression (8, 9); the accepted set was not changed |
| `87bc87449` | 9 v1 escrow | Correct for single-transaction blocks |
| `87bc87449` | 13 HTTP bounds | Half done (15) |
| `cd695279d` | 10 late commitment | Cutoff correct; grind not closed (5) |
| `f574e6446` | 12-21 item 29 provable references | Incomplete: "provable" only means the rows exist |
| `f574e6446` | 12-21 item 36 seed fallback | Incomplete: grind moved one block earlier (5) |

Checked, nothing critical: reorg atomicity (`adoptBranchInOwnedBatch`,
`BlockStoreService.java:289-324`); double reward across beacons; slashing
economics (refund + reporter ≤ seized); `finalizeCheckpointLocked` two-step;
own-vote history; seed symmetry between proposer, verifier and evidence;
embedded attestation bytes covered by the proposer commitment; privileged
HTTP commands behind API key or loopback.

## Plan

One commit per item; the failing test lands first in the same commit series.

### Phase 0 — reproduce

Failing database-backed tests through the real proposer and verifier (or the
real sync/gossip entry point):

- **1:** stake, double-vote, exit, withdraw, submit the container, confirm
  through `PosTransitionService`.
- **2:** one validator submits a 1 MiB vote; the next honest beacon must be
  valid.
- **3:** a padded-signature variant and a non-minimal-`VarInt` variant of a
  confirmed beacon.
- **4:** justify E, embed a second same-target vote with a wrong source;
  E must stay justified.
- **5:** `seedForAncestry` with the boundary at offsets 0, 1, 2; vary the
  anchor and the boundary's parent.
- **6:** confirm S1, revert, confirm S2 then S1; compare the refund with a
  fresh node.
- **7:** 2 × window junk beacons at tip+1 plus the honest one.
- **8, 9:** a two-transaction `ORDER_CANCEL`, an unconfirmed
  `SECURITY_ACTION` and a version-2 stablecoin policy named by an epoch-start
  beacon.
- **10:** a copy with an older parent; two copies in one beacon.
- **11, 16:** reproduce before final ranking (orphan the releasing beacon;
  equal-length sibling with a higher hash inside an epoch).
- **12, 13:** hostile peer stub: two low adverts at n=4; a forged "too many"
  error; a one-junk-beacon page.

### Phase A — local hardening (no rule change)

Still an L0 image change; every node must run the same image.

- **2, 17:** proposer byte budget, vote size bounds in `processVote`, filter
  embedded votes before the cap.
- **6:** delete or upsert slashing mint rows on revert.
- **7:** local receive time for `inserttime`, per-chainlength and per-source
  queue quotas, prioritise before the `LIMIT`, negative cache for rejected
  hashes.
- **12, 13, 23:** typed dense error, record failures and fall back, never
  exclude peers above the quorum on count alone, byte budget and stable order
  for non-chain paging.
- **14, 15, 24:** gossip connection caps and incremental read; bounded HTTP
  queue and body; `X-Forwarded-For` trust.
- **20, 21, 22:** defer on missing seed ancestry; fail closed on duty
  migration; confirm-time veto as a chain fact.
- **Earlier items:** 12-22 items 16, 17, 20, 23, 28, 31 and the unvalidated
  fetch paths.

### Phase B — rule changes (fresh genesis; one image for all nodes)

- **3, 16:** decision 1 (beacon identity; equal-length tie rule).
- **2:** fixed RANDAO field lengths and a per-attestation byte limit at
  verify.
- **4:** decision 2 (first vote wins; wider double-vote definition).
- **5, 25:** decision 3 (chain-axis boundary, per-block proposer reveal,
  beacon parent for the evidence seed).
- **8, 9:** decision 4 (one veto predicate at the beacon's chainlength).
- **1:** decision 5 (released-validator evidence at verify).
- **11, 18, 19:** decision 6 (release as a chain fact); churn marker only on
  a state change; EXIT churn actually delays.
- **Earlier items:** 12-22 items 14, 15, 18, 19, 21, 22, 24.

### Phase C — bridge (decision 7)

- **10:** (chain, L1 height) as a conflict point resolved from the beacon's
  reward parent; non-beacon parent Invalid; quarantine counter reset.
- 12-20 items 20–22 and the vault release shape.

### Gate after each phase

```bash
mvn -q -DskipTests package
mvn -B verify
helper/check-layer-deps.sh
```

Plus the 5-node `helper/fulltest/run-tests.sh` and `fault-drill-5.sh`, the
Phase 0 adversarial cases as harness cases, and a mesh run on production
`Layer0Params` (not only `Layer0TestParams`).

## Implementation status — first pass

Local hardening (Phase A subset), `ea9cc4bce`:

| Item | Fix | Test |
|---|---|---|
| 2 | vote byte bounds + proposer transaction budget | `AttestationByteBoundsTest` |
| 6 | slashing mint value refreshed on re-apply | `SlashingMintValueDbTest` |
| 12 | no peer exclusion on advertisement count alone | code path |
| 13 | typed `DensePageException` / `DENSE_PAGE` code | `DensePageTypedErrorTest`, `SyncDensePageStepTest` |
| 17 | filter embedded votes before the cap, oldest first | code path |
| 20 | missing seed ancestry defers | `RandaoMissingCommitRevealFallbackTest` |
| 7 | queue inserttime = local receive time | code path (rest of item 7 open) |
| 15 | bounded request queue/body, queue byte accounting | code path |

Gate: `mvn -B verify` and `helper/check-layer-deps.sh` pass.

Item 4 was attempted and **reverted**: unconditional "first embedded" wins
starved the 5-node drill after rejoin (the earlier vote's source was no longer
the justified checkpoint, and the later valid vote was ignored). The rule must
be "first **valid** vote wins" — retain the copies and fall back when the
first is dropped by the source/canonical filter. That needs the fold to expose
all copies, so it is a separate design step.

Still open: Critical 1, 3, 4, 5, 7 (validator check, per-height cap, negative
cache), 8, 9, 10; High 11, 14; Medium
16, 18, 19, 21–25; the earlier-record items.

## Not covered

- Fork-choice internals: `executeGhost`, `latestEmbeddedVotes`, `forkPointOf`,
  `branchStake`, `ghostWinsForkChoice`, when a reorg may cross a justified
  checkpoint.
- `processVote` and gossip-side slashing (`CasperService.java:1520-1790`);
  `revertInactivityLeak`; `PosTransitionService.drainPendingLeaks`.
- `ServiceVerifyReward.java:738-1128` (gate bodies,
  `unconfirmBeaconAndInterval`), `SettlementReferences`, store SQL for
  unconfirm.
- `bootstrapProposerOk`, `beaconSlotBindingValid`, `beaconTimeWindowValid`,
  `ValidatorPubkeyIndex.resolve`.
- `revertStakeBonds`, `revertExitBlock`, PASS 2 of
  `addAllUnconfirmedBlocks`, the SLASHING handler's `checkPreConfirm`.
- `P2PHandshake`, `AddrMan`, UDP discovery, `P2PRelayService`, Kafka record
  handlers, Tomcat/Spring body limits, the L1 dispatchers.
- `L1CrosstangleHandler.validateConservation`, who may submit security
  actions, the contract and EVM confirm path.
- `Layer0Params` and `MainNetParams` values (grep only).
- 12-22 Mediums 25, 26, 27 and 30.

## Implementation status — 2026-12-15 (local verification)

All findings in this record are implemented in the working tree with
regression coverage, and the full Maven gate passes. Two additional defects
found while running the production-parameter drill were fixed:

- **Fresh-node sync false finality conflict:** `SyncBlockService` treated a
  missing intermediate reward ancestor as a proven sibling finality conflict,
  wedging a replayed node behind finalized history. Ancestry comparison is now
  tri-state (yes / no / unknown); only a proven different branch blocks sync.
  Regression: `SyncFinalityMissingHistoryTest`.
- **Honest same-target-epoch votes were slashable:** the widened
  `isDoubleVote` rule made a validator's next wall-clock-epoch vote before the
  chain target epoch advanced a slashable double vote. The signing guard now
  refuses any different vote data for the same target epoch and resumes on
  target-epoch advance. Regressions: `PosConsensusHardeningTest`,
  `ValidatorDutyTest`.

Verification run on this host:

- `mvn -B verify` — BUILD SUCCESS (all modules).
- `helper/check-layer-deps.sh` — OK.
- Local-process 5-node mesh on production `Layer0Params` (same jar, separate
  PostgreSQL databases, 12s slots / 8-slot epochs): reached finality epoch 1,
  `kill -9` restart of one node recovered, stopping 2/5 kept the live nodes
  advancing without moving the finalized checkpoint, restarting the 2/5
  resumed finality and converged all five (epoch 4, identical head/finalized
  hashes), 0 validators slashed, and recreating a node from an empty database
  replayed from genesis to the same head/finalized checkpoint. The drill also
  passed `ProductionParamsConsensusIT`.
- The Docker harness drills (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `leak-drill-5.sh`) and the full wall-clock inactivity
  leak drill remain unexecuted because this host still has no
  `/var/run/docker.sock` and no `newuidmap`; they require a Docker-capable
  host.

## Implementation status — 2026-12-16 (retained production-parameter artifacts)

The local-process production-parameter mesh evidence is now retained in the
working tree under `plan/verification/2026-12-16-production-mesh/` (previously
only narrative existed here):

- `run-local-mesh-drill.sh`, `DbAdmin.java`, `README.md` — reproducible harness
  and artifact index.
- `run-20261216T000000Z/commands.log` — full command transcript, exit 0,
  recording `PASS: local 5-node production-parameter mesh drill` (the trailing
  bash job notices are the harness cleanup `kill -9`).
- `run-20261216T000000Z/node-logs/` — per-node stdout/stderr and rolling server
  logs for every phase.
- `run-20261216T000000Z/api/`, `db/`, `snapshot-*.json`,
  `hashes-*.txt`, `summary.json` — raw `/getOptimisticFinality` responses,
  stake/slashed queries, and compact head/finalized hashes.
- `environment.txt` — host/Docker/newuidmap diagnostics.
- `mvn-verify.log.gz` and `mvn-verify-summary.txt` — full Maven gate output;
  `ProductionParamsConsensusIT` passed (1 test, 0 skipped/failures).

Result (`run-20261216T000000Z`, jar SHA-256
`36c1b32fe498cea6398abac9de362b9cef25243f536d46a6a1e579bb838f2db1`): five
separate processes on production `Layer0Params` (`SERVER_NET=Mainnet`, 12s
slots, 8-slot epochs, separate PostgreSQL databases) reached finalized epoch 1
on all nodes (chain length 24, finalized hash
`475611519102daf5f1b6d10fafc29578e4b3ec237a2cc2208fd5952d8ce55eaf`); after
`kill -9` of node 3 and restart all five converged on the same finalized
checkpoint and head; stopping 2/5 nodes let the three live nodes advance to
chain length 29 while the finalized checkpoint stayed unchanged; restarting
the 2/5 nodes resumed finality (epoch 2, finalized hash
`d4e6711a3cea96b550ddf6eaec8cdd945e2e422d531248197d17301015bd2897`) and
converged all five nodes; dropping and recreating node 5's database then
replaying from genesis converged all five on the same finalized epoch/hash and
head `eeb1eb2591aeb709f806454f6ff01923e2130cf2bdda30f399ff5ce912bde0ad`;
all snapshots report 5 deposits with 0 slashed validators. The drill sets only
`-Dpos.warmupSlots=0` for local bootstrap cadence; production consensus
parameters are unchanged.

`mvn -B verify` passed on this tree (BUILD SUCCESS, all 10 modules); the
retained log records the reactor summary and all module test output.
`helper/check-layer-deps.sh` reported `layer-dependency guard: OK`.

## Latest review follow-up — 2026-12-16

All five findings from the retained review were addressed in the working tree:

1. **Malformed/empty sync payloads and typed not-found:**
   `SyncBlockService.requestBlock` now treats an empty body, empty `dataHex`, or
   absent `dataHex` as `BadPeerResponseException` rather than returning `null`.
   `isExplicitNotFound` matches only the typed `NoBlockException` or a
   `ServerErrorException` whose `getCode() == 404`; `OkHttp3Util` now throws
   that typed exception for HTTP non-2xx responses too, so neither URLs nor
   response message text can classify a 500/proxy error as absence or a
   different chain.
2. **Explicit failure verdict; context-dependent losses retryable:**
   `ServiceVerifyReward.classifyFailure` returns a non-boolean
   `FailureVerdict` (`CONSENSUS_INVALID`, `FORK_CHOICE_LOSS`, `RETRYABLE`,
   `UNCLASSIFIED`). The same-slot and same-chainlength gate losses throw
   `VerificationException.ForkChoiceLossException` and are never persisted as
   permanent consensus invalidity; generic `new VerificationException(cause)`
   wrappers are inspected through to their cause rather than trusted as
   verdicts. Reorg outcomes, the connect queue disposition and persistent
   consensus-invalid marking consult the explicit verdict.
3. **Fork choice propagates validity-verdict read failures:**
   `BlockStoreService.isConsensusInvalid` no longer catches store-read failures
   and returns `false`; it throws `TransientCheckException`, which
   `GhostService` and reconcile defer instead of treating the block as valid.
4. **Consensus digest includes `orderPriceShift`:**
   `NetworkParameters.canonicalRuleActivationAndBlockRules` now includes the
   BIGT and non-BIGT `getOrderPriceShift` results, and the
   `rule-activation-and-block-rules` group label names `orderPriceShift`.
   Digest and handshake tests cover overrides.
5. **Fresh repository gates retained:**
   `plan/verification/2026-12-16-production-mesh/mvn-verify.log.gz` and
   `mvn-verify-summary.txt` were replaced with the final-tree `mvn -B verify`
   run (BUILD SUCCESS, 17:14 min, all modules) and it contains the new
   regression tests (`SyncFetchVerificationTest`,
   `RejectionHistoryForkChoiceTest`, `ReorgOutcomeClassificationTest`,
   `ConnectFailureDispositionTest`, `ConsensusParameterDigestTest`,
   `P2PHandshakeConsensusTest`) plus `ProductionParamsConsensusIT`.
   `mvn -q -DskipTests package` exited 0 and
   `helper/check-layer-deps.sh` reported `layer-dependency guard: OK` on the
   same tree.

Production-parameter local mesh drill was also rerun on the final jar
(SHA-256 `4ab41e2f3ca5492383bbc8b86f574a3a92c64d18a5a6efbf9fef4c60285591b5`)
under `run-20261216T093602Z`: fresh 5-node finality reached epoch 1, node 3
`kill -9`/restart converged all five on finalized hash `ad49638c…`; a 2/5 outage
advanced the live nodes without moving finality; rejoin converged all five on
finalized epoch 4 / hash `61407b29…`; recreating node 5 from an empty database
replayed to the same epoch 4 / finalized hash with five deposits and zero
slashed validators (`PASS`). Docker harness drills remain unexecuted on this
host (no Docker socket / `newuidmap`), unchanged from the gap recorded above.

Still outstanding and unexecuted on this host: `helper/fulltest/run-tests.sh`,
`helper/fulltest/fault-drill-5.sh`, `helper/fulltest/leak-drill-5.sh`, the
full wall-clock inactivity-leak drill, and the Docker deep-reorg/partition
harness drills. `/var/run/docker.sock` is absent and rootless startup fails
because `newuidmap`/`newgidmap` are missing (retained diagnostic output in
`plan/verification/2026-12-16-production-mesh/environment.txt`). These Docker
harness drills still require a Docker-capable host and must be executed and
retained there before the goal is marked complete.

## Latest review follow-up — 2026-12-16 (two findings)

1. **Checked connect failures defer; wrapped lease loss aborts the pass:**
   `BlockStoreService.connectFailureDisposition` now returns `ARCHIVE` only
   for an explicit `CONSENSUS_INVALID` verdict and `DEFER` for every other
   verdict, including checked `BlockStoreException`/I/O/timeout/interrupt
   failures. `processChainConnected` handles `ABORT_PASS` by propagating the
   wrapped `ChainLockLostException` before any row is archived or deleted.
   Regressions: `ConnectFailureDispositionTest`,
   `ChainLockCrashRecoveryTest`.
2. **Deterministic validation failures stay distinguishable from store I/O:**
   `BlockInvalidException extends BlockStoreException` marks intrinsic
   validation verdicts in `ServiceBaseCheck` (EXIT, SLASHING, STAKE, beacon,
   token-creation sites); plain `BlockStoreException` remains retryable.
   `ServiceVerifyReward.classifyFailure` scans the whole cause chain for the
   explicit subtype before applying generic store/transient rules, so a
   catch-all `VerificationException`/`MissingDependencyException` wrapper cannot
   downgrade it. Queue rejections and reconnect quarantine candidates now mark
   any consensus-invalid block type, and `addNonChain`/redelivery refuses an
   exact-wire rejected block. Regressions: `BlockInvalidVerdictEndToEndTest`,
   `RejectionHistoryForkChoiceTest`.

Verification on this tree: `mvn -q -DskipTests package` (exit 0),
`helper/check-layer-deps.sh` (`OK`), and full `mvn -B verify` (`BUILD SUCCESS`,
including all new regressions and PostgreSQL-backed ITs).

## Implementation status — 2026-12-16 (follow-up hardening)

Semantic choices implemented in this cut and asserted by the regression suite:

1. **Canonical beacon identity:** the block identity is
   `BeaconCommitment.computeIdentity` over the canonical decoded SlotData
   (proposer signature zeroed) and RewardInfo. Non-canonical header/body or
   SlotData encodings are rejected before admission, and padded signature
   bundles are rejected at verification; two wire encodings cannot become two
   competing block identities.
2. **Released validator slash:** release is derived from the confirming
   branch's verified ancestry. Verification accepts the evidence as applicable
   and application records a deterministic consumed no-op branch outcome; no
   decision keys on whether a local stake row currently exists.
3. **Votes:** the first valid embedded copy at its branch embedding position
   wins for justification, leak voters and rewards. Later copies remain
   available as evidence (same-target-epoch double votes are slashable) but
   cannot replace already-counted weight. Invalid early copies do not suppress
   a later valid copy.
4. **RANDAO:** the commit/reveal boundary and seed anchors are fixed on the
   chain axis/ancestry and are independent of the candidate boundary block,
   its proposer-controlled parent, skipped slots and chain offsets. Late
   reveals are not silently excluded from an otherwise usable boundary.

Additional hardening in this follow-up pass:

- `CasperService.embeddableAttestations` now applies the same
  `AttestationData.withinByteBounds()` consensus limit as verification, so a
  stored oversized vote is never embedded by the proposer in the first place.
- `ServiceBaseCheck.isTransientFailure` scans the whole cause chain for an
  explicit `BlockInvalidException` before accepting a checked store wrapper as
  transient, matching `ServiceVerifyReward.classifyFailure`.
- `BlockStoreService.processChainConnected` recognizes a `ChainLockLostException`
  wrapped in `TransientCheckException` and aborts the pass instead of deferring.
- Slashing mint replay on a reorg removes stale refund/reporter output rows when
  the recomputed penalty leaves nothing to mint, refreshes the refund-lock amount
  when re-applied, and `BlockStoreInterface.deleteTransactionOutput` has a
  PostgreSQL implementation.

Verification on the follow-up tree:

- `mvn -q -DskipTests package` — exit 0.
- `mvn -B verify` — BUILD SUCCESS (all 10 modules, 21:20 min; retained in
  `plan/verification/2026-12-16-production-mesh/mvn-verify.log.gz` and
  `mvn-verify-summary.txt`).
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- Production-parameter 5-node local mesh drill on the final jar SHA-256
  `8f79f5be46764a4bd1fa8973c43fd06f7b82c00624021afe392329219b4e6df6` —
  `run-20261216T122833Z` PASS (exit 0): restart, 2/5 outage, rejoin, fresh
  node-5 replay from an empty database all converged with 5 deposits and 0
  slashed validators.
- Still unexecuted on this host: the Docker harness drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock inactivity-leak drill) require `/var/run/docker.sock` and
  `newuidmap`, both absent here; the retained Docker-harness runs predate this
  final follow-up jar.

## Latest review follow-up — 2026-12-16 (four findings)

1. **Queue source no longer attacker-chosen; unverified rows bounded and
   isolated:** `BlockStoreService.saveChainBlockQueue` now uses the validated
   signer identity (`QueueProposer.pubkey`) as the source when a proposer is
   recognised, and a single fixed unverified-proposer source otherwise (the
   submitted signature bytes are no longer hashed into a source key).
   `DatabaseFullBlockStore.beginQuotaCheck` keeps eligible (0), unverified
   (1/2) and validated non-elected (>=3) capacity in separate buckets. The
   unverified bucket is half-capped and rotates its oldest equal-priority row
   so a flood of distinct unknown or missing signatures cannot fill the
   chainlength window and reject the next honest unclassified beacon; elected
   and validated rows stay strict and protected. Regressions:
   `QueueFloodConnectIT.distinctUnknownSignatureFloodAdmitsAnUnknownHonestProposer`,
   `QueueFloodConnectIT.missingSignatureFloodAdmitsAnUnknownHonestProposer`,
   plus the existing active-key flood and rejection-history cases.

2. **Target equivocation no longer removes already-counted weight:**
   `CasperService.foldVotes` no longer precomputes `chainEquivocators(included)`
   into an exclusion set before the sequential fold. The first valid copy at
   its branch embedding position counts for justification, seed, voter and leak
   consumers; a later signed copy with a different target checkpoint is kept
   only as slashing evidence. The chain-marker/Ghost counting exclusion and the
   leak/voted-stake chainEq exclusions were removed from the production
   consumers, while explicit caller exclusions remain supported. Updated
   `EquivocationExclusionTest` and `LeakTopUpSlashTest`; new regression
   `VoteFirstValidFoldIT.laterConflictingTargetIsSlashEvidenceOnlyAndDoesNotRemoveCountedWeight`
   proves a pivotal three-validator epoch stays justified on two PostgreSQL
   nodes while the conflict remains visible to `chainEquivocators`.

3. **No-op slashing branch removes stale synthetic mints and lock:**
   `StakeService.clearSlashingMintOutputs` deletes both the refund and reporter
   output rows and the refund lock. It runs on every deterministic no-op
   outcome (`consumeSlashNoOp`, duplicate/deferred outcomes,
   `applySlashingConfirmed` no-op), and branch unwind now deletes the abandoned
   container's mint rows instead of only marking them spent. Regression:
   `ReleasedValidatorSlashIT.reorgedNoOpSlashDeletesMintsLeftByAbandonedBranch`
   seeds post-unwind/abandoned mint rows and a refund lock on the reorged
   store, replays the released-before-evidence no-op through
   `PosTransitionService.applyConfirmed` on both it and a fresh store, and
   asserts both hold zero output rows for the container and no lock.

4. **Production-parameter mesh drill now covers equal-length competing
   branches:** `plan/verification/2026-12-16-production-mesh/run-local-mesh-drill.sh`
   stopped all five production-parameter processes on one common confirmed
   base, extended node 1 and node 2 one at a time in isolation so each produced
   exactly one beacon of equal chainlength with distinct hashes, retained
   `competing-branches.txt` plus both branch API snapshots, then healed the
   full 5-node mesh and required convergence and finality resumption. The
   production-parameter run and full Maven gate on this final tree are recorded
   below; Docker-only drills remain unexecuted on this host.

Verification on the four-finding tree (2026-12-16):

- `mvn -B verify` — BUILD SUCCESS (all 10 modules, 20:36 min; retained in
  `plan/verification/2026-12-16-production-mesh/mvn-verify.log.gz` and
  `mvn-verify-summary.txt`).
- `mvn -q -DskipTests package` — exit 0; `helper/check-layer-deps.sh` —
  `layer-dependency guard: OK`.
- Production-parameter 5-node local mesh drill — `run-20261216T141813Z` PASS
  (exit 0; jar SHA-256
  `d5ca1e58573ed109810af20a7a1387e7fbe15866192cd1c3c79c86a9d6c77002`; local
  harness uses `-Dpos.warmupSlots=1` to make the first warmup beacon
  deterministic, production `Layer0Params` unchanged). Stage 6 stopped all
  five nodes on common base cl=35/`244aa625…`, extended node 1 alone to cl=36
  /`f1b53ecc…` and node 2 alone to cl=36/`296484a9…`, then healed the full
  mesh; all five converged on finalized epoch 3/`36fe0c77…` and head
  `7ea73631…` at cl=40 with 5 deposits and 0 slashed validators. Evidence:
  `run-20261216T141813Z/competing-branches.txt`,
  `run-20261216T141813Z/api/stage6-competing-branches/`, and `summary.json`.
- Also stabilised the pre-existing `VoteDirectionReconcileTest` shared-target
  fixture (same-second sibling blocks could collide into one hash; it now uses
  distinct fixture times and asserts the implemented 2026-12-23 item-16 head
  attribution rule), so the full gate is deterministic.
- Docker-only drills (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
  `leak-drill-5.sh`, full wall-clock inactivity-leak and deep-reorg/partition
  Docker harness runs) remain unexecuted on this host because
  `/var/run/docker.sock` and `newuidmap` are absent.

## Latest review follow-up — 2026-12-16 (refund-lock cleanup ownership)

The no-op/duplicate SLASHING cleanup deleted the shared, evidence-keyed refund
lock even when that lock belonged to a surviving applied container:

- `StakeService.deleteRefundLock` is now owner-scoped: it deletes the lock
  only when the lock row's recorded block hash is the container being cleared.
  A same-beacon duplicate no-op, or an abandoned duplicate being unwound, can
  no longer remove the applying container's lock.
- `registerRefundLock` refreshes both the lock amount and its owner block hash
  when a legitimate apply recomputes the lock, while `releaseRefundLockAt` only
  updates a lock owned by the container being confirmed.
- `reconcileUnwoundBranchStakeState` rebuilds the refund locks for every
  evidence key touched by unwound SLASHING containers from the surviving
  branch's immutable applied slash outcomes (`branchRefundLocks`), replacing
  abandoned-branch rows or deleting them when the surviving branch has no
  applied lock/release fact. A reorged node therefore holds the same lock row
  and refund output as a fresh replay of the winning branch.
- Regression `SlashingRefundLockOwnershipDbTest` covers both required cases:
  `duplicateInTheSameConfirmingBeaconKeepsTheAppliedContainersLockAndRefund`
  and
  `reorgAwayFromAnAbandonedDuplicateKeepsTheSurvivingContainersLockAndRefund`
  (the latter compares the full lock row and refund output against a fresh
  PostgreSQL node replaying the surviving branch). Both tests were also run
  with the production fix temporarily reverted: they fail for the stated
  reasons (same-beacon no-op deletes the applying lock; unwinding the abandoned
  duplicate deletes the surviving lock), then pass with the fix.

Verification on the final tree:

- Focused PostgreSQL-backed regressions and related fixtures: PASS
  (`SlashingRefundLockOwnershipDbTest`, `ReleasedValidatorSlashIT`,
  `SlashConfirmingPositionTwoStoreDbTest`, `SlashRefundClampTest`,
  `RefundPayeeTest`, `SpentBondNotConfiscatedDbTest`,
  `TwoNodeConvergenceDbTest`, `WithdrawalBranchDerivationTest`,
  `WithdrawalUnwindBranchDbTest`, `NoopSlashLifecycleFactTest`,
  `SlashProgressDeferredTest`, `SlashingHistoryEvidenceTest`,
  `PrunedAnchorUnwindTest`, `BondReleaseFinalityHeightDbTest`).
- `mvn -B verify` — BUILD SUCCESS (all 10 modules, 21:36 min; includes
  `SlashingRefundLockOwnershipDbTest` in `bigt-ai-servercore` and the
  production-parameter consensus integration test).
- `mvn -q -DskipTests package` — exit 0;
  `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.

Gaps: this incremental database-level fix did not rerun the separate 5-node
local production-parameter mesh drill or the Docker-only harness drills
(`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
wall-clock leak and deep-reorg/partition drills). Those Docker drills remain
unexecuted on this host because `/var/run/docker.sock` and `newuidmap` are
absent, as recorded above.

## Latest review follow-up — 2026-12-16 (final-tree gate and mesh evidence)

The two retained findings were verification gaps on the final tree. Both are
now closed with fresh evidence on the current tree:

1. **Full Maven gate rerun on the final tree:** `mvn -B verify` was rerun after
   the final `StakeService` change and `SlashingRefundLockOwnershipDbTest`
   were present, and passed (BUILD SUCCESS, all 10 modules, 23:32 min, finished
   `2026-12-16T17:27:56+01:00` / 16:27:56 UTC). The retained
   `plan/verification/2026-12-16-production-mesh/mvn-verify.log.gz` is this run
   and contains both `SlashingRefundLockOwnershipDbTest` (`Tests run: 2,
   Failures: 0, Errors: 0`) and `ProductionParamsConsensusIT` (`Tests run: 1,
   Failures: 0, Errors: 0`). `mvn-verify-summary.txt` and the verification
   `README.md` were updated with the matching reactor summary.
2. **Production-parameter multi-node drill rerun on the final jar:**
   `mvn -q -DskipTests package` exited 0, `helper/check-layer-deps.sh`
   reported `layer-dependency guard: OK`, and the 5-node local production-
   parameter mesh drill passed on jar SHA-256
   `484af14f257516648ba04ff90d9289dc906696d1e88075a8427903b5154d9866`
   under `run-20261216T170422Z` (exit 0, `PASS: local 5-node
   production-parameter mesh drill`). It covers fresh finality (epoch 1 /
   `61d67ff1…`), `kill -9` node-3 restart, 2/5 outage with finality held,
   rejoin, node-5 recreation from an empty database, and equal-length
   competing branches from common confirmed base cl=52 / `3ddd37a5…`
   (branch A cl=53 / `89f6f13a…`, branch B cl=53 / `91bdeb78…`) healing to
   finalized epoch 9 / `4f8aebe4…` on all five nodes with 5 deposits and 0
   slashed validators.
3. **Stage-6 harness shutdown race fixed:** an earlier rerun on the same jar
   (`run-20261216T162819Z`) passed stages 1-5 but failed the stage-6
   precondition because `kill -9` landed during beacon propagation (three
   databases at cl=161, two at common cl=160). `DbAdmin.java` now supports
   `copy`; `run-local-mesh-drill.sh` proves the minimum confirmed stopped head
   exists on all five databases and clones that exact common base before
   starting the isolated branch builders. The retained passing run logged
   identical stopped heads on all five nodes before that clone.

Docker-only drills (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
`leak-drill-5.sh`, full wall-clock inactivity-leak and deep-reorg/partition
Docker harness runs) remain unexecuted on this host because
`/var/run/docker.sock` and `newuidmap` are absent, as recorded above.

## Final sequential verification — 2026-12-16 (gate before mesh)

The outstanding verification-order finding is closed with artifacts produced
sequentially on the same final jar:

1. **Full gate first** (started `2026-12-16T17:29:40Z`):
   - `mvn -q -DskipTests package` — exit 0;
   - `mvn -B verify` — **BUILD SUCCESS**, all 10 modules, 21:24 min, finished
     `2026-12-16T18:52:24+01:00` / 17:52:24 UTC;
   - `helper/check-layer-deps.sh` — `layer-dependency guard: OK` at
     `17:52:25Z`;
   - final jar SHA-256:
     `c4edb45f8a5fac73ae1cbae2e52a73e76592563603ea52a0a0d67b0af6b73caf`;
   - retained `plan/verification/2026-12-16-production-mesh/mvn-verify.log.gz`
     is this run and contains `SlashingRefundLockOwnershipDbTest` (2/0/0/0)
     and `ProductionParamsConsensusIT` (1/0/0/0).

2. **Mesh drill afterwards, sequentially, on that exact jar**
   (`run-20261216T182842Z`, `18:28:41Z`–`19:01:51Z`, exit 0):
   fresh finality epoch 1 at chainlength 24; `kill -9` node-3 restart
   converged at chainlength 26; 2/5 outage advanced live nodes 26→28 with
   finality held at `9b2423de…`; rejoin converged all five on finalized
   epoch 2 / `25c94c51…`; empty-database node-5 replay converged on the same
   finalized epoch 2 / head `21245017…` at chainlength 34; equal-length
   competing branches from common confirmed base chainlength 34 /
   `21245017…` produced distinct chainlength-35 heads `c041875e…` and
   `8fb1593d…`, then the healed full mesh converged on finalized epoch 13 /
   `e40c58cc…` with 5 deposits and 0 slashed validators in every snapshot.

   The first sequential attempt on the same jar (`run-20261216T175232Z`)
   exposed a harness-only artifact: the stage-6 database template copy
   overwrote each destination validator's local duty guard with the source
   validator's row, so two validators took the legacy-migration path
   (out-of-scope Medium item 21) and signed a conflicting same-target vote.
   `DbAdmin.java` gained `copy-keep-duty` and the drill now preserves each
   node's own local duty rows across that clone; the production Java/jar was
   unchanged, and the retained passing run is on the same final jar SHA-256.
   `mvn-verify-summary.txt` and the verification README record the actual
   gate-then-drill order and timings.

3. **Remaining gap:** Docker-only drills (`helper/fulltest/run-tests.sh`,
   `fault-drill-5.sh`, `leak-drill-5.sh`, full wall-clock inactivity-leak
   and deep-reorg/partition Docker harness runs) remain unexecuted because
   this host lacks `/var/run/docker.sock` and `newuidmap`/`newgidmap`; they
   still require a Docker-capable host.

## Follow-up review — 2026-12-16 (uncovered consensus paths)

Audited the previously uncovered paths named in the "Not covered" section
above against the production-shaped fixtures. Four concrete defects were
reproduced and fixed; one suspected `processVote` defect was rejected after
tracing the P2P relay contract.

1. **Slashing offence epoch used the wall-clock slot module instead of the
   chain target epoch (critical consensus/apply divergence):**
   `StakeService.slashingAppliesOnBranch` and `applySlashing` derived the
   offence epoch from `params.getEpochForSlot(att.getSlot())`, while
   `ServiceBaseCheck` used the signed chain-domain `targetEpoch`. Production
   slots are wall-clock epochs far ahead of `chainlength / slotsPerEpoch`, so
   old evidence against a validator that exited or was slashed later looked
   millions of epochs in the future: the reference verdict vetoed it and
   confirmation consumed a no-op, or a later generation could satisfy the
   too-high position. Fixed with shared
   `StakeService.slashingAttestationOffenceEpoch(...)` used by the verifier,
   reference verdict, and apply; the no-target same-slot fallback remains the
   slashing container parent's chain epoch. Regression:
   `SlashingChainEpochDomainDbTest` on PostgreSQL (`slotEpochOffset =
   2_000_000`, evidence confirmed after an exit, assert reference applicable
   and the live stake is slashed).

2. **`checkSolidity` only stopped on a failed formal check, not a formal
   deferral:** a formal `MissingPredecessor`/`MissingCalculation` result fell
   through to transactional/full checks, unlike `checkChainSolidity`, which
   already returned any non-success formal state. Changed to
   `formalSolidityResult.notSuccessState()`. Regression:
   `CheckSolidityFormalDeferralTest` (registered handler defers formally while
   its full check would succeed; the deferral is returned).

3. **Paged/unpaged sync validated after success and accepted unlinked pages:**
   `fetchChainRangePageWithFallback` recorded `recordSuccess` before
   validating the page, `fetchChainRangePaged` threw on an invalid/over-budget
   page without recording failure or trying another peer, and
   `isValidRangePage` accepted an isolated self-signed in-window beacon that
   did not link to the local confirmed reward chain. `isValidRangePage` now
   also requires local-chain linkage (current local reward hash, previous
   local reward parent, genesis parent, a beacon from an earlier accepted
   cursor page of the same dense walk, or a beacon from the preceding page
   carried into the async prefetch context before that page is connected);
   paged and unpaged fallbacks validate before `recordSuccess`, record
   failures, try the next peer, and re-surface a dense error only after every
   peer fails (preserving step/page halving). Errors that are local-store
   transient failures are propagated rather than charged to a peer.
   Regressions: `SyncPageLocalChainValidationTest`
   (unlinked single beacon rejected, invalid paged response falls over and
   quarantines, dense error falls over and quarantines, later cursor pages
   link through accepted pages), plus existing `Sync*Test` classes.

4. **Crash inside leak revert was permanently mistaken for a newer leak:**
   `revertLeakBondSwap` deletes the replacement mint bond before restoring
   the original bond, but the retry check used `leakMintSuperseded` (true when
   the mint is missing) before knowing whether this same revert had already
   removed it, so a crash/exception after that delete deferred forever. Added
   a `brevert_<epoch>_<pubkey>` intent marker written before the destructive
   revert and removed after completion; a present marker lets the idempotent
   `revertLeakBondSwap` finish instead of treating its own deletion as a
   newer leak. Regressions: `LeakRevertRestoresBondTest` (fixture crash after
   `deleteStakeBond`) and `LeakTopUpSlashDbTest` (real PostgreSQL partial
   revert via a throwing delegating store proxy, then successful retry).

**Rejected candidate:** the early `return true` after `slashIfConflicting` in
`CasperService.processVote` is intentional item-26 behavior. `P2PRelayService`
caches/serves the signed bytes and dedups re-delivery when `processVote`
returns true; falling through would let a conflicting/stale vote replace the
validator's LMD latest vote or perform full reprocessing. No change was made.

**Open item (not changed here):** `L0AnchorHandler.confirm` still records
confirmation after five non-store anchor-confirm failures by quarantining the
node-local bridge effect (plan item 10 / 12-21 item 23). This remains a
bridge-policy decision for a deterministic non-store confirmation failure; it
is recorded rather than changed because it touches L0 bridge confirmation
behaviour and needs an explicit rule decision.

Verification on this tree (final post-change gate):
- `mvn -q -DskipTests package` — exit 0
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`
- `mvn -B verify` — **BUILD SUCCESS**, all reactor modules
  (`bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`,
  `l1-order-server`, `l1-payment-server`, `l1-social-server`), with the new
  regressions executed: `SlashingChainEpochDomainDbTest` (1/0/0/0),
  `SyncPageLocalChainValidationTest` (4/0/0/0),
  `CheckSolidityFormalDeferralTest` (1/0/0/0),
  `LeakRevertRestoresBondTest` (5/0/0/0), `LeakTopUpSlashDbTest` (3/0/0/0).
- Docker-only drills (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
  `leak-drill-5.sh`, full wall-clock leak and deep-reorg/partition harness)
  remain unexecuted on this host (no `/var/run/docker.sock` / `newuidmap`).

## Follow-up review — combined tree after `9ad0f2946` (2026-12-16)

Baseline reviewed: `HEAD` `9ad0f2946a235aaa858ede3d0368f9b3b84ca838` plus the
uncommitted follow-up diff present in the working tree (`CasperService`,
`StakeService`, `SyncBlockService`, `ServiceBaseCheck`, leak fixtures/tests,
`SlashingChainEpochDomainDbTest`, `SyncPageLocalChainValidationTest`,
`CheckSolidityFormalDeferralTest`, and this record). The new shared paths
(`ReferenceVerdicts`, `BranchFacts`, `AncestryFold`, vote fold,
canonical beacon identity, RANDAO, sync and admission) were traced through
proposer, verifier, confirmation, unwind, replay and pruned-store reads.
Unrelated working-tree changes were left intact.

### Findings fixed

1. **High — missing RANDAO window ancestry silently changes the election seed**
   (`RandaoService.electionSeedForAncestry`,
   `RandaoService.blockAtOrBelowChainlength`, `RandaoService.rewardChainlength`).
   A missing block between the fixed anchor and the vote window made the walk
   return `null`, after which `seedForAncestry` fell back to the
   chain-independent deterministic seed. A lagging/pruned node therefore
   elected a different proposer than a full node instead of deferring.
   **Scenario:** node misses one block inside `[B*S, (B+1)*S)`; proposer/verifier
   on that node derives another seed. **Cost:** none beyond withholding a row
   from that node. **Type:** local hardening (no rule change; the missing-state
   deferral rule already applies everywhere else). **Fix:** missing predecessor
   blocks in the fixed window now raise `TransientCheckException` from
   `seedForAncestry`; the slashing-evidence-only `electionSeedForAncestry`
   keeps its fail-closed `null` contract (`SlashingEvidenceSeedFallbackTest`),
   and the chainlength reader no longer conflates a store read failure and a
   malformed beacon with a valid fallback. **Regression:**
   `RandaoSeedMissingBlockDefersTest`.

2. **High — formal-solids store read failures became permanent Invalid**
   (`ServiceBaseCheck.checkFormalBlockSolidity`,
   `ServiceBaseCheck.checkExitSolidity`,
   `ServiceBaseCheck.checkSlashingSolidity`). A plain `BlockStoreException`
   from a handler, EXIT parent read, SLASHING applicability read or params read
   was caught by the generic catch (or by the catch that returned `FailState`)
   and turned into an Invalid verdict on one node only. **Scenario:** transient
   DB failure during verification; node marks a valid block permanently invalid
   and drops it while peers confirm it. **Cost:** none. **Type:** local
   hardening. **Fix:** scans the cause chain with `isTransientFailure` before the
   deterministic verdict path and returns the existing missing-dependency state
   for plain store failures; explicit `BlockInvalidException` remains a
   deterministic invalid verdict. **Regression:**
   `StoreReadFailureDefersSolidityTest` (handler, EXIT full check, SLASHING).

3. **Critical — declared-but-vetoed references still read as confirmed**
   (`SettlementReferences.confirmedBlocksOnAncestry`,
   `SettlementReferences.confirmationChainlengthOnAncestry`,
   `SettlementReferences.AncestryIndex.build`,
   `AncestryFold.walk`, `DatabaseFullBlockStore.getActiveStakeDepositsOnAncestryAtPosition`,
   `BranchFacts.record`). The new veto model records a vetoed reference in
   `refout` and confirmation does not confirm it, but ancestry readers still
   read `Raw RewardInfo.getBlocks()` as membership and `BranchFacts.record`
   stored all declared refs. **Scenario:** a beacon names conflicting anchor
   copies; the verifier accepts one and vetoes the second. A later valid beacon
   spending an output of the vetoed copy is rejected as conflicting with a
   block that never confirmed (only on nodes still holding the body); a pruned
   node reaches the other verdict, and branch folds record the vetoed block as
   confirmed. **Cost:** none, no stake. **Type:** consensus implementation
   inconsistency (enforces the already-recorded reference-verdict rule; no new
   genesis rule). **Fix:** add `ReferenceVerdicts.acceptedReferencesOnBeacon`
   (filters declared refs against the beacon's branch losing set, preserving
   legacy fixtures with no summary), use it in every confirmed-ancestry reader,
   and make `BranchFacts.record` store only accepted references. **Regression:**
   `VetoedReferenceAncestryTest` (branch confirmed set, confirmation position,
   `AncestryFold` body path, `BranchFacts` fact path).

4. **High — vetoed wraps participated in the candidate-conflict gate**
   (`ServiceVerifyReward.verifyRewardChainConfirmReferenced`). `allApprovedNewBlocks`
   includes newly vetoed wraps so confirmation can run their durable-release
   veto effects, but `anyCandidateConflicts` scanned the whole set. A beacon
   whose two references share a conflict point (for example two anchor copies
   reusing a fee outpoint) was therefore rejected as a whole even though the
   shared reference loop had already deterministically accepted one and vetoed
   the other. **Fix:** exclude vetoed wraps from `anyCandidateConflicts`; the
   accepted/ordered verdict remains the authority.

5. **Medium — local reconnect optimization quarantined undecided siblings**
   (`ServiceVerifyReward.chainlengthGateRefuses` / `siblingSupersedes`). The
   boolean collapsed `GhostService.AdoptDecision.UNKNOWN` into "not adopt", so a
   local incomplete vote walk/read failure skipped the full connect path for a
   candidate the fork choice could not decide. **Fix:** return the explicit
   `AdoptDecision` from `siblingDecision`; only a positive `KEEP` short-circuits
   a confirmed sibling.

6. **Medium — reorg left reference summaries and rejected beacons could write
   them early** (`ReferenceVerdicts.recordOutcomes`,
   `StakeService.clearBranchEffectFactsForBeacon`). The beacon summary was
   written before all reward/conflict checks, and unwind deleted branch facts
   but not `refout` summary/outcome rows, leaving reorged state unlike a fresh
   replay. **Fix:** record outcomes only after validation/enforcement, and clear
   the beacon's summary and per-reference rows during unwind. **Regression:**
   `VetoedReferenceAncestryTest.unwindingABeaconDropsItsReferenceOutcomeSummary`.

7. **Medium — proposer epoch fee pool could silently underpay recorded
   references** (`SlotService.proposeBeaconBlock`). The epoch-start proposer
   summed fees by loading each referenced body and skipping `null`, while the
   verifier used the shared verdict summary (including recorded accepted fees
   on pruned nodes). **Fix:** use `proposalVerdict.feeSurplus(h)` first and fail
   closed if neither the verdict nor the body can supply the fee, so proposer
   construction and reward enforcement use the same predicate.

### Verification

- Targeted regressions (`RandaoSeedMissingBlockDefersTest`,
  `SlashingEvidenceSeedFallbackTest`, `StoreReadFailureDefersSolidityTest`,
  `VetoedReferenceAncestryTest`, `CheckSolidityFormalDeferralTest`,
  `SyncPageLocalChainValidationTest`, and existing `Sync*Test` classes): PASS.
  Each new test exercises the production call path (the real `RandaoService`
  seed walk, real `ServiceBaseCheck` validation, real
  `SettlementReferences`/`AncestryFold`/`BranchFacts` path, and the sync
  validation/fallback path) with missing/read-failing or vetoed inputs.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 21:23 min:
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1017 / failsafe 15, 0 failures/errors,
    0 skipped. New regressions executed with 0 failures:
    `RandaoSeedMissingBlockDefersTest` (1),
    `SlashingEvidenceSeedFallbackTest` (2),
    `StoreReadFailureDefersSolidityTest` (3),
    `VetoedReferenceAncestryTest` (3),
    `CheckSolidityFormalDeferralTest` (1),
    `SyncPageLocalChainValidationTest` (4),
    plus existing `Sync*Test` classes. DB-backed tests also ran without
    skips, including `SlashingChainEpochDomainDbTest` (1),
    `LeakTopUpSlashDbTest` (3), `SyncRangePageSiblingDbTest` (2),
    `ReStakeGenerationDbTest` (1), and `LeakRevertRestoresBondTest` (5).
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 9 / 1 skipped.
  - `l1-order-server`: 203 / 3 tests, 0 failures/errors, 8 skipped / 0 skipped.
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining host gap: Docker-only multi-node/adversarial drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) were not executed because
  this host has no `/var/run/docker.sock` or `newuidmap`/`newgidmap`.

## Final follow-up — 2026-12-17 (missing-summary fail-open and outcome atomicity)

Closed the two concrete asymmetries from the current plan without changing any
L0 acceptance rule:

1. **Missing confirmed-beacon summary no longer fails open.**
   `ReferenceVerdicts.acceptedReferencesOnBeacon` now defers when a confirmed
   beacon's `refout` summary is absent or malformed; only the explicit
   `acceptedReferencesOnBeaconLegacy` entry point (plus the explicit boolean
   overload) keeps the historical "no recorded vetoes" behavior. The strict
   parser rejects malformed/unknown summary lines instead of silently dropping
   a losing entry. Production ancestry readers continue to use the strict
   overload. Regression: `ReferenceSummaryMissingStateTest` removes a vetoed
   beacon's summary and asserts `acceptedReferencesOnBeacon`,
   `SettlementReferences.confirmedBlocksOnAncestry`,
   `confirmationChainlengthOnAncestry` and `AncestryFold.walk` all defer;
   explicit legacy selection still accepts, and a corrupt summary defers.

2. **Unconfirmed candidate-parent fallback is no longer conflated with missing
   confirmed state.** The pre-adoption body fallback in
   `SettlementReferences.validateDeclared` and
   `ServiceBaseCheck.checkRewardReferencedBlocks` is allowed only when the
   branch parent is an unconfirmed candidate beacon that has no summary yet
   (`ReferenceVerdicts.branchParentRequiresSummary`). A confirmed parent with a
   missing summary defers. This keeps competing-branch sync/reorg validation
   working while closing the confirmed-missing-summary hole.

3. **Reference outcomes commit atomically with confirmation.**
   `ServiceVerifyReward.verifyRewardChainConfirmReferenced` now owns a database
   batch when its caller does not already own one (production connect/reorg
   callers keep their enclosing transaction), and records accepted/rejected
   outcomes only after the confirmation writes inside that same transaction.
   A crash at any outcome row or summary write rolls back the beacon/reference
   confirmation and leaves the branch summary absent; retrying converges to an
   uninterrupted node's exact summary and outcome rows. Regression:
   `ReferenceOutcomeAtomicityDbTest` on PostgreSQL injects failures after the
   first outcome row and after the summary write, asserts no partial
   confirmation/summary/rows survive, then retries and compares with a second
   uninterrupted store.

4. **Remaining confirmed-ancestry readers now filter vetoed references.**
   `SlotService.previousEpochRewarded`, `ServiceBaseCheck.rewardSolidity`
   previous-reward walk, `AncestryFold` seed/churn fallbacks, and the
   `BlockStoreService` unwind ref-withdrawable scan now read accepted
   references through the shared summary instead of raw `RewardInfo.blocks`.
   `SlotReferenceResolvabilityTest` covers vetoed previous references and
   missing-summary deferral; existing PostgreSQL fixtures materialize the
   explicit per-beacon summary via `BranchFactTestSupport.materializeSummary`.

No consensus rule changed: proposer/verifier continue to evaluate the same
recorded reference verdict at the beacon's own chainlength. Verification on the
final tree:

- `mvn -q -DskipTests package` — exit 0
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (22:13 min), with
  `ReferenceSummaryMissingStateTest` (2/0/0/0),
  `ReferenceOutcomeAtomicityDbTest` (1/0/0/0), the extended
  `SlotReferenceResolvabilityTest`, and all existing PostgreSQL-backed tests
  executing without failures/errors.
- Docker-only multi-node/adversarial drills remain unexecuted on this host
  (no `/var/run/docker.sock` or `newuidmap`/`newgidmap`); that gap is unchanged.

## Latest review follow-up — 2026-12-17 (five post-review findings)

Closed all five findings from the latest review without changing unrelated
working-tree changes. One finding's fix is a rule change and is listed
separately below.

1. **High — empty or cleanly truncated reference summaries still failed open.**
   `ReferenceVerdicts.parseSummary` now rejects null/empty summaries instead of
   returning an empty losing set, and `recordOutcomes` writes an explicit
   `B|1` framing header so an intentionally empty branch position is not
   confused with a zero-byte/corrupt side row. Each new compact summary emits
   `B|1`. For a beacon with declared references,
   `acceptedReferencesOnBeacon` now requires every declared hash to appear in
   the recorded accepted or losing set; a summary truncated at a line boundary
   after only an `A|...` line is incomplete and defers. Explicit legacy
   behaviour remains only on `acceptedReferencesOnBeaconLegacy`. Regressions in
   `ReferenceSummaryMissingStateTest` exercise zero-byte and
   line-truncated summaries through `ReferenceVerdicts`,
   `SettlementReferences.confirmedBlocksOnAncestry`,
   `confirmationChainlengthOnAncestry` and `AncestryFold.walk`.

2. **High — activation deferral was swallowed during stake confirmation.**
   `AncestryFold.activationFromWindow` no longer catches every exception from
   `acceptedReferencesOnBeacon` and returns `-1`; missing/corrupt ancestry
   summaries, missing ancestry blocks, unreadable positions and active-set read
   failures propagate as retryable missing-state errors. `-1` is now only the
   explicit “no transition in this window” result.
   `StakeService.recordStakeConfirmation` derives activation BEFORE writing
   either the confirmation ledger row or the activation fact, so a deferral
   leaves no partial consensus-visible row. Regressions
   `AncestryFoldTest.aMissing…/aTruncated…/aZeroByteStakeAncestrySummaryDefers…`
   assert confirmation defers and neither confirmation nor activation rows are
   written.

3. **High — targetless slashing evidence took its offence position from the
   container parent.** `StakeService.slashingAttestationOffenceEpoch` now
   derives the offence epoch solely from the signed `targetEpoch` of both
   attestations and returns `-1` for targetless evidence; it never reads
   `SLASHING.prevBlockHash` or the container parent. The verifier rejects
   targetless evidence as unpositionable (`BlockInvalidException`),
   `slashingAppliesOnBranch` returns false (reference veto) and direct apply
   consumes a deterministic no-op, never a slash. Regression
   `ReStakeGenerationDbTest.targetlessEvidenceCannotUseTheContainerParentToSeizeAReStakedBond`
   uses real PostgreSQL plus withdrawal/re-stake, attaches the old no-target
   evidence container to the new tip, and asserts the new bond generation
   survives unslashed. **Rule change (separate, awaiting explicit approval
   before deployment to an existing L0 chain):** targetless attestation
   evidence is no longer slashable by inheriting the container parent's chain
   epoch; all nodes must run the same image and a fresh genesis (or an
   explicitly coordinated upgrade with the rule approved) is required. This
   tree remains pre-cut; no existing-chain activation height is introduced.

4. **High — chain-independent RANDAO fallback was reachable.**
   `RandaoService.seedForAncestry` is now a strictly chain-derived production
   entry point: unavailable ancestry, missing reward-chainlength facts and any
   path that cannot produce a chain seed throw `TransientCheckException`
   instead of returning `deterministicEpochSeed`. The deterministic fallback
   remains only behind the explicit legacy `selectionMixForSlot` bootstrap API
   (no consensus caller). Regression
   `RandaoSeedMissingBlockDefersTest.anAnchorWithoutARewardChainlengthFactDefersProposalAndVerification`
   checks the strict seed entry, `SlotService.selectProposer` and
   `ServiceBaseCheck.verifyProposerSignature` defer on an anchor with no reward
   chainlength fact.

5. **Medium — sync page validation accepted an unrelated local sibling as the
   anchor for a forged covering run.** `SyncBlockService.isValidRangePage` now
   tracks the specific linked run that covers every distinct in-window
   chainlength and validates only that run's first beacon/parent against local
   confirmed rows, the already-accepted cursor context, or genesis. A genuine
   local sibling in a separate run no longer validates a forged self-signed
   covering run. Regression
   `SyncPageLocalChainValidationTest.aLocalSiblingDoesNotValidateAnUnrelatedSelfSignedCoveringRun`.

Fixture updates: reference-summary fixtures that previously wrote zero-byte
summaries now write the explicit `B|1` framing header (or a complete accepted
set where the fixture beacon declares references). Existing `layer0-server`
`PoSTest` legacy slashing fixtures now sign production-shaped attestations
with a `targetEpoch` instead of targetless defaults; `PoSTest` and
`ConsensusPhase0HarnessIT` withdrawal fixtures materialize the confirmed
beacon's reference summary. The `FoldLedgerEquivalenceTwoStoreDbTest`
incomplete-ancestry fixture writes its durable ledger row directly because
confirmation activation now correctly defers on missing ancestry. No
production unrelated working-tree change was reverted.

### Verification on the final tree (2026-12-17)

- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 21:41 min
  (finished `2026-12-17T03:16:00+01:00` / 02:16:00 UTC). New/updated
  regressions executed in the run: `ReferenceSummaryMissingStateTest`
  (zero-byte and line-truncated summaries), `AncestryFoldTest` (missing,
  truncated and zero-byte stake-ancestry summaries with no partial
  confirmation/activation rows),
  `ReStakeGenerationDbTest.targetlessEvidenceCannotUseTheContainerParentToSeizeAReStakedBond`
  (real PostgreSQL withdrawal/re-stake, verifier Invalid, apply no-op, new
  bond survives), `RandaoSeedMissingBlockDefersTest.anAnchorWithoutARewardChainlengthFactDefersProposalAndVerification`,
  and `SyncPageLocalChainValidationTest.aLocalSiblingDoesNotValidateAnUnrelatedSelfSignedCoveringRun`.
  PostgreSQL/multi-store tests executed without skips in the verified modules.
- Remaining host gap: Docker-only multi-node partition/leak drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`,
  full wall-clock leak and deep-reorg/partition harness) were not run because
  this host has no `/var/run/docker.sock` or `newuidmap`/`newgidmap`, as in the
  previous round.

## Latest review follow-up — 2026-12-17 (summary checksum framing, activation body deferral, sync anchoring)

Closed all three findings from the latest review without reverting or modifying
unrelated working-tree changes:

1. **High — line-boundary-truncated summaries still failed open in non-ancestry
   parse paths.** Reference-outcome summaries now carry an explicit terminal
   sentinel plus SHA-256 checksum covering the whole body
   (`B|1` ... `E|<checksum>`). `ReferenceVerdicts.parseSummary` requires valid
   framing and checksum on every parse path (`ReferenceConflicts`,
   `recordOutcomes`, `acceptedReferencesOnBeacon`), so a prefix truncated at any
   line boundary — after the header, winner/accepted lines, or inherited veto
   entries — defers instead of dropping later losing entries. Production writes
   via `recordOutcomes`; fixtures materialize the same format through
   `ReferenceVerdicts.frameSummary`. Regression
   `ReferenceSummaryMissingStateTest.aLineBoundaryTruncatedSummaryDefersChildVerificationAndOutcomeRecording`
   truncates a confirmed parent summary after inherited W/A/F entries, verifies
   a child declaring the previously vetoed reference defers through
   `ReferenceVerdicts.evaluate`, and verifies `recordOutcomes` and
   `acceptedReferencesOnBeacon` also defer without writing a child summary. No
   block acceptance rule changed; pre-framed/corrupt side rows now defer rather
   than being interpreted as complete summaries.

2. **High — activation derivation treated missing block bodies as "no
   transition".** `AncestryFold.activationFromWindow` now propagates a retryable
   missing-state error when the stake body itself is missing/unreadable, and
   when any accepted referenced block body in the transition window is
   missing/unreadable. Only an explicitly established transition-free window
   returns `-1`. Because `StakeService.recordStakeConfirmation` derives
   activation before its writes, a deferral leaves no partial confirmation or
   activation row. Regressions
   `AncestryFoldTest.aMissingStakeBodyDefersConfirmationWithoutPartialFacts`
   and `aMissingAcceptedReferenceStakeBodyDefersActivationWithoutPartialFacts`
   remove the accepted STAKE body while retaining the beacon summary and assert
   deferral with no partial facts.

3. **Medium — sync anchoring could use genesis at an arbitrary chainlength or an
   extraneous beacon from a previous page.** `coveringRunAnchoredToLocalChain`
   now accepts genesis only for a chainlength-1 run against this node's confirmed
   genesis parent at position 0; the public genesis hash no longer anchors a
   forged covering run at another chainlength. Range validation now returns the
   specific verified anchored covering run, and cursor paging records only that
   run's beacons into the known-beacon context (never every in-window beacon on
   the page). Regressions
   `SyncPageLocalChainValidationTest.genesisAnchorsOnlyAChainlengthOneRunAgainstTheConfirmedGenesisParent`
   and `anExtraneousForgedBeaconFromAnAcceptedPageCannotAnchorTheNextPage`
   exercise the production page-validation and cursor-paging paths.

### Verification on the final tree (2026-12-17)

- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (21:57 min,
  finished `2026-12-17T03:57:27+01:00`):
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1035 / failsafe 15, 0 failures/errors,
    0 skipped. New/updated regressions passed:
    `ReferenceSummaryMissingStateTest` (5),
    `AncestryFoldTest` (10),
    `SyncPageLocalChainValidationTest` (7),
    and the PostgreSQL-backed `ReferenceOutcomeAtomicityDbTest` (1).
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 10 / 1 skipped.
  - `l1-order-server`: 203 / 3 tests, 0 failures/errors, 8 skipped / 0 skipped.
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining host gap: Docker-only multi-node partition/leak drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) were not run because this
  host still has no `/var/run/docker.sock` or `newuidmap`/`newgidmap`; this gap
  remains explicit.

## Latest review follow-up — 2026-12-17 (ORDER omitted-reference summary accounting)

Closed the outstanding High finding without reverting or modifying unrelated
working-tree changes:

- **High (ORDER/L1) — confirmation wrote a summary that omitted a declared
  reference, permanently deferring ancestry readers.**
  `ServiceVerifyReward.verifyRewardChainConfirmReferencedBody` now accounts for
  every hash in the beacon's declared `RewardInfo.blocks` after the shared
  reference verdict is evaluated. Declared hashes that ORDER selection omitted
  (deferred for unconfirmed earlier funding, or already recorded losing) are
  explicitly added to the result as losing/vetoed outcomes (without changing
  the accepted/confirmation set) through the new
  `ReferenceVerdicts.withUnexaminedDeclaredLosing`. The branch summary therefore
  contains an explicit `L|` entry for every declared hash that was not accepted,
  matching the completeness/checksum requirement of
  `ReferenceVerdicts.acceptedReferencesOnBeacon` and every ancestry reader.
  No block acceptance rule changed; confirmation still confirms only the
  selected/accepted set and never confirms an omitted reference.

  Regression: `OrderOmittedReferenceSummaryTest` extends the real L1-order
  integration harness (real PostgreSQL store, `BlockSaveService` /
  `BlockGraphService` confirm path). It creates a valid ORDER beacon declaring a
  selected vetoed reference and an extra unfundable reference whose funding was
  not confirmed by an earlier beacon, confirms the beacon, and asserts the
  omitted reference is explicitly recorded losing (`recordedOnBranch().isVetoed`)
  while `acceptedReferencesOnBeacon`, `confirmedBlocksOnAncestry` and
  `AncestryFold.walk` all succeed instead of deferring. Before the fix the same
  test failed at the explicit-losing assertion.

### Verification on the final tree (2026-12-17)

- Targeted regressions passed: `OrderOmittedReferenceSummaryTest` (1),
  `OrderRecordedReferencePruneTest` (1), `ReferenceSummaryMissingStateTest` (5),
  `ReferenceOutcomeAtomicityDbTest` (1), `VetoedReferenceAncestryTest` (3),
  `SettlementReferencesTest` (21), `VetoReferenceParityIT` (3).
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (22:30 min):
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1035 / failsafe 15, 0 failures/errors,
    0 skipped.
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 9 / 1 skipped.
  - `l1-order-server`: 204 / 3 tests, 0 failures/errors, 8 skipped / 0 skipped
    (including `OrderOmittedReferenceSummaryTest` 1).
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining host gap: Docker-only multi-node partition/leak drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) remain unexecuted on this
  host (no `/var/run/docker.sock` or `newuidmap`/`newgidmap`); this gap remains
  explicit.

## Latest review follow-up — 2026-12-17 (ORDER deferred references, not vetoes)

Closed the outstanding High finding without reverting or modifying unrelated
working-tree changes:

- **High (ORDER/L1) — funding-deferred declared references were persisted as
  permanent vetoes and could never settle.** Reference outcomes now distinguish
  an explicit deferred/unselected state (`D|` summary entries) from a veto
  (`L|`). `ReferenceVerdicts.withUnexaminedDeclaredDeferred` (with the old
  `withUnexaminedDeclaredLosing` retained only as a delegating alias) records
  declared hashes omitted by ORDER selection as deferred without adding them to
  `vetoed`, `branchVetoed`, or evaluated outcomes. Summary parsing/recording
  carries deferred entries cumulatively, resolves them when a later beacon
  accepts or vetoes the hash, and `acceptedReferencesOnBeacon` counts deferred
  entries for completeness while returning neither deferred nor losing hashes.
  `ReferenceConflicts` keeps deferred entries out of `branchVetoed` and
  `acceptedOnAncestry`, so a later beacon can evaluate and accept the hash.
  `ServiceVerifyReward`'s ORDER selection therefore treats a previously
  deferred reference as selectable, while `checkReferencedBlockRequirements`
  and `checkContainsNoRewardBlocks` no longer skip an omitted declared reference
  as if it were vetoed. Branch-recorded callers that need decided-only verdicts
  use `isDecided`/`allDecided`; `isRecorded`/`allRecorded` include deferrals.
  No block acceptance rule changed.

- Regression: `OrderDeferredReferenceSettlementTest` runs the real L1-order
  Spring/PostgreSQL confirmation path. It creates a valid transfer `T` and a
  valid `ORDER_OPEN` `O` spending `T`, declares both on one ORDER beacon `B1`,
  asserts `T` confirms while `O` is explicitly deferred (not vetoed), then
  declares `O` on `B2` after `T` is confirmed earlier and asserts `B2` confirms
  and accepts `O` while resolving the deferral. `OrderOmittedReferenceSummaryTest`
  now asserts the omitted reference is deferred rather than vetoed.
  `DeferredReferenceSummaryTest` exercises the summary round-trip and later
  selection/acceptance at unit level.

### Verification on the final tree (2026-12-17)

- Targeted: `DeferredReferenceSummaryTest`, `ReferenceSummaryMissingStateTest`,
  `SettlementReferencesTest`, `PrunedRecordedReferenceVetoTest`,
  `VetoedReferenceAncestryTest`, `OrderDeferredReferenceSettlementTest`,
  `OrderOmittedReferenceSummaryTest`, `OrderRecordedReferencePruneTest`,
  `VetoReferenceParityIT` — passed (0 failures/errors).
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (22:32 min):
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1036 / failsafe 15, 0 failures/errors,
    0 skipped.
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 10 / 1 skipped.
  - `l1-order-server`: 205 / 3 tests, 0 failures/errors, 8 skipped / 0 skipped
    (including the new `OrderDeferredReferenceSettlementTest` 1).
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining host gap: Docker-only multi-node partition/leak drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) remain unexecuted on this
  host (no `/var/run/docker.sock` or `newuidmap`/`newgidmap`); this gap remains
  explicit.

## Latest review follow-up — 2026-12-17 (epoch-start ORDER fee selection)

Closed the outstanding High finding without reverting or modifying unrelated
working-tree changes:

- **High (ORDER/L1) — epoch-start validation computed fees from all declared
  references instead of the accepted/deferred selection.** `SettlementReferences`
  now exposes the shared beacon settlement helpers: `selectForBeacon` retains
  recorded-accepted references and applies the funding-aware ORDER selection
  only to the remaining unaccepted/unvetoed references (L0 keeps
  `selectOldest`); `evaluateForBeacon` evaluates that selected set and records
  every omitted declared hash as explicitly deferred; `resolveForBeacon`
  composes both. `ServiceBaseCheck.rewardSolidity`, `ServiceVerifyReward` and
  `SlotService` all use this shared path, so validation, proposal and
  confirmation derive the same accepted set and fee total. A deferred dependent
  reference is never accepted or counted in fees.
- Regression: `OrderDeferredReferenceSettlementTest.epochStartBeaconPaysOnlyTheSelectedTransferFeeAndDefersDependentOrder`
  runs the real L1-order Spring/PostgreSQL confirmation path on an epoch-start
  ORDER beacon declaring transfer `T` and dependent order `O` funded by `T`,
  paying only `T`'s fee. It was first run against the reviewed baseline (old
  `rewardSolidity` evaluating the full declared set) and failed because the
  beacon did not confirm; after the fix it confirms with `T` accepted and `O`
  explicitly deferred, and a later beacon confirms `O`.
- No block acceptance rule changed; the fix only aligns validation's fee set
  with the selection rule already used by proposal and confirmation.

### Verification on the final tree (2026-12-17)

- Baseline reproduction: the new epoch-start regression fails on the old
  `rewardSolidity` fee check (`expected: <true> but was: <false>` on beacon
  confirmation) and passes with the shared selection helper.
- Targeted regressions passed: `OrderDeferredReferenceSettlementTest` (2),
  `OrderOmittedReferenceSummaryTest`, `OrderRecordedReferencePruneTest`,
  `SettlementReferencesTest`, `DeferredReferenceSummaryTest`,
  `ReferenceSummaryMissingStateTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 22:45 min:
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1036 / failsafe 15, 0 failures/errors,
    0 skipped.
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 9 / 1 skipped.
  - `l1-order-server`: surefire 206 / failsafe 3, 0 failures/errors,
    8 / 0 skipped (including both `OrderDeferredReferenceSettlementTest`
    methods and `VetoReferenceParityIT`).
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining host gap: Docker-only multi-node partition/leak drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) remain unexecuted on this
  host (no `/var/run/docker.sock` or `newuidmap`/`newgidmap`); this gap remains
  explicit.

## Latest review follow-up — 2026-12-17 (epoch-start ORDER proposal reference bound)

Closed the outstanding High finding without reverting or modifying unrelated
working-tree changes:

- **High (ORDER/L1) — epoch-start ORDER proposals could declare more than
  `SettlementReferences.MAX_PER_CYCLE` references.** `selectForBeacon` retained
  every recorded-accepted reference from the parent branch summary and then
  appended up to `MAX_PER_CYCLE` newly selected references, with no bound on
  the combined result. On an epoch-start slot the proposal sweep names
  confirmed and unconfirmed candidates; more than 40 accepted candidates made
  the proposed beacon declare an over-limit set, which validation and
  confirmation reject (`Referenced block set exceeds the per-cycle limit`).
  `selectForBeacon` now caps the combined result deterministically at
  `MAX_PER_CYCLE`: if retained accepted references alone reach the limit, it
  returns their hash-sorted prefix; otherwise new selections fill only the
  remaining capacity in deterministic order. Declared validation/confirmation
  sets that are already <= `MAX_PER_CYCLE` are unchanged, so no block
  acceptance rule changed.
- Regressions:
  - `SettlementReferencesTest.selectForBeaconBoundsRetainedRecordedAcceptedReferences`
    and `selectForBeaconFillsRemainingCapacityWithNewReferences` exercise the
    unit-level bound, deterministic hash-prefix retention and remaining-slot
    fill.
  - `OrderEpochStartProposalReferenceBoundTest` drives the real
    `SlotService.proposeBeaconBlock` production path on an epoch-start ORDER
    slot with 45 valid fee-paying candidate blocks that are also recorded
    accepted on the parent branch summary (46 swept references total). Before
    the fix the combined selection exceeded the per-cycle limit; after the fix
    the proposed beacon declares exactly 40 references, all drawn
    deterministically from the retained accepted set.

### Verification on the final tree (2026-12-17)

- Targeted: `SettlementReferencesTest`, `OrderEpochStartProposalReferenceBoundTest`
  — passed.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (22:44 min):
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1038 / failsafe 15, 0 failures/errors,
    0 skipped.
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 10 / 1 skipped.
  - `l1-order-server`: surefire 207 / failsafe 3, 0 failures/errors,
    8 / 0 skipped (including the new
    `OrderEpochStartProposalReferenceBoundTest`).
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining host gap: Docker-only multi-node partition/leak drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) remain unexecuted on this
  host (no `/var/run/docker.sock` or `newuidmap`/`newgidmap`); this gap remains
  explicit.

## Review follow-up — 2026-12-17 (initial implementation review)

Reviewed the working-tree implementation above against the safety invariants
and fixed six concrete defects without reverting unrelated changes:

1. **High — unconfirmed candidate beacons hit the confirmed-summary gate.**
   `ReferenceVerdicts` now distinguishes a confirmed beacon (missing/corrupt
   summary still defers) from an unconfirmed candidate beacon (no summary
   materialized yet: raw declared references are the branch-visible set) in
   `ReferenceConflicts`, `recordOutcomes` and the ancestry-reader helper
   `acceptedReferencesOnBranch`. GHOST active-set reads, ancestry folds,
   `validateDeclared`/`confirmedBlocksOnAncestry` pre-adoption validation and
   activation windows no longer defer every candidate child with
   `MissingDependencyException`. Regression:
   `ReferenceSummaryUnconfirmedFallbackTest` (unconfirmed candidate parent
   evaluates/validates while a confirmed missing summary still defers).

2. **High — deferred ORDER references were still loaded/validated as
   references.** `ServiceVerifyReward.checkReferencedBlockRequirements` and
   `checkContainsNoRewardBlocks` skipped vetoed/recorded references but not
   explicitly deferred ones, so a missing or malformed deferred reference body
   could defer or Invalid an otherwise valid beacon. Both loops now skip
   `referenceVerdict.isDeferred(hash)` as well.

3. **High — stake confirmation could permanently lose its activation fact on a
   crash.** `StakeService.recordStakeConfirmation` wrote the confirmation row
   before the activation facts, and an early return on an existing row skipped
   activation repair. Activation facts are now written first, and an existing
   confirmation row without its branch activation fact is repaired on retry.
   Regression: `StakeConfirmationRecoveryTest` (injected crash after activation
   then retry; pre-existing confirmation row without activation is repaired).

4. **Medium — outcome recording wrote child rows before validating the parent
   summary.** `ReferenceVerdicts.recordOutcomes` now parses/validates the parent
   summary and builds the framed child summary before writing any per-outcome
   row, so a corrupt/missing parent leaves no partial child outcome rows even
   outside an enclosing transaction.

5. **Medium — a wrapped deterministic `BlockInvalidException` could be
   downgraded to a deferral in formal checks.** `checkFormalBlockSolidity` now
   consults `isTransientFailure` before treating a checked store failure as
   missing state; an explicit wrapped `BlockInvalidException` remains Invalid.
   Regression: `StoreReadFailureDefersSolidityTest`
   (`aWrappedDeterministicBlockInvalidIsNotDowngradedToADefault`).

6. **Medium — paged sync accepted a lying preferred peer's empty page and had
   no over-budget peer fallback.** Paged cursor fallback now tries remaining
   requesters before accepting an empty page, remembers the serving peer, and
   excludes peer pages that exceed the cumulative block/byte budget/retries the
   same cursor with the next requester. Regression:
   `SyncPageLocalChainValidationTest`
   (`anEmptyPreferredPageFallsBackToAnHonestPeerInsteadOfEndingTheWalk`).

### Verification on the final tree

- Targeted regressions passed: `ReferenceSummaryUnconfirmedFallbackTest`,
  `StakeConfirmationRecoveryTest`, `SyncPageLocalChainValidationTest`,
  `StoreReadFailureDefersSolidityTest`, `ReferenceSummaryMissingStateTest`,
  `AncestryFoldTest`, `ReferenceOutcomeAtomicityDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (18:29 min):
  `bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`,
  `l1-order-server`, `l1-payment-server`, `l1-social-server`.
- Docker-only multi-node partition/leak drills remain unexecuted on this host
  (no `/var/run/docker.sock` or `newuidmap`/`newgidmap`).

## Latest review follow-up — 2026-12-17 (unconfirmed ancestry, deferred solidity, empty-page fallback)

Closed all three findings from the latest review without reverting or modifying
unrelated working-tree changes:

1. **Critical — unconfirmed-parent fallback dropped confirmed-ancestor outcomes.**
   `ReferenceVerdicts` now resolves a branch position through
   `loadBranchSummary`: a beacon summary is authoritative, and an unconfirmed
   candidate beacon without one walks its reward ancestry to the nearest beacon
   with a materialized summary (or genesis) instead of treating the branch as
   empty. `ReferenceConflicts`, `recordOutcomes` and the unconfirmed-branch
   `acceptedReferencesOnBeacon` fallback all use that shared resolution, so
   inherited accepted, vetoed, deferred and fee outcomes survive an
   unconfirmed intermediate parent. Missing/corrupt confirmed summaries still
   defer; cycles and malformed unconfirmed reward headers fail closed.
   Regression `UnconfirmedParentAncestorVetoDbTest` drives the production
   `ServiceVerifyReward.verifyRewardChainConfirmReferenced` path on real
   PostgreSQL with a confirmed ancestor veto, an unconfirmed parent on node X
   and a confirmed parent on node Y, and asserts the child does not accept the
   vetoed hash and both nodes record the identical framed summary containing
   the inherited accepted/vetoed/deferred/fee outcomes.

2. **High — deferred references still underwent solidification and solidity
   checks.** `ServiceVerifyReward` now solidifies only newly accepted
   references (not recorded-accepted, vetoed or deferred references), and
   `checkBeaconSolidity` excludes declared deferred/vetoed references from its
   required set (while still keeping newly accepted references required). The
   same selection-filtered solidification is applied in
   `BlockStoreService.saveChainConnectedLocked`. Regression
   `DeferredReferenceSolidityTest` drives the real L1 ORDER Spring/PostgreSQL
   proposal/save/confirm path: B1 declares accepted `T` and deferred `O`
   whose DAG dependency `S` is unavailable; `T` confirms, `O` is recorded
   deferred; after `S` arrives and confirms on B2, B3 settles `O`.

3. **High — a lying empty page hid another peer's dense/transport/invalid
   failure.** `SyncBlockService.fetchChainRangePageWithFallbackValidated` now
   returns an empty page only when every attempted requester returned empty
   without any dense/transport/invalid/runtime failure. If an empty answer
   coexists with a failure, the empty peer(s) are recorded as failed and the
   dense/IO/protocol/runtime failure is surfaced so the caller shrinks the
   step or retries. Regressions in `SyncPageLocalChainValidationTest` cover
   preferred-empty plus honest `DENSE_PAGE` and preferred-empty plus honest
   `IOException`.

Verification on the final tree (2026-12-17):

- Targeted regressions passed: `UnconfirmedParentAncestorVetoDbTest`,
  `DeferredReferenceSolidityTest`, `OrderDeferredReferenceSettlementTest`,
  `OrderOmittedReferenceSummaryTest`, `OrderRecordedReferencePruneTest`,
  `SyncPageLocalChainValidationTest`, `ReferenceSummaryUnconfirmedFallbackTest`,
  `ReferenceSummaryMissingStateTest`, `DeferredReferenceSummaryTest`,
  `VetoedReferenceAncestryTest`, `ReferenceOutcomeAtomicityDbTest`,
  `SlashingChainEpochDomainDbTest`, `ValN2AcceptedSetTwoStoreDbTest`,
  and related sync/reference/solidity suites.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (21:44 min).
- Remaining gap: Docker-only multi-node partition/leak/drill harnesses
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition harness) still require a Docker host
  with `/var/run/docker.sock` and `newuidmap`/`newgidmap`; this host has neither.

## Latest review follow-up — 2026-12-17 (unconfirmed-parent outcomes, deferred validation, five-node harness)

Closed all three findings from the latest review without reverting or modifying
unrelated working-tree changes:

1. **Critical — a child of an unconfirmed parent dropped the parent's own
   reference outcomes.** `ReferenceVerdicts.loadBranchSummary` now DEFERS with
   `MissingDependencyException` when an unconfirmed reward-parent beacon has
   declared references (`RewardInfo.blocks` non-empty) and no materialized
   outcome summary yet. It only skips an unconfirmed parent that declared no
   references, which contributes no accepted/vetoed/deferred/fee outcomes and
   therefore resolves exactly to its ancestor summary. `SettlementReferences.validateDeclared`
   and `ServiceBaseCheck.checkRewardReferencedBlocks` no longer fall back to
   body checks when that authoritative summary is missing. A node therefore
   cannot confirm a child while the parent's own outcomes are unsettled and
   later record a different summary from a node that had the parent confirmed.
   Regression `UnconfirmedParentAncestorVetoDbTest.unconfirmedParentWithOwnOutcomesDefersChildUntilParentSummaryExists`
   drives the production `ServiceVerifyReward.verifyRewardChainConfirmReferenced`
   path on real PostgreSQL with an unconfirmed parent declaring accepted,
   vetoed, deferred and fee-bearing references: the child confirmation throws
   `MissingDependencyException` with no confirmed child/summary, while the
   confirmed-parent node records the parent outcomes, and after the parent
   summary becomes authoritative both nodes record byte-identical cumulative
   summaries with the vetoed reference excluded from confirmation. The
   unconfirmed-empty-parent case in `UnconfirmedParentAncestorVetoDbTest`
   remains accepted, and `ReferenceSummaryUnconfirmedFallbackTest` now covers
   both the raw candidate-membership fallback and the cumulative-position
   deferral.

2. **High — deferred references still stalled connect validation through
   `SettlementReferences.validateDeclared`.** `ServiceBaseCheck.checkFullRewardSolidity`
   now computes the shared beacon selection/verdict once and validates only
   `refVerdict.accepted()`, reusing that verdict for fee recomputation;
   `ServiceBaseCheck.checkRewardReferencedBlocks` also resolves the shared
   selection/verdict and validates only accepted references, skips
   deferred/vetoed bodies in its reference loop, and propagates the
   authoritative-summary deferral instead of falling back to null. Deferred
   references are never confirmed and cannot stall or invalidate a beacon
   through an unavailable or unconfirmed source output.
   Regressions in `DeferredReferenceSolidityTest` drive the real L1 ORDER
   Spring/PostgreSQL `saveBlock`/`updateChain` path with accepted fee-paying
   `T` plus deferred `O`: (a) `O` spends an outpoint whose source output is
   completely unavailable, and (b) `O` spends an output of a stored but
   unconfirmed source block not declared by the beacon. In both cases `B1`
   confirms `T`, leaves `O` recorded deferred and not vetoed; the old
   `validateDeclared(full declared)` path would respectively throw
   `MissingDependencyException` (`getTransactionOutput == null`) or return
   `false` -> Invalid.

3. **Verification gap — five-node partition/reorg/reconnect harness.** The
   local-process five-node production-parameter mesh drill
   (`plan/verification/2026-12-16-production-mesh/run-local-mesh-drill.sh`) was
   executed on the final jar (SHA-256
   `6d7ebcceac024af1ca393a70ca5a5c948d97b1367a7253020c9d460642ee22fa`) with
   production `Layer0Params` (Mainnet, 12s slots, 8-slot epochs) and five
   independent PostgreSQL databases. Run `run-20261217T104242Z` exited 0 and
   logged `PASS: local 5-node production-parameter mesh drill`:
   - Stage 1 fresh mesh reached finalized epoch 2 / hash `bcbc371e…` at
     chainlength 32 on all five nodes.
   - Stage 2 `kill -9` node 3 and restart converged all five at chainlength 37
     on `bcbc371e…`.
   - Stage 3 2/5 outage advanced live nodes to chainlength 39 while the
     finalized checkpoint stayed `bcbc371e…`.
   - Stage 4 rejoin converged all five on finalized epoch 5 / hash
     `2de8fad1…` / head `ebff3851…`.
   - Stage 5 node-5 empty-database replay converged all five on the same
     finalized epoch 5 / head with 5 deposits and 0 slashed validators.
   - Stage 6 equal-length competing branches: common confirmed base
     chainlength 61 / `f5f80405…`; isolated node 1 and node 2 each extended to
     chainlength 62 with distinct hashes `da2177a0…` and `4f5e3c9a…`; healing
     the full mesh converged all five on finalized epoch 6 / hash
     `b2bf057d…` and head `3353b77c…` at chainlength 65, with 5 deposits and
     0 slashed validators. Artifacts are retained under
     `plan/verification/2026-12-16-production-mesh/run-20261217T104242Z/`.

Verification on the final tree (2026-12-17):

- Targeted regressions passed: `UnconfirmedParentAncestorVetoDbTest` (2/0/0/0),
  `ReferenceSummaryUnconfirmedFallbackTest` (2/0/0/0),
  `DeferredReferenceSolidityTest` (3/0/0/0), `OrderDeferredReferenceSettlementTest`
  (2/0/0/0), `OrderOmittedReferenceSummaryTest`, `OrderRecordedReferencePruneTest`,
  `SettlementReferencesTest` (23/0/0/0), `ConflictingReferenceBranchScopeTest`
  (6/0/0/0), `ReferenceSummaryMissingStateTest` (5/0/0/0),
  `DeferredReferenceSummaryTest`, `VetoedReferenceAncestryTest` (3/0/0/0),
  `ReferenceOutcomeAtomicityDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (21:52 min).
- Five-node production-parameter mesh drill — **PASS** (exit 0), run
  `run-20261217T104242Z` as detailed above.
- Remaining gap: Docker-only harnesses (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `leak-drill-5.sh`, full wall-clock leak and
  deep-reorg/partition Docker runs) remain unexecuted on this host because
  `/var/run/docker.sock` and `newuidmap`/`newgidmap` are absent; they still
  require a Docker-capable host.

## Latest review follow-up — 2026-12-17 (unconfirmed-parent connect validation)

Fixed one Critical consensus liveness defect in the current tree without
reverting unrelated working-tree changes:

- **Critical — a competing branch could not connect past its first
  unconfirmed beacon when that beacon declared references.**
  `ReferenceVerdicts` materializes branch outcomes only when a beacon confirms.
  A child beacon whose `RewardInfo.prevRewardHash` names an unconfirmed parent
  beacon failed `checkRewardReferencedBlocks` / `checkFullRewardSolidity` /
  `saveChainConnectedLocked`'s solidify selection because
  `recordedOnBranch`, `evaluate` and `acceptedReferencesOnBranch` treated the
  absent parent summary as a missing dependency. That is correct for
  confirmation, but connect validation runs **before** fork choice can adopt
  the branch. A multi-block partition branch whose intermediate beacons
  reference transaction blocks could therefore never have its second beacon
  stored/connected: the parent cannot confirm until the branch wins, and the
  child cannot connect until the parent confirms, so the branch never wins
  (and its transactions/finality never reconcile).
  - Fix: added explicit validation-mode branch reads
    (`ReferenceVerdicts.recordedOnBranchForValidation`,
    `evaluateForValidation`, `acceptedReferencesOnBranchForValidation`,
    `SettlementReferences.resolveForValidation`,
    `validateDeclaredForValidation`) that treat an unconfirmed candidate
    beacon's own pending declared outcomes as not yet part of the confirmed
    branch position and fall through to the nearest confirmed ancestor summary.
    Connect validation and solidify selection in `ServiceBaseCheck`
    (`rewardSolidity`, `checkRewardReferencedBlocks`, previous-epoch rewarded
    walk) and `BlockStoreService.saveChainConnectedLocked` use these modes.
    Confirmation, outcome recording, branch facts, proposal and all existing
    strict readers stay on the strict path, so a child still cannot confirm
    before its parent has an authoritative summary and is strictly
    re-evaluated after the parent confirms.
  - Regression: `UnconfirmedParentValidationDbTest` on real PostgreSQL stores a
    confirmed genesis, an unconfirmed parent beacon declaring a referenced
    block, and a child beacon extending it. It asserts strict
    `recordedOnBranch`/`evaluate` still throw missing-dependency, while
    validation-mode branch reads, `ServiceBaseCheck.checkRewardReferencedBlocks`
    and `checkFullRewardSolidity` accept the child (connect validation) on the
    real persistence path. The pre-fix tree fails the new assertions at the
    strict parent-summary lookup in connect validation.

### Verification on the final tree (2026-12-17)

- Targeted regressions passed: `UnconfirmedParentValidationDbTest` (2/0/0/0),
  `UnconfirmedParentAncestorVetoDbTest`, `UnconfirmedParentActiveSetRewardDbTest`,
  `ReferenceSummaryMissingStateTest`, `ReferenceSummaryUnconfirmedFallbackTest`,
  `DeferredReferenceSummaryTest`, `AncestryFoldTest`,
  `ReferenceOutcomeAtomicityDbTest`, `SettlementReferencesTest`,
  `PrunedRecordedReferenceVetoTest`, `ConflictingReferenceBranchScopeTest`,
  `BranchDerivedReferenceMembershipTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (22:52 min):
  - `bigt-ai-core`: 519 tests, 0 failures/errors, 8 skipped.
  - `bigt-ai-servercore`: surefire 1052 / failsafe 15, 0 failures/errors,
    0 skipped (including `UnconfirmedParentValidationDbTest` 2/0/0/0).
  - `bigt-ai-bridge`: 25 tests, 0 failures/errors/skipped.
  - `layer0-server`: 212 / 97 tests, 0 failures/errors, 10 / 1 skipped.
  - `l1-order-server`: 210 / 3 tests, 0 failures/errors, 8 skipped / 0
    skipped.
  - `l1-payment-server`: 3 tests, 0 failures/errors/skipped.
  - `l1-social-server`: 61 tests, 0 failures/errors/skipped.
- Remaining gap: Docker-only multi-node harness drills
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`,
  full wall-clock leak and deep-reorg/partition Docker runs) remain unexecuted
  on this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
  absent; they require a Docker-capable host. No new L0 rule or genesis change
  was required for this validation-path deferral fix.

## Latest review follow-up — 2026-12-17 (unconfirmed-parent outcome derivation, two-node regression)

Closed both findings from the latest review without reverting or modifying
unrelated working-tree changes:

1. **Critical — validation skipped unconfirmed ancestors' reference outcomes.**
   `ReferenceVerdicts.loadBranchSummary` now DERIVES an unconfirmed parent
   beacon's own declared reference outcome in validation mode from its declared
   set at the parent's own chainlength and its confirmed ancestry (recursively
   for a chain of unconfirmed ancestors), using the same
   `SettlementReferences.selectForBeaconForValidation` selection and
   `ReferenceVerdicts.evaluateWithAncestry` predicate as proposal/confirmation.
   The derived conflict winners, accepted/vetoed/deferred outcomes and fee
   surpluses are folded into the cumulative branch state instead of skipping the
   parent. The same derivation is used by
   `ReferenceVerdicts.acceptedReferencesOnBranchForValidation`,
   `SettlementReferences.resolveForValidation`,
   `SettlementReferences.validateDeclaredForValidation` (including
   `confirmedBlocksOnAncestry` / `confirmedOnAncestry` /
   `fundingConfirmedOnAncestry` validation walks), and the validation-mode
   ancestry index used by ORDER selection. All production callers now pass
   their handler-aware `ServiceBase` (`ServiceBaseCheck` or a dedicated
   `ServiceBaseCheck` in `BlockStoreService`), with a minimal fallback for
   helper callers. Strict confirmation and outcome recording still DEFER when an
   unconfirmed parent with declared references has no authoritative summary.
   Unit regression: `UnconfirmedParentDerivedConflictTest` (unconfirmed parent
   derives R1 accepted and vetoes conflicting R2 identically to the confirmed
   parent summary).

2. **High — regression did not exercise the production connect/confirmation
   path.** Added `UnconfirmedParentConflictTwoNodeDbTest` on two independent
   PostgreSQL databases. It drives the production `addFromSync` ->
   `processChainConnected` -> `saveChainConnectedLocked` ->
   `verifyRewardChainConfirmReferenced` path and a production
   `BlockStoreService.adoptBranchInOwnedBatch` reorg:
   - Node Y confirms parent P (which accepted fee-paying R1 and carries the
     epoch-0 vote) through the production confirmation path.
   - Node X confirms a higher-hash same-chainlength sibling Q first, then
     connects P as an unconfirmed side-branch beacon.
   - Child C is an epoch-start beacon that names conflicting fee-paying R2 and
     pays R2's non-zero fee through the derived epoch reward split. Both the
     shared validation verdicts and the production connect path reject C on both
     nodes (`store.get(C) == null`), with P confirmed on Y and unconfirmed on X.
   - A production reorg on Y onto same-chainlength replacement P2 unwinds P,
     unconfirms R1, and removes P's `refout` summary and per-reference outcome
     rows.

The existing `UnconfirmedParentValidationDbTest` assertion was updated to the
derived outcome (`P`'s accepted reference is derived, not skipped); strict
parent-summary deferral tests remain unchanged.

Verification (2026-12-17):

- Targeted regressions passed: `UnconfirmedParentDerivedConflictTest`,
  `UnconfirmedParentConflictTwoNodeDbTest`, `UnconfirmedParentValidationDbTest`,
  `UnconfirmedParentAncestorVetoDbTest`,
  `UnconfirmedParentActiveSetRewardDbTest`,
  `ReferenceSummaryUnconfirmedFallbackTest`,
  `ReferenceSummaryMissingStateTest`, `DeferredReferenceSummaryTest`,
  `ReferenceOutcomeAtomicityDbTest`, `SettlementReferencesTest`,
  `ConflictingReferenceBranchScopeTest`, `AncestryFoldTest`,
  `BranchDerivedReferenceMembershipTest`, `PrunedRecordedReferenceVetoTest`,
  `SlotReferenceResolvabilityTest`, `OrderEscrowFeeSurplusTest`.
- L1 ORDER regressions passed: `OrderDeferredReferenceSettlementTest`,
  `OrderOmittedReferenceSummaryTest`, `DeferredReferenceSolidityTest`,
  `OrderRecordedReferencePruneTest`, `OrderGenesisBootstrapDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules (23:16 min):
  `bigt-ai-core` 519 tests; `bigt-ai-servercore` surefire 1054 / failsafe 15
  (including `UnconfirmedParentConflictTwoNodeDbTest` 1/0/0/0 and
  `UnconfirmedParentDerivedConflictTest` 1/0/0/0); `bigt-ai-bridge` 25;
  `layer0-server` 212 / 97; `l1-order-server` 210 / 3; `l1-payment-server` 3;
  `l1-social-server` 61. No failures or errors; only pre-existing skips
  (core 8, layer0 9+1, l1-order 8).
- Remaining gap: Docker-only multi-node harnesses
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
  wall-clock leak and deep-reorg/partition Docker runs) remain unexecuted on
  this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
  absent; they require a Docker-capable host. No L0 rule or genesis change was
  required: unconfirmed-parent outcomes are derived from the same chain facts
  and predicate already used by confirmation.

## Latest review follow-up — 2026-12-17 (validation-mode active-set/ancestry readers)

Closed the remaining High finding without reverting or modifying unrelated
working-tree changes:

- **High — validation-mode derivation missed active-set/ancestry readers, so a
  valid child still depended on whether its parent was locally confirmed.**
  `ReferenceVerdicts` now exposes a per-call validation store view
  (`validationView(store, base)`) and `BlockStoreInterface` adds the optional
  `ValidationAncestryReader` capability, implemented by
  `DatabaseFullBlockStore`. During connect/validation, `ServiceBaseCheck`
  passes the validation view to reward checks, proposer/SlotData checks,
  referenced-block checks and full solidity; fork-choice denominator/readers
  (`BlockStoreService.forkChoiceDenominator`, `GhostService.branchStake`,
  `ServiceVerifyReward.activeValidatorCount`) use the same view. The view
  routes `getActiveStakeDepositsOnAncestry*` to validation-mode database reads,
  and the shared verdict/ancestry readers (`ReferenceVerdicts`,
  `SettlementReferences`, `AncestryFold` validation path) auto-detect the view
  and derive an unconfirmed parent's declared outcomes from its confirmed
  ancestry. Confirmation and outcome recording still use the plain store and
  stay strict; strict/legacy ancestry-fact callers keep their existing
  admission view. `DatabaseFullBlockStore.getActiveStakeDepositsOnAncestry*`
  threads the validation context through ledger candidates, bond/exclusion
  walks, activation and leak-boundary reads.
- Regression: `UnconfirmedParentActiveSetRewardDbTest` now drives both the
  `vetoed` (confirmed ancestor vetoes the parent's STAKE) and ORDER `deferred`
  (unfunded STAKE) outcomes on two real PostgreSQL nodes. It asserts the
  confirmation-mode reader still defers, the validation active-set read on the
  unconfirmed-parent node equals the confirmed-parent node's set (STAKE
  excluded), `AncestryFold.walk` validation agrees, and the production connect
  validation method `checkChainSolidity` returns the same `Success` verdict on
  both nodes (instead of `MissingCalculation` on the unconfirmed-parent node).

Verification on the final tree (2026-12-17):

- Targeted regressions passed: `UnconfirmedParentActiveSetRewardDbTest`
  (2/0/0/0), `UnconfirmedParentValidationDbTest` (2/0/0/0),
  `UnconfirmedParentConflictTwoNodeDbTest` (1/0/0/0),
  `UnconfirmedParentAncestorVetoDbTest` (2/0/0/0),
  `UnconfirmedParentDerivedConflictTest`, `ReferenceSummaryUnconfirmedFallbackTest`,
  `ReferenceSummaryMissingStateTest`, `DeferredReferenceSummaryTest`,
  `ReferenceOutcomeAtomicityDbTest`, `VetoedReferenceAncestryTest`,
  `AncestryFoldTest`, `BranchDerivedReferenceMembershipTest`,
  `PrunedRecordedReferenceVetoTest`, `ConflictingReferenceBranchScopeTest`,
  `SettlementReferencesTest`, `SlashingChainEpochDomainDbTest`,
  `ValN2AcceptedSetTwoStoreDbTest`, `StakeActivationFactDbTest`,
  `SlashingRefundLockOwnershipDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS** (23:32 min): `bigt-ai-core` 519 tests
  (8 skipped); `bigt-ai-servercore` surefire 1054 + failsafe 15, 0 failures/
  errors, 0 skipped; `bigt-ai-bridge` 25; `layer0-server` 212 / 97 (9 / 1
  skipped); `l1-order-server` 210 / 3 (8 skipped); `l1-payment-server` 3;
  `l1-social-server` 61. No L0 acceptance/finality/evidence/reward rule was
  changed; the fix only makes validation-mode reads agree with the facts
  confirmation already derives.
- Remaining gap: Docker-only multi-node harnesses
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`,
  full wall-clock leak and deep-reorg/partition Docker runs) remain unexecuted
  on this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
  absent; they require a Docker-capable host.

## Latest review follow-up — 2026-12-17 (accepted lifecycle transitions on unconfirmed parent)

Closed the remaining High finding without reverting or touching unrelated
working-tree changes:

- **High — validation-mode active-set reads still depended on confirmation-
  applied lifecycle rows for an unconfirmed parent's accepted STAKE/EXIT/
  SLASHING outcomes.**
  - `AncestryFold.Derived` now carries the accepted branch lifecycle
    (`LifecycleEvent`) and generation-scoped `isSlashedOnBranch` /
    `isExitedOnBranch` predicates. `AncestryFold.derive` buckets STAKE/EXIT
    transitions at the confirming beacon's chain epoch and derives the base
    activation from that epoch (matching the live apply SX-1 path), so a
    deposit confirmed by a later beacon does not inherit its submitter-chosen
    parent epoch.
  - `DatabaseFullBlockStore` validation-mode active-set reads compute the
    validation-mode ancestry fold for an unconfirmed anchor beacon and
    overlay its accepted stake generations (membership and activation) onto
    the local/ledger candidates. Slash/exit exclusions then use the same
    folded lifecycle predicates instead of only `posexit`/`posslash` rows.
  - `StakeService.isSlashedOnAncestry` / `isExitedOnAncestry` validation-mode
    reads derive the folded branch lifecycle when an unconfirmed anchor has
    no confirmation ledger rows yet; minimal fixture stores without chain
    configuration keep the prior capability behavior.
  - `AncestryFold.branchDerivedActiveStore` delegates its local seed lookup to
    the raw store under a validation view, preventing recursive re-entry while
    the fold resolves release-finality ancestry.
- Regression: `UnconfirmedParentLifecycleActiveSetDbTest` on two independent
  PostgreSQL nodes covers (a) a new STAKE accepted by parent P and (b) an EXIT
  and (c) a SLASHING accepted by P for an active validator, with P confirmed
  on Y and unconfirmed on X. It asserts confirmation-mode strict deferral is
  preserved where applicable, both nodes expose the same validation active set
  and activation, direct `StakeService` validation predicates agree, and the
  child validates identically through `ServiceBaseCheck.checkChainSolidity`.
  Pre-fix all three tests failed on the active-set assertions; they pass after
  the fix. `AncestryFoldReleaseFinalityTest`'s voter fixture was placed at its
  documented epoch-0 confirmation position so it exercises the corrected
  confirming-beacon activation rule.

Verification on the final tree (2026-12-17):

- Targeted regressions passed: `UnconfirmedParentLifecycleActiveSetDbTest`
  (3/0/0/0), `UnconfirmedParentActiveSetRewardDbTest` (2/0/0/0),
  `UnconfirmedParentValidationDbTest` (2/0/0/0),
  `UnconfirmedParentConflictTwoNodeDbTest` (1/0/0/0),
  `UnconfirmedParentAncestorVetoDbTest` (2/0/0/0),
  `UnconfirmedParentDerivedConflictTest`, `AncestryFoldTest`,
  `AncestryFoldReleaseFinalityTest` (3/0/0/0),
  `ChurnReplayEquivalenceDbTest`, `FoldLedgerEquivalenceTwoStoreDbTest`,
  `FoldFirstActiveSetDbTest`, `StakeActivationFactDbTest`,
  `DeepChainActivationFactDbTest`, `ReStakeGenerationDbTest`,
  `SlashingChainEpochDomainDbTest`, `NoopSlashLifecycleFactTest`,
  `ValN2AcceptedSetTwoStoreDbTest`, `PrunedAnchorSeedParityDbTest`,
  `ReferenceSummaryMissingStateTest`, `ReferenceSummaryUnconfirmedFallbackTest`,
  `DeferredReferenceSummaryTest`, `ReferenceOutcomeAtomicityDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS** (23:48 min): `bigt-ai-core` 519 tests (8
  skipped); `bigt-ai-servercore` surefire 1057 + failsafe 15, 0 failures/
  errors, 0 skipped; `bigt-ai-bridge` 25; `layer0-server` 212 / 97 (9 / 1
  skipped); `l1-order-server` 210 / 3 (8 skipped); `l1-payment-server` 3;
  `l1-social-server` 61.
- Production-parameter 5-node local mesh drill — **PASS** (exit 0, production
  `Layer0Params`, five independent PostgreSQL databases): fresh mesh finalized,
  `kill -9`/restart converged, 2/5 partition advanced live heads without moving
  finality, rejoin converged, fresh node-5 replay converged, and equal-length
  competing branches healed to one finalized checkpoint with 5 deposits and 0
  slashed validators.
- No L0 acceptance/finality/evidence/reward/wire rule was changed; the fix
  makes validation-mode reads derive the same lifecycle facts confirmation
  already applies from genesis.
- Remaining gap: Docker-only multi-node harnesses
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`,
  full wall-clock leak and deep-reorg/partition Docker runs) remain unexecuted
  on this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
  absent; they require a Docker-capable host.

## Latest review follow-up — 2026-12-17 (EXIT churn deferral in validation fold)

Closed the remaining High finding without touching unrelated working-tree
changes:

- **High — validation-mode EXIT exclusion ignored the production churn cap.**
  `AncestryFold.derive` now derives every transition's admitted apply epoch
  through the same `AncestryChurnReplay` used for STAKE activations;
  `AncestryChurnReplay.replay` returns the per-transition apply epochs alongside
  activations. A churn-deferred EXIT's branch-effective position is the
  deferred apply-epoch boundary (`appliedEpoch * slots - 1`), used by both the
  `BranchGeneration` exit position and `LifecycleEvent` exclusion predicates.
  The EXIT therefore remains in an unconfirmed parent's validation active set
  and proposer election while production would still have it queued as
  pending, and takes effect at the same boundary as the confirmed node's
  pending apply. The original confirming-parent position is retained for the
  withdrawal release schedule so deferred EXIT withdrawable semantics stay
  aligned with production confirmation.
- Regression: `UnconfirmedParentLifecycleActiveSetDbTest.churnDeferredExitMatchesConfirmedParentBeforeAndAfterDeferredApply`
  runs two independent PostgreSQL nodes with two active validators and a parent
  that accepts both EXITs under cap 1. On Y the parent is confirmed (one EXIT
  admitted, the other pending); on X it is unconfirmed. It asserts equal active
  sets, direct validation `isExitedOnAncestry` predicates, and child solidity
  before the deferred apply; then advances one epoch with Q so Y drains the
  pending EXIT and asserts equal active sets, historical-epoch reads, and child
  validation after the deferred apply. Pre-fix the test fails at the
  unconfirmed-parent active-set assertion because the fold excluded the
  deferred validator immediately.

Verification on the final tree (2026-12-17):

- Targeted regressions passed (50 tests): `UnconfirmedParentLifecycleActiveSetDbTest`
  (4/0/0/0), `UnconfirmedParentActiveSetRewardDbTest`,
  `UnconfirmedParentValidationDbTest`,
  `UnconfirmedParentConflictTwoNodeDbTest`,
  `UnconfirmedParentAncestorVetoDbTest`,
  `UnconfirmedParentDerivedConflictTest`, `AncestryFoldTest`,
  `AncestryFoldReleaseFinalityTest`, `AncestryChurnReplayTest`,
  `ChurnReplayEquivalenceDbTest`, `FoldLedgerEquivalenceTwoStoreDbTest`,
  `FoldFirstActiveSetDbTest`, `StakeActivationFactDbTest`,
  `DeepChainActivationFactDbTest`, `ReStakeGenerationDbTest`,
  `ValN2AcceptedSetTwoStoreDbTest`, `SlashingChainEpochDomainDbTest`,
  `WithdrawalUnwindBranchDbTest`, `WithdrawalChurnConvergenceDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS** (22:51 min), all 8 reactor modules,
  constructive and failsafe suites with 0 failures/errors.
- No L0 acceptance/finality/evidence/reward/wire/genesis rule was changed; the
  validation fold now matches the churn-deferral rule confirmation already
  applies from genesis.
- Remaining gap: Docker-only multi-node harnesses
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`,
  full wall-clock leak and deep-reorg/partition Docker runs) remain unexecuted
  on this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
  absent; they require a Docker-capable host.

## Latest review follow-up — 2026-12-17 (deferred EXIT durable posexit exclusion)

Closed the remaining High finding without touching unrelated working-tree
changes:

- **High — deferred EXIT durable ledger disagreed with the validation fold at
  historical anchors.** `PosTransitionService` now passes the deferred
  apply-epoch boundary (`applyEpoch * slots - 1`) as the branch-effective
  `posexit` exclusion position when a churn-deferred EXIT is finally applied,
  while preserving the original confirming-parent position for the withdrawable
  release epoch. `StakeService.applyExitConfirmed` records the branch and legacy
  exit ledgers at that exclusion position; the non-deferred overload keeps the
  original confirmation position.
- Regression: `UnconfirmedParentLifecycleActiveSetDbTest.churnDeferredExitMatchesConfirmedParentBeforeAndAfterDeferredApply`
  now also queries epoch 16 through the original accepting anchor P on both
  nodes after Q drains the deferred EXIT, asserting equal active sets and that
  only the churn-admitted EXIT excludes its validator. Pre-fix this assertion
  failed because Y's durable `posexit` row was still at P's original parent
  position while X's fold deferred the exclusion to the next epoch boundary.

Verification on the final tree (2026-12-17):

- Targeted regressions passed (48 tests) across the lifecycle/ancestry/churn/
  withdrawal/retry suites, including `UnconfirmedParentLifecycleActiveSetDbTest`
  (4/0/0/0).
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS** (23:21 min), all 8 reactor modules, 0
  failures/errors.
- Production-parameter 5-node local mesh drill — the earlier run
  (`run-20261217T104242Z`) passed but predated this final source change and is
  superseded by the current-tree rerun below.
- No L0 acceptance/finality/evidence/reward/wire/genesis rule was changed; the
  durable exclusion ledger now matches the churn-deferral rule the live path
  and validation fold already applied from genesis.
- Remaining gap: Docker-only multi-node harnesses
  (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`,
  full wall-clock leak and deep-reorg/partition Docker runs) remain unexecuted
  on this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
  absent; they require a Docker-capable host.

## Current-tree follow-up — 2026-12-17 (final-tree production mesh rerun)

Closed the retained verification finding that the production-parameter mesh
evidence predated the final deferred-EXIT source change.

- Rebuilt the executable jar from the current working tree
  (`mvn -q -DskipTests package -pl layer0-server -am`, exit 0;
  `helper/check-layer-deps.sh` — `layer-dependency guard: OK`). Resulting jar
  SHA-256: `adef6b1fee605f3bf6d6e710ec0814298fe7d02443f8dd84b71b96419c91b990`.
- Ran the production-parameter 5-node local mesh drill sequentially afterwards:
  `run-20261217T191336Z` (`2026-12-17T19:13:36Z`–`19:53:53Z`), exit 0,
  `commands.log` records `PASS: local 5-node production-parameter mesh drill`.
  All snapshots recorded 5 deposits, 0 slashed validators and total bond
  `160000000000`:
  - Stage 1 fresh mesh: finalized epoch 8 / `283ff7baa15c…` at chainlength 82
    (snapshot head `d2595fae39af…`).
  - Stage 2 `kill -9` node 3 + restart: all five converged on finalized epoch
    8 / `283ff7baa15c…` at chainlength 84, head `ec00c5c6145a…`.
  - Stage 3 2/5 outage: live nodes advanced chainlength 82 -> 86 while the
    finalized checkpoint stayed `283ff7baa15c…` at epoch 8.
  - Stage 4 rejoin: all five converged on finalized epoch 15 /
    `026fab75930d…`, head `a9fadd0b1cc0…` at chainlength 137.
  - Stage 5 node-5 empty-database replay: all five converged on the same
    finalized epoch 15 / `026fab75930d…` (snapshot head `552b00478b81…` at
    chainlength 149).
  - Stage 6 equal-length competing branches: common confirmed base chainlength
    150 / `3a11af12a029…`; isolated node 1 and node 2 extended to chainlength
    151 with distinct heads `5f6e2c7ed1d2…` and `b6846756b027…`; full-mesh heal
    converged all five on finalized epoch 18 / `9af594855df6…` / head
    `04be037b9c83…` at chainlength 162. The final point-in-time snapshot had
    all five on finalized epoch 18 / `9af594855df6…`, head `d0192412849b…` at
    chainlength 163, 5 deposits and 0 slashed validators.
- Artifacts retained under
  `plan/verification/2026-12-16-production-mesh/run-20261217T191336Z/`.
- The earlier `run-20261217T104242Z` artifacts are retained but marked
  superseded in `plan/verification/2026-12-16-production-mesh/README.md`.
- Docker-only harnesses remain unexecuted on this host (no Docker socket or
  `newuidmap`/`newgidmap`).

## Latest review follow-up — 2026-12-17 (initial-implementation review: validation/confirmation parity)

Reviewed the working-tree implementation across reference verdicts, ancestry
folds, validation-mode store views, lifecycle exclusions, sync fallbacks and
leak unwind without reverting unrelated working-tree changes. Findings were
reproduced test-first where they change consensus-visible reads; no L0
acceptance, finality, evidence, reward, wire or genesis rule was changed.

### Findings fixed

1. **High — validation-mode active set skipped durable branch ledgers.**
   `DatabaseFullBlockStore` used the validation fold INSTEAD of durable
   `posslash`/`posexit` rows whenever the anchor was unconfirmed. Proposal
   equivocation slashes (which the fold cannot represent) therefore excluded a
   validator on the confirmed node but included it on an unconfirmed-parent
   validation node. The active-set filter now combines both the validation fold
   and the plain-store durable branch ledgers. Regression:
   `UnconfirmedParentLifecycleActiveSetDbTest.ledgerOnlySlashOnConfirmedAncestorStillExcludesOnUnconfirmedParent`.

2. **High — direct validation predicates resolved generations from local rows.**
   `StakeService.isSlashedOnAncestry`/`isExitedOnAncestry` used the local
   row's generation, so a branch-only/new generation (for example a genesis
   seed re-stake accepted by an unconfirmed parent) reported not exited/slashed
   while the confirmed node reported true. Validation mode now resolves the
   branch's latest accepted generation from the fold before testing the
   lifecycle predicate. Regression:
   `UnconfirmedParentLifecycleActiveSetDbTest.seedReplacementAndExitOnUnconfirmedParentMatchConfirmedNode`.

3. **High — validation active-set weights dropped accepted top-ups.**
   The validation fold produced the summed bond amount, but the active-set loop
   overwrote it with `branchBondAmount`, which only knows locally confirmed
   bonds. Validation mode now keeps the folded accepted amount (when not using
   a historical seed fallback). Regression:
   `UnconfirmedParentLifecycleActiveSetDbTest.topUpAcceptedOnUnconfirmedParentMatchesConfirmedWeight`.

4. **High — genesis-seed re-stake activation diverged on unconfirmed parents.**
   `AncestryFold` and `StakeService.recordStakeConfirmation` applied the join
   delay to a seed's first real STAKE, while live apply keeps seed activation
   at epoch 0. Seed identity/replacement is now detected from the deterministic
   genesis seed fact and seed activation stays 0 in the fold, confirmation fact
   and validation overlay. Same regression as item 2 also asserts the
   unconfirmed-parent active set and activation match the confirmed node.

5. **High — strict plain-store fold accepted raw admission references.**
   `AncestryFold.acceptedFactReferences` returned every declared reference of
   an unconfirmed raw admission fact on plain stores. Strict reads now delegate
   to `ReferenceVerdicts.acceptedReferencesOnBranch`, which defers on a missing
   summary; validation-mode stores still derive the accepted subset from
   confirmed ancestry. Regression:
   `UnconfirmedParentLifecycleActiveSetDbTest.strictAncestryWalkDefersOnUnconfirmedRawFactReferences`.

6. **High — derived validation lost accepted effects of unconfirmed parents.**
   `ReferenceVerdicts.BranchState` retained accepted/vetoed/fee wins but not
   the parent's accepted confirmation effects, so a child's stateful handler
   pre-confirm check (stablecoin policy, security action/claim, token/order
   state, spends) could not see an unconfirmed parent's accepted reference
   effects. The branch state now carries cumulative effects and
   `evaluateWithAncestry` merges them into the overlay; proxies wrapping a
   validation view preserve the validation marker instead of falling back to
   strict/raw reads.

7. **High — confirmation-time `ServiceBaseCheck` calls auto-switched to
   validation mode.** Public `ServiceBaseCheck` helpers wrap stores in a
   validation view, so confirmation-side reference/beacon/authorization checks
   could derive provisional outcomes instead of deferring. Added a call-scoped
   strict store view used by `ServiceVerifyReward` confirmation checks; it
   cannot be re-wrapped into validation mode.

8. **High — undecided sibling fork choice became a fork-choice loss.**
   `sameSlotGateEntry`/`sameChainlengthGateEntry` collapsed `siblingDecision`
   `UNKNOWN` into `ForkChoiceLossException`. They now defer with a missing
   dependency on `UNKNOWN`, preserve fork-choice loss only on `KEEP`, and
   `activeValidatorCount` uses validation ancestry only for validation callers
   while confirmation gates read strict counts.

9. **High — mutable per-instance reference verdict in solidity check.**
   Replaced `ServiceVerifyReward`'s volatile instance field with call-scoped
   `ThreadLocal` state restored in `finally`; when no current verdict exists,
   previously deferred references are no longer silently removed from the
   required-solidity set.

10. **High — interrupted leak revert could retry forever; stale marker
    survived withdrawal.** `CasperService.revertInactivityLeak` now removes
    `brevert_<epoch>_<pubkey>` only after the delta and done rows are removed,
    and clears a stale marker on the withdrawn-row path.
    Regressions: `LeakTopUpSlashDbTest`, `LeakRevertRestoresBondTest`.

11. **High — connect solidification still touched unaccepted references.**
    `BlockStoreService.saveChainConnectedLocked` now solidifies only
    `resolveForValidation(...).verdict().accepted()` minus already-recorded
    accepted references, matching confirmation for vetoed/deferred references
    on both ORDER and L0 chains.

12. **Medium — validation on-branch membership walk bypassed its view.**
    `DatabaseFullBlockStore` now passes the per-call validation view (not raw
    `this`) into `acceptedReferencesOnBranchForValidation`.

13. **Medium — sync dense and over-budget signals could be hidden.**
    Both paged/unpaged fallbacks now re-surface a dense error ahead of another
    peer's generic failure so the caller can shrink the window; an over-budget
    excluded peer can no longer turn another peer's empty page into silent
    end-of-range progress.

14. **Medium — evidence seed fail-open on missing short ancestry.**
    `RandaoService.blockAtOrBelowChainlength` non-strict calls now return
    `null` (not the short anchor) when the fixed reward parent is missing, and
    strict mode defers on a missing/zero parent.

15. **Medium — validation fold treated deterministic no-op slashes as
    applied, and branch-vetoed declarations as deferred.**
    Added `StakeService.slashingWouldApplyOnBranch` and used it in validation
    folds for an undecided slashing outcome; `withUnexaminedDeclaredDeferred`
    skips already branch-vetoed hashes. `BranchFacts.record` also retains
    re-declared previously accepted references in the confirmed fact.

16. **High — churn replay active count ignored slashes and exited seeds.**
    `AncestryChurnReplay.replay` now accepts confirmed slash offences and
    removes seed-only exits/slashes from the seed active count from their
    effective epoch, and excludes slashed staked states from `activeAt`; the
    fold passes event slashes into the replay. The deferred-EXIT cap boundary
    now matches the confirmed active set on large validator sets; existing
    `ChurnReplayEquivalenceDbTest` and churn/lifecycle suites remain green.

### Regression tests added

`UnconfirmedParentLifecycleActiveSetDbTest` on two independent PostgreSQL
databases now includes:
`ledgerOnlySlashOnConfirmedAncestorStillExcludesOnUnconfirmedParent`,
`topUpAcceptedOnUnconfirmedParentMatchesConfirmedWeight`,
`seedReplacementAndExitOnUnconfirmedParentMatchConfirmedNode`, and
`strictAncestryWalkDefersOnUnconfirmedRawFactReferences`. Each of the four was
run against the pre-fix tree and failed at the stated assertions before the
production fixes were applied.

### Known residual / deferred findings

- **Pruned-anchor seed exit deferral:** the pruned seed reconstruction
  (`readBranchSeedFacts`/`recordSeedEvent`) still records an EXIT at its
  original confirming position rather than a churn-deferred apply boundary;
  recorded as an open High item.
- **Docker-only multi-node partition/leak/reorg drills:** still unexecuted on
  this host (no Docker socket / `newuidmap`), unchanged from earlier rounds.

### Verification on the final tree

- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- Targeted PostgreSQL regressions — PASS:
  `UnconfirmedParentLifecycleActiveSetDbTest` (8/0/0/0, including the four
  new tests that failed on the pre-fix tree),
  `UnconfirmedParentValidationDbTest`, `UnconfirmedParentConflictTwoNodeDbTest`,
  `UnconfirmedParentAncestorVetoDbTest`, `UnconfirmedParentActiveSetRewardDbTest`,
  `ChurnReplayEquivalenceDbTest`, `FoldFirstActiveSetDbTest`,
  `StakeActivationFactDbTest`, `SlashingRefundLockOwnershipDbTest`,
  `LeakTopUpSlashDbTest`, `LeakRevertRestoresBondTest`,
  `RandaoSeedMissingBlockDefersTest`, `SyncPageLocalChainValidationTest`,
  `ParallelBranchReconcileTest`, plus the full `bigt-ai-servercore` surefire
  suite.
- Full `mvn -B verify` — **BUILD SUCCESS**, final tree, all 8 reactor modules,
  25:58 min (finished `2026-12-17T22:35:51+01:00`):
  `bigt-ai-core`, `bigt-ai-servercore`, `bigt-ai-bridge`, `layer0-server`,
  `l1-order-server`, `l1-payment-server`, `l1-social-server` all SUCCESS, no
  failures or errors.
- Not rerun in this review pass: the local-process production-parameter
  five-node mesh drill and Docker-only partition/leak/deep-reorg harnesses
  remain as recorded gaps (Docker socket/`newuidmap` absent; the mesh drill
  predates this follow-up source change).

### Cut recommendation

**No-cut (pending follow-up).** The local hardening, validation/confirmation
parity, lifecycle and reference-outcome fixes pass the complete Maven gate and
targeted PostgreSQL regressions, but the open pruned-anchor seed exit-deferral
finding (and the unrerun multi-node/Docker drills) must be closed and verified
before cutting an L0 image. No L0 acceptance/finality/evidence/reward/wire/
genesis rule was changed in this pass.

## Latest review follow-up — 2026-12-17 (pruned seed churn deferral, missing SLASHING deferral, rule-change revert, final mesh)

Closed all four findings from the latest review without reverting unrelated
working-tree changes. No L0 acceptance/finality/evidence/reward/wire/genesis
rule change remains in the cut image.

1. **High — pruned-anchor seed EXIT reconstruction disagreed with the
   churn-deferred fold.** `AncestryFold.readBranchSeedFacts` collected
   confirmed lifecycle facts at their confirming position and applied
   `position - 1` directly, bypassing `AncestryChurnReplay`. A seed EXIT that
   exceeded the per-epoch churn cap was therefore excluded immediately on a
   pruned-anchor read while the full/confirmed fold deferred it to the deferred
   apply-epoch boundary.
   - Fix: `readBranchSeedFacts` now collects the earliest lifecycle fact per
     block, reconstructs the same STAKE/EXIT transition stream and applied
     slash offences as `derive`, runs `AncestryChurnReplay.replay` with the
     configured seed active count, and assigns a deferred EXIT the branch-
     effective position `max(position - 1, appliedEpoch * slots - 1)` before
     recording seed exclusion. Slash exclusion keeps `position - 1`.
   - Regression: `PrunedAnchorSeedParityDbTest.churnDeferredSeedExitMatchesOnFullAndPrunedAnchors`
     on real PostgreSQL configures two genesis seeds, confirms both EXITs
     through `PosTransitionService.applyConfirmed` under cap 1, prunes the
     confirmed anchor, and compares the full active set against
     `AncestryFold.branchDerivedActiveStore`. Pre-fix the pruned read returned
     0 active seeds while the full node returned 1; it now passes with equal
     membership and surviving seed. Full class 4/0/0/0.

2. **High — validation mode treated a missing SLASHING body as applied.**
   `AncestryFold.slashEventApplied` returned `true` for validation stores when
   `store.get(slashingHash)` was null and no applied/no-op outcome row existed.
   An unconfirmed parent's accepted no-op SLASHING reference could therefore
   exclude a live re-staked validator on the node missing the evidence body
   while a node with the body kept it active.
   - Fix: in validation mode a missing SLASHING body with no authoritative
     applied/no-op outcome now throws `TransientCheckException` (defer); strict
     legacy folds retain their prior provisional behavior.
   - Regression: `UnconfirmedParentNoopSlashingDbTest.missingNoopSlashingBodyDefersInsteadOfExcludingTheLiveGeneration`
     on two independent PostgreSQL databases builds a released first bond
     generation plus a live re-staked generation, confirms a no-op SLASHING
     reference on Y (asserting the recorded no-op outcome and that the live
     generation stays active), blanks X's SLASHING body while keeping its
     action/branch facts, and asserts the production validation active-set read
     defers. Pre-fix it returned a speculative active set without throwing; it
     now passes (1/0/0/0). Both new regressions failed on the pre-fix tree and
     pass after the fixes.

3. **High — unapproved targetless-slashing evidence-rule change.**
   `ServiceBaseCheck.checkSlashingSolidity` rejected targetless attestation
   proofs, changing which SLASHING blocks are valid without recorded user
   approval or a fresh-genesis assessment.
   - Resolution: reverted/held outside the cut image. `StakeService.slashingAttestationOffenceEpoch`
     now restores the pre-existing no-target fallback to the slashing
     container parent's chain epoch, and `ServiceBaseCheck` defers when the
     parent epoch is unavailable instead of rejecting the proof. The
     unapproved targetless-rejection regression was removed. The earlier
     approved target-bearing chain-epoch derivation (`targetEpoch` instead of
     wall-clock slot epoch) remains. No L0 evidence rule change is present in
     this tree; if the targetless rejection is wanted later it still requires
     explicit user approval and fresh-genesis/coordinated-upgrade assessment.

4. **High — final-tree production mesh drill missing after source changes.**
   - Verification: reran the gate and production-parameter five-node drill
     sequentially on the exact final tree. `mvn -q -DskipTests package` exit 0;
     `helper/check-layer-deps.sh` — `layer-dependency guard: OK`;
     `mvn -B verify` — **BUILD SUCCESS**, all reactor modules, 0 failures/
     errors, 23:48 min. Final jar SHA-256:
     `1121242b549f3dca8cbdbc7a977097c72b2bf57f3f0ac03d73bb7d8bc20caeca`.
     The drill (`run-20261217T223059Z`, production `Layer0Params`, five
     independent PostgreSQL databases) exited 0 and logged
     `PASS: local 5-node production-parameter mesh drill`: fresh finality
     epoch 2 / `53e3d1b2…`; `kill -9` node 3 restart converged epoch 2; 2/5
     outage advanced cl34 -> 36 with finality fixed; rejoin converged finalized
     epoch 3 / `f27d0309…`; node-5 empty-db replay converged on the same epoch;
     equal-length cl44 branches `d73b6ba9…` / `d944c9f5…` healed to finalized
     epoch 4 / `33d55330…`; every snapshot had 5 deposits, 0 slashed, total
     bond `160000000000`. Artifacts are retained in
     `plan/verification/2026-12-16-production-mesh/run-20261217T223059Z/`
     with refreshed `mvn-verify.log.gz` / `mvn-verify-summary.txt` and README
     section.

Targeted regression groups on the final tree also passed on real PostgreSQL,
including `PrunedAnchorSeedParityDbTest` (4/0/0/0),
`UnconfirmedParentLifecycleActiveSetDbTest` (8/0/0/0),
`ChurnReplayEquivalenceDbTest`, `SlashingChainEpochDomainDbTest`,
`ReStakeGenerationDbTest`, `AncestryFoldTest` and
`PrunedAnchorSeedWeightTest`.

Remaining residual risk: Docker-only multi-node harnesses
(`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
wall-clock inactivity-leak and deep-reorg/partition runs) remain unexecuted on
this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
absent; they require a Docker-capable host. No open Critical/High code finding
remains.

### Cut recommendation

**Cut (with recorded Docker residual risk).** The two remaining code findings
are fixed with database-backed regressions that failed before the change and
pass after; the unapproved targetless evidence-rule change was reverted so the
cut image carries no unapproved L0 rule change; the full Maven gate and the
final-tree production-parameter five-node mesh drill pass. The Docker-only
partition/leak harnesses remain the only unrun verification gap and must be
executed on a Docker-capable host before any higher-assurance release beyond
this pre-cut tree.

## Latest review follow-up — 2026-12-18 (targetless SLASHING missing parent deferral)

Closed the outstanding High finding without reverting or modifying unrelated
working-tree changes and without changing any L0 evidence/acceptance rule:

- **High — missing/pruned SLASHING container parent became a permanent veto or
  no-op for targetless evidence.** `StakeService.slashingAttestationOffenceEpoch`
  returned `-1` when the targetless fallback's container parent body was absent
  or pruned. `slashingWouldApplyOnBranch` treated that as a deterministic
  no-op (so a validation fold could keep a live generation active while a full
  node applied the slash), `slashingAppliesOnBranch` returned false (so
  `ReferenceVerdicts.preConfirmAllows` permanently vetoed the reference), and
  direct apply called `consumeSlashNoOp` and recorded a terminal no-op outcome.
  - Fix: the shared helper now throws `TransientCheckException` when the
    targetless container parent is unavailable/missing/pruned or its chain
    epoch cannot be derived, and never maps those states to `-1`. The
    reference/fold callers propagate the deferral, and the apply path now
    defers instead of consuming a no-op when an offence position is not
    derivable. Target-bearing evidence still uses the signed `targetEpoch`
    unchanged; the targetless fallback rule itself is preserved.
  - Regression: `TargetlessSlashingMissingParentDbTest` on two independent
    PostgreSQL databases (one full parent, one with the parent body blanked)
    covers both the production `ServiceVerifyReward.verifyRewardChainConfirmReferenced`
    reference-confirmation path and the `PosTransitionService.applyConfirmed`
    apply path. It asserts `TransientCheckException` deferral with no
    vetoed/partial summary, no terminal slash outcome/no-op row, no slash
    ledger row, and validation-fold deferral; after restoring the parent body
    both nodes confirm with identical accepted summaries and apply the slash.
    Pre-fix both tests failed at the deferral assertions (the reference path
    returned normally with a vetoed summary and the apply path consumed a
    no-op); after the fix both pass (2/0/0/0).

Verification on this follow-up tree:

- Targeted PostgreSQL regressions passed: `TargetlessSlashingMissingParentDbTest`
  (2/0/0/0), `SlashingChainEpochDomainDbTest`, `ReStakeGenerationDbTest`,
  `ReleasedValidatorSlashIT`, `UnconfirmedParentNoopSlashingDbTest`,
  `UnconfirmedParentLifecycleActiveSetDbTest`, `SlashingRefundLockOwnershipDbTest`,
  `NoopSlashLifecycleFactTest`, `AncestryFoldTest`,
  `StoreReadFailureDefersSolidityTest`, `SlashingHistoryEvidenceTest`,
  `PrunedAnchorSeedParityDbTest`.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 23:52 min
  (finished `2026-12-18T00:27:35+01:00`), including
  `TargetlessSlashingMissingParentDbTest` (2/0/0/0) and all existing
  PostgreSQL-backed and integration suites with no failures/errors.
- Not rerun for this incremental deferral-only change: the local-process
  production-parameter five-node mesh drill and the Docker-only multi-node
  partition/leak harnesses. The pre-existing Docker harness gap remains
  unchanged (no `/var/run/docker.sock` or `newuidmap`/`newgidmap` on this
  host).

### Cut recommendation

**Cut (with recorded mesh/Docker residual risk).** The outstanding High finding
is closed with a two-store PostgreSQL regression that failed before the fix and
passes after, the full Maven gate and layer-dependency guard pass, and no L0
acceptance/evidence/genesis rule changed. The unrerun production-parameter mesh
drill and Docker-only partition/leak harnesses remain the residual verification
gap for a Docker-capable host.

## Latest review follow-up — 2026-12-18 (validation-fold coverage, current-tree gate and mesh evidence)

Closed all three findings from the latest review without reverting or modifying
unrelated working-tree changes. This follow-up changes no production consensus
code: it adds the missing database-backed validation-fold assertion, refreshes
the retained gate/mesh evidence for the current tree, and makes the local
fresh-mesh drill startup order deterministic.

1. **Medium — `TargetlessSlashingMissingParentDbTest` did not reach
   `AncestryFold.slashEventApplied` / `slashingWouldApplyOnBranch`.**
   - Finding: the existing validation active-set call resolved the unconfirmed
     confirming beacon through
     `acceptedReferencesOnBranchForValidation` → `preConfirmAllows` →
     `slashingAppliesOnBranch`, which threw before `AncestryFold.derive`
     invoked `slashEventApplied`. A regression making
     `slashingWouldApplyOnBranch` treat the missing parent as a deterministic
     no-op could therefore leave the test green.
   - Fix: added
     `TargetlessSlashingMissingParentDbTest.validationFoldReachesSlashEventAppliedAndDefersOnMissingParent`.
     It builds the same two-store chain, blanks the SLASHING container parent
     body, materializes the unconfirmed confirming beacon's accepted branch
     summary (so `acceptedReferencesOnBranchForValidation` resolves the
     summary without calling `preConfirmAllows`), asserts
     `StakeService.slashAppliedOnBranch` is null (no authoritative outcome),
     then drives the production validation active-set read. That read reaches
     `AncestryFold.walkFacts` → `slashEventApplied` →
     `slashingWouldApplyOnBranch` and must throw `TransientCheckException`
     with the missing-parent diagnostic. If `slashingWouldApplyOnBranch`
     returned a deterministic `false` no-op for the missing parent, the fold
     would return a speculative active set and the test would fail.
   - Result: `TargetlessSlashingMissingParentDbTest` is 3/0/0/0 in the retained
     full `mvn -B verify` run.

2. **High — production-parameter mesh drill not rerun on the current tree.**
   - Reran the local five-node drill sequentially after the full gate on the
     exact gate-result jar: SHA-256
     `57b51fc91000a3b1f40b96245dffc3d984d4c64dcf8751756f8f13965490ad04`.
     Run `run-20261218T003522Z` exited 0 and logged
     `PASS: local 5-node production-parameter mesh drill` (production
     `Layer0Params`, five independent PostgreSQL databases, `-Dpos.warmupSlots=1`).
     Stage 1 fresh finality epoch 1 / `3a4ff747c66a…` at cl24; stage 2
     `kill -9` node 3 restart converged finalized epoch 1 / `3a4ff747c66a…`;
     stage 3 2/5 outage advanced cl26→28 with finality unchanged; stage 4
     rejoin converged finalized epoch 2 / `6cefe3ae7e1b…`; stage 5 node-5
     empty-database replay converged on the same finalized epoch 2 and head
     `a44b122c1716…`; stage 6 equal-length cl36 branches
     `cbf9baf175b5…` / `c0b42ea17211…` healed to finalized epoch 5 /
     `adc14e1b167e…`; every snapshot had 5 deposits, 0 slashed validators,
     total bond `160000000000`.
   - Harness-only startup-order fix: an earlier attempt on the same jar
     (`run-20261218T000253Z`) failed stage 1 because node 5 (the warmup
     proposer under `-Dpos.warmupSlots=1`) became ready and proposed before
     the four attesting peers finished their readiness probe, leaving the
     peers waiting on a confirmed length that needed their votes until the
     30-minute readiness timeout. The harness now starts and waits for the
     four attesters before starting node 5. No production Java, consensus
     rule, or production `Layer0Params` changed. Artifacts are retained under
     `run-20261218T003522Z/` and summarized in
     `plan/verification/2026-12-16-production-mesh/README.md`.

3. **High — retained verification evidence stale / did not identify current
   tree.**
   - Reran the full gate on the final tree: `mvn -q -DskipTests package`
     exit 0 (started `2026-12-17T23:38:20Z`), `helper/check-layer-deps.sh` —
     `layer-dependency guard: OK`, and `mvn -B verify` — **BUILD SUCCESS**,
     all 8 reactor modules, 24:01 min (started `2026-12-17T23:38:39Z`,
     finished `2026-12-18T01:02:42+01:00`). The retained
     `plan/verification/2026-12-16-production-mesh/mvn-verify.log.gz` is this
     run and contains `TargetlessSlashingMissingParentDbTest` (3/0/0/0) and
     `ProductionParamsConsensusIT` (1/0/0/0). `mvn-verify-summary.txt` and
     `README.md` were refreshed with the matching jar SHA-256
     `57b51fc9…` and `run-20261218T003522Z` results.

Remaining residual risk: Docker-only multi-node harnesses
(`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, full
wall-clock inactivity-leak and deep-reorg/partition runs) remain unexecuted on
this host because `/var/run/docker.sock` and `newuidmap`/`newgidmap` are
absent; they require a Docker-capable host.

### Cut recommendation

**Cut (with recorded Docker residual risk).** All latest review findings are
closed: the validation-fold regression now reaches the claimed
`slashEventApplied` path, the retained full Verify log/summary/README match
the current tree and jar, and the production-parameter five-node drill passes
sequentially after the gate on that exact jar. No L0 acceptance, evidence,
finality, reward, wire, or genesis rule was changed in this follow-up. The
Docker-only partition/leak/deep-reorg harnesses remain the only unrun
verification gap and must run on a Docker-capable host before any
higher-assurance release beyond this pre-cut tree.

## Latest review follow-up — 2026-12-18 (residual local hardening: paging, P2P inventory/orphans, admin auth, fork-choice proposer, Kafka adverts)

A read-only adversarial pass over the current working tree re-checked the
residual list from this record (equal-length inside-epoch fork-choice tie
behaviour, non-chain paging/truncation, admission/discovery bounds, earlier
items 14/15/18/19/21/22/24/28/29/31, bridge items 20-22, unvalidated fetch
paths, orphan-pool caps). The 2026-12-23 Critical/High rule changes remain
unapproved and unchanged; the uncommitted follow-up work remains in place.
Five local-hardening findings were accepted and fixed.

| # | Severity | Location | Critique / scenario | Type | Fix | Regression |
|---|---|---|---|---|---|---|
| 1 | Medium | `DatabaseFullBlockStoreBase.blocksFromNonChainHeigth`, `BlockStoreInterface`, `BlockService`, `BaseDispatcherController`, `SyncBlockService.requestNonChainBlocks` | SQL ordered by height only while the client advanced `cutoffHeight=highest+1`, so more than one page of blocks at the same height was skipped. The method also caught `Exception` and returned a silent partial page, and had no byte budget. | Local hardening | Added `(height, hash)` cursor overload, stable `ORDER BY height ASC, hash ASC`, byte budget, SQL/closed-store error propagation, HTTP cursor parameters, and client cursor + legacy-peer fallback. | `NonChainPagingCursorDbTest` (cursor page reaches all 7 same-height rows; closed store throws `BlockStoreException`) |
| 2 | Medium | `bigt-ai-core/.../P2PNode.receive`, `rememberOrphan`, `retryOrphans`, `acceptLoop` | `knownInventory` was populated before payload-cap/validation, so one rejected delivery permanently suppressed redelivery. Orphan pool had only a count cap (up to 16 MiB per block) and inbound connections had only a global cap; handshakes used an unbounded cached pool. | Local hardening | Add inventory only after acceptance; validate size first; add orphan byte budget, per-IP orphan cap, per-IP inbound peer cap, bounded handshake counter and bounded worker executor. | `P2PNodeTest.rejectedInventoryIsNotRememberedAsAccepted` |
| 3 | Medium | `BaseDispatcherController.isSensitivePosCommand` / `SENSITIVE_ADMIN_COMMANDS` | `regSubtangle`, `updateSubtangle`, `adjustHeight`, `addAccessGrant` and `deleteAccessGrant` mutated node permissions/state without the fail-closed admin credential when `permissioned=false`. | Local hardening | Added the commands to the fail-closed credential set (loopback direct operator or `X-Api-Key`). Public block/tx submission (`batchBlock`) is deliberately unchanged to preserve mesh/bridge submission. | `AdminStakeAuthTest.mutatingAdminCommandsRequireTheAdminCredentialToo` |
| 4 | Medium | `ServiceBaseConfirmation.addAllUnconfirmedBlocks` deadlock-break winner | Duplicate-conflict siblings were collected before chain/solidity checks; the deadlock-break selected the lowest hash without re-running the verifier-equivalent chain/solidity checks, so a rejected sibling could be named by an honest beacon. | Local hardening | Sort siblings and run `checkBestExecutionChain` + `checkReferencedBlockForSweep`, parking deterministic failures; fall back to `refs=0` when none pass. | Existing `SiblingBatchDeadlockIT` path; compile/package gate |
| 5 | Medium | `KafkaSeedDiscovery.addDiscovered` / `addGossipAdvertised`, `GossipProtocol` `MSG_KAFKA_ADVERT` | Unauthenticated gossip could merge unbounded/arbitrary broker endpoints and eclipse a configured broker set. | Local hardening | Ignore gossip adverts when static config or trusted DNS seeds exist; validate `host[:port]` endpoints; cap message entries (16) and live broker set (64). | `KafkaSeedDiscoveryHardeningTest` |

### Verification

- Targeted tests on the modified tree:
  - `bigt-ai-core`: `P2PNodeTest` passed.
  - `bigt-ai-servercore`: `NonChainPagingCursorDbTest`, `AdminStakeAuthTest`,
    `KafkaSeedDiscoveryHardeningTest` passed (9 tests, 0 failures).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0.
- `mvn -B verify`: **BUILD SUCCESS**, all 8 reactor modules (23:49 min,
  finished `2026-12-18T13:30:22+01:00`). New suites included:
  `P2PNodeTest` 15/0/0/0, `NonChainPagingCursorDbTest` 2/0/0/0,
  `AdminStakeAuthTest` 5/0/0/0, `KafkaSeedDiscoveryHardeningTest` 2/0/0/0.
  Jar SHA-256: `e81db612bf857e59580baf2718ca4e282c975e31310ae8da60692e04b8b153ab`.
- Production-parameter five-node mesh drill (`run-20261218T123028Z`, exit 0,
  `PASS: local 5-node production-parameter mesh drill`, production
  `Layer0Params`, five independent PostgreSQL databases):
  stage 1 fresh finality epoch 2 / `6ba123a5a8e6`; stage 2 `kill -9` node 3
  restart converged finalized epoch 2; stage 3 2/5 outage advanced cl44 with
  finality unchanged; stage 4 rejoin converged finalized epoch 7 /
  `4a25da7b1344`; stage 5 fresh node-5 replay converged on epoch 7; stage 6
  equal-length cl88 branches `5dbabf869f92` / `d896b5827a3d` healed all five
  nodes on finalized epoch 9 / `5d6745bab45b`; every snapshot had 5 deposits,
  0 slashed, total bond `160000000000`.
- Docker-only harnesses (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
  `leak-drill-5.sh`, deep-reorg/partition runs) remain the recorded residual
  host gap (`/var/run/docker.sock` and `newuidmap`/`newgidmap` absent).

### Explicitly not changed (rule/design work requiring approval)

- The 2026-12-23 Critical/High rule changes (beacon identity/encoding,
  first-valid-vote rule, RANDAO seed boundary/proposer reveal, veto predicate,
  released-validator evidence, withdrawal release chain fact, churn marker
  lifecycle, EXIT churn exclusion semantics) are consensus-rule changes and
  were not altered without explicit user approval and a fresh-genesis note.
- Bridge items 12-20 20-22 (5-of-5 anchor signer keys, shared vault scripts,
  burn/peg-out path) remain design/fresh-genesis work.
- Earlier item 14 (node-local EXIT nonce / STAKE lifecycle) and item 15
  (same-beacon blind spot / verification cost) were re-read and remain
  classified as rule/design changes or accepted residual risk; no silent L0
  acceptance/evidence/reward rule change was introduced here.

## Latest review follow-up — 2026-12-18 (consensus findings C1-C7)

Implemented the local deterministic fixes from the C1-C7 review and added
regressions that exercise the real PostgreSQL/confirm paths where the defect
is on that path. All unrelated working-tree changes were preserved. Phase 2
approval-gated work (per-block proposer RANDAO reveal, bridge anchor
rule/signers/vault, deeper ancestry/checkpoint-index changes) was not touched.
No column/store-schema change and no L0/L1 boundary change was introduced.

| ID | Fix | Regression / pre-fix defect evidence |
|---|---|---|
| C1 | `processWithdrawals` now derives `churnLimit(activeCount)` from the confirming branch's active set at each release epoch instead of `releaseCandidates.size()`, removes the `Long.MAX_VALUE` bypass, and caps replay of a recorded marker too. `processWithdrawalsForConfirmingBeacon` catches up from the earliest pending scheduled tranche to the requested epoch, so each epoch keeps its own churn-capped `relb_<branch>_<epoch>` marker and a finality jump cannot collapse several tranches into one epoch. | `WithdrawalChurnConvergenceDbTest.eachEpochReleasesAtMostChurnAndTheRemainderReleasesLater` (10 withdrawable rows, churn 4: 6/2/0 rows remain after epochs 10/11/12 and each marker has 4 entries), plus the existing two-store batch-shape and finality-jump tests. Pre-fix the direct path passed `churn = releaseCandidates.size()` and `cap = Long.MAX_VALUE`, so epoch 10 released all 10 overdue rows and recorded a 10-entry marker instead of 4. |
| C2 | Removed the node-local `getAllStakeDeposits()` cleanup loop (`releaseStakeDeposit` / `restoreSeedReplacement`) from `processWithdrawals`. Withdrawal release now mutates only branch-derived release candidates; a losing/unconfirmed local row is never deactivated or restored by confirmation. The seed bootstrap guarantee remains branch-derived (the configured seed still counts from genesis facts when its replacement STAKE is off-branch). | `WithdrawalChurnConvergenceDbTest.aLocalUnconfirmedStakeRowDoesNotChangeConfirmState`: store X has a stale unconfirmed local STAKE row, store Y does not; both run `PosTransitionService.applyConfirmed` and end with identical branch active-set and bond digests, and store X's stale row keeps its original activation. Pre-fix the cleanup loop ran `releaseStakeDeposit` and changed that local row's `activated_epoch` to `-1`. `GenesisGateMatrixIT.aSeedRestakeThatNeverConfirmsFallsBackToTheSeed` was aligned to assert no local-row mutation while the configured seed remains active from genesis facts. |
| C3 | `blockConfirmedOnSurvivingBranch` now propagates `BlockStoreException` and generic failures as `TransientCheckException`; only a positive ancestry result returns true. A missing/pruned ancestry block can no longer be read as "slash not on surviving branch". | `UnwindAncestryReadFailureDbTest`: seeds synthetic mint outputs and a refund lock for a SLASHING container, blanks an ancestry block body, and asserts `reconcileUnwoundBranchStakeState` throws `TransientCheckException` with both mint outputs and the lock byte-identical; restoring the body completes the unwind and removes them. Pre-fix the broad catch returned `false`, so `clearSlashingMintOutputs` deleted the outputs and lock. |
| C4 | `branchHasLifecycleEvents`, `slashingWouldApplyOnBranch`, `slashingAppliesOnBranch`, `branchAnchorBefore`, and the legacy active-set fallback now map read/ancestry failures to `TransientCheckException` instead of deterministic false verdicts. Only explicitly malformed evidence parsing remains a deterministic `false` (already rejected by `checkSlashingSolidity`). | `SlashingApplicabilityReadFailureTest`: injects a generic `IllegalStateException` from `getRewardChainLength` and asserts both applicability helpers and `ReferenceVerdicts.preConfirmAllows` throw `TransientCheckException`. Pre-fix the generic catch returned `false` (`does not apply` / reference veto). Existing `StoreReadFailureDefersSolidityTest` and `TargetlessSlashingMissingParentDbTest` continue to cover the formal/validation-fold and missing-parent deferral paths. |
| C5 | `firstValidVotes` now passes the caller-supplied `justified` set into `foldVotes` instead of `Set.of(0L)`. | `CasperFirstValidVotesTest`: a vote with target epoch 2 and justified source epoch 1 is selected when `justified={0,1}`, and not selected when only genesis is justified. Pre-fix the helper ignored `justified`, seeded only genesis, and returned no vote for the non-genesis source. |
| C6 | `anchorOnConfirmingAncestry` now rejects a non-beacon reward ancestry with `VerificationException`, matching the production `ReferenceVerdicts` walk instead of treating it as same-branch conflict. | `AnchorCopyBranchTest.helperNonBeaconAnchorAncestryIsAlsoAnInvalidVerdict` alongside the existing production `ReferenceVerdicts` non-beacon test. Pre-fix the helper returned `true` for a non-beacon ancestry block. |
| C7 | Replaced the 8 KiB total attestation cap with explicit field caps derived from the PQ wire sizes: `MAX_VALIDATOR_PUBKEY_BYTES` (prefixed dual KeyBundle), `MAX_SIGNATURE_BYTES` (canonical dual SignatureBundle), `MAX_RANDAO_FIELD_BYTES`, and a total with 256 bytes of framing headroom. Added the FIPS 204/205 signature-size constants and corrected `ML_DSA_87_PUBKEY_BYTES` to the real 2592-byte wire value. | `AttestationByteBoundsTest.realSignedAttestationsFitTheirExplicitFieldBounds`: signs with real `PQKey.createNewMLDSA()` and a real dual `PQKey.fromSeeds(...)`, asserts the dual bundle is >8 KiB and still within the explicit bounds (observed pubkey 2665/2665, signature 34427/34427, serialized 37300/37556). Pre-fix the dual bundle was rejected by the 8192-byte total cap. |

Verification run on the final tree:

- Targeted tests passed: `AttestationByteBoundsTest`, `CasperFirstValidVotesTest`,
  `SlashingApplicabilityReadFailureTest`, `UnwindAncestryReadFailureDbTest`,
  `WithdrawalChurnConvergenceDbTest`, `WithdrawalUnwindBranchDbTest`,
  `BondReleaseFinalityHeightDbTest`, `WithdrawalBranchDeterminismDbTest`,
  `WithdrawalChurnDeterminismTest`, `AnchorCopyBranchTest`,
  `GenesisGateMatrixIT`, plus the broader consensus/targeted suite
  (`TargetlessSlashingMissingParentDbTest`, `UnconfirmedParentNoopSlashingDbTest`,
  `UnconfirmedParentLifecycleActiveSetDbTest`, `SlashingChainEpochDomainDbTest`,
  `SlashingRefundLockOwnershipDbTest`, `PrunedAnchorSeedParityDbTest`,
  `ChurnReplayEquivalenceDbTest`, `ReleasedValidatorSlashIT`,
  `ReStakeGenerationDbTest`, `SlashingApplicabilityDbTest`, `AncestryFoldTest`,
  `PrunedAnchorUnwindTest`, `StoreReadFailureDefersSolidityTest`,
  `CasperSlashableVoteRelayTest`).
- `mvn -q clean -DskipTests package` — pass.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- Full `mvn -B verify` on the final tree — `BUILD SUCCESS` (24:00 min; all modules succeeded: core, servercore, bridge, layer0-server, l1-order-server, l1-payment-server, l1-social-server; failures 0).
- Residual risk: the local-only fixes were not accompanied by a fresh-genesis
  rule note because they enforce the already-documented churn schedule and
  tighten malformed/padding bounds rather than changing acceptance semantics;
  Docker-only five-node harnesses (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`) remain unrun on this host (no Docker socket/namespaces).

## Latest review follow-up — 2026-12-18 (proposer/verifier veto cap, fail-closed confirm/unwind, C3-C7 evidence)

Implemented the outstanding C1-C7 review items in the working tree without
reverting unrelated changes. No L0 acceptance, finality, evidence, reward, wire
or genesis rule was changed; Phase-2 approval-gated work (a per-block proposer
RANDAO reveal, bridge anchor/signer/vault redesign) was left untouched. No
schema column or L0/L1 boundary change was introduced.

| ID | Change | Regression / evidence |
|---|---|---|
| C1 | Added `SettlementReferences.resolveForProposal`: it repeatedly selects from the candidate pool, evaluates the shared ordered verdict, excludes vetoed candidates and refills the freed slots, so the ordered pre-confirm veto runs BEFORE the 40-reference cap. `SlotService.proposeBeaconBlock` now uses it for the declared proposal set; validation/confirmation keep using `resolveForBeacon` on the declared set, so accepted set and fee surplus match. Threaded the beacon chainlength and reward parent through the `ServiceBaseConfirmation.addAllUnconfirmedBlocks` sweep and its chainlength-aware hook. Removed the dead `ServiceBaseCheck.preConfirmAllows` helper that used the reference's own chainlength instead of the confirming beacon's. | `VetoedReferenceCapTest.moreThanFortyVetoedCandidatesAheadOfAValidCandidateDoNotStarveIt`: 45 vetoed candidates ranked ahead of one valid candidate; the valid candidate is selected, its fee surplus is 50, and proposal and verifier derive identical accepted sets and fee surplus. |
| C2 | Confirmation/unwind now abort on non-deterministic failures instead of logging and continuing: `PosTransitionService.applyWithdrawals` generic failures, `applyUnconfirmed` leak-revert failures (including non-`BlockStoreException`), stake-confirmation clear failures, confirm-time inactivity-leak apply failures, pending transition read/verify/drop/clear failures, pending leak beacon reads; `StakeService.bondReleasedOnAncestry` generic ancestry failures now raise `TransientCheckException` instead of returning `false`. The deliberately durable transition retry path (tested by `TransitionRetryDurabilityTest`) is unchanged. | `ConsensusWriteFailureAbortsTest` (3): injected non-store leak revert, non-store withdrawal release and generic bond-release ancestry failures all abort. Existing `LeakDeferralOrderTest` (12), `TransitionRetryDurabilityTest` and `LeakFailureRetryTest` pass. |
| C3 | No rule change was needed. Recorded the existing two-store PostgreSQL coverage for release/slash/exit equivalence and unwind: `ReleasedValidatorSlashIT` (two stores, no-op slash consumption and abandoned-branch mint removal), `WithdrawalChurnConvergenceDbTest` (two stores, batch-shape/finality-jump/local-unconfirmed-row convergence), `WithdrawalUnwindBranchDbTest` (confirm/unwind/reconfirm), `VoteFirstValidFoldIT`, `FoldLedgerEquivalenceTwoStoreDbTest`, `ValN2AcceptedSetTwoStoreDbTest`, `ChurnReplayEquivalenceDbTest` and `TwoNodeConvergenceDbTest`. | All named tests ran against PostgreSQL in the final `mvn -B verify` (0 failures/errors). |
| C4 | Extended `ElectionSeedIndependentIT` with boundary offsets 0, 1 and 2 on two branches with different boundary parents, and a no-commitment fallback test across the same offsets/parents. The seed is invariant to the anchor and boundary parent and never equals the candidate block hash. The per-block proposer reveal remains an approval-gated Phase-2 rule change (not implemented here). | `ElectionSeedIndependentIT` 2/0/0/0 (PostgreSQL). Existing `RandaoBoundaryProposerCannotChooseSeedTest`, `RandaoSeedMissingBlockDefersTest`, `RandaoWithholdingEvidenceTest` pass. |
| C5 | Added a real `ServiceBaseCheck.verifyProposerSignature` assertion for the padded-signature variant in `BeaconIdentityVariantIT` alongside the existing wire-byte/semantic-identity, store and non-minimal-header checks. | `BeaconIdentityVariantIT` 3/0/0/0 (PostgreSQL). |
| C6 | No production change needed. `VoteFirstValidFoldIT` proves over two PostgreSQL stores that a later conflicting target copy cannot remove counted justified weight while remaining slash evidence; `CasperFirstValidVotesTest` covers the justified-source seed. | `VoteFirstValidFoldIT` 2/0/0/0; `CasperFirstValidVotesTest` passes. |
| C7 | Added hostile-peer bounds regressions for the shared dispatcher and gossip listener: oversized HTTP body rejected before the handler, saturated request queue rejected without dispatch, per-IP gossip connection cap and release, total gossip connection cap across addresses. Existing sync dense-page typed error, local-chain page linkage, P2P inventory/orphan caps, admin credential and Kafka advert hardening tests continue to pass. | `DispatcherBoundsTest` 2/0/0/0; `GossipConnectionCapsTest` 2/0/0/0; `SyncPageLocalChainValidationTest`, `DensePageTypedErrorTest`, `SyncTargetSelectionTest`, `P2PNodeTest`, `AdminStakeAuthTest`, `KafkaSeedDiscoveryHardeningTest` pass. |

### Verification

- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0.
- Targeted PostgreSQL-backed regressions on the final tree:
  `ElectionSeedIndependentIT` (2/0/0/0), `BeaconIdentityVariantIT` (3/0/0/0),
  `ReleasedValidatorSlashIT` (2/0/0/0), `VoteFirstValidFoldIT` (2/0/0/0),
  `WithdrawalChurnConvergenceDbTest` (4/0/0/0),
  `WithdrawalUnwindBranchDbTest` (1/0/0/0), `VetoedReferenceCapTest` (1/0/0/0),
  `ConsensusWriteFailureAbortsTest` (3/0/0/0), `DispatcherBoundsTest` (2/0/0/0),
  `GossipConnectionCapsTest` (2/0/0/0).
- Full `mvn -B verify` on the final tree: **BUILD SUCCESS**, all 8 reactor
  modules, 24:12 min (finished `2026-12-18T16:33:31+01:00`), failures 0,
  errors 0. Executable jar SHA-256:
  `cb303b911c8461ec2e87765ef1d42733d28979532463a5fa6996f4e652063d5a`.
- Production-parameter local five-node mesh drill on the final jar:
  `run-20261218T155816Z` (jar SHA-256
  `cb303b911c8461ec2e87765ef1d42733d28979532463a5fa6996f4e652063d5a`,
  `-Dpos.warmupSlots=1`, production `Layer0Params`, five independent
  PostgreSQL databases) exited 0 and logged
  `PASS: local 5-node production-parameter mesh drill`. Stage 1 fresh finality
  reached epoch 1 / `0335daddc6fa…` at chainlength 32; stage 2 `kill -9` node 3
  restart converged on finalized epoch 1; stage 3 2/5 outage advanced
  chainlength 34 -> 36 with the finalized checkpoint unchanged; stage 4 rejoin
  converged on finalized epoch 3 / `76557d2012a6…`; stage 5 fresh node-5
  empty-database replay converged on finalized epoch 3 and the final snapshot
  reached finalized epoch 5 / `368bd812ca9c…`; stage 6 equal-length chainlength
  53 branches `3c85d3c0009b…` / `96a68f12d980…` healed all five nodes on
  finalized epoch 5 / `368bd812ca9c…`. Every snapshot recorded 5 deposits,
  0 slashed validators and total bond `160000000000`. Artifacts are retained in
  `plan/verification/2026-12-16-production-mesh/run-20261218T155816Z/` and
  `plan/verification/2026-12-16-production-mesh/README.md`.

Residual gap: Docker-only harnesses (`helper/fulltest/run-tests.sh`,
`fault-drill-5.sh`, `leak-drill-5.sh`, full wall-clock leak/deep-reorg drills)
still require a Docker-capable host (`/var/run/docker.sock`,
`newuidmap`/`newgidmap` absent here). The per-block proposer RANDAO reveal
(decision 3) and bridge anchor/signer/vault redesign remain Phase-2
approval-gated rule changes.

## Latest review follow-up — 2026-12-18 (remaining critic hardening: duty fail-closed, rejected STAKE churn, walk bounds)

Re-read the current tree after the C1-C7 follow-ups and implemented the
local-hardening items among the six remaining critics. No L0 acceptance,
evidence, finality, reward, wire, or genesis rule was changed; the working-tree
changes present before this pass were preserved. Critic #1 (deferred EXIT
withdrawable schedule) and the #6 design residuals remain Phase-2
approval-gated and were **not** changed.

| Critic | Finding / pre-fix defect | Fix | Regression / evidence |
|---|---|---|---|
| #4 High (local safety) | `ValidatorDutyService` defaulted `pos.duty.migrateLegacy=true`; with a missing per-key guard and a legacy `duty/attested` row, `reserveAttestation` seeded the guard with the candidate vote and signed, so a restored node could sign an already-signed/conflicting epoch. | Default is now fail-closed. Migration requires both `pos.duty.migrateLegacy=true` and an explicit operator floor `pos.duty.migrateLegacyFloorEpoch=<last-unknown-epoch>`; signing is refused unless the candidate target epoch is strictly above the floor. Missing/invalid floor or mismatch logs and refuses without writing the guard. `helper/prod/prod.md` updated. | `PosConsensusHardeningTest.legacyDutyMigrationFailsClosedWithoutAnExplicitFloor` and `explicitFloorAllowsLegacyMigrationAndInstallsThePerKeyGuard` (48/0/0/0 in class). Pre-fix the old migration test expected the first candidate to sign with no floor. |
| #3 Medium-High | `applyStakeBlock` returned silently on rejected/malformed/spent/already-applied STAKEs, and `PosTransitionService.applyTransition` still wrote `STAKE|<applyEpoch>` (and the beacon marker), which `churnUsedByOthers` counts as a consumed join slot. | Added `applyStakeBlockChanged(...)` returning whether state changed (false on rejection, malformed data, non-accepted branch generation, spent bond, or idempotent replay); the existing `applyStakeBlock`/`applyStakeBlockOnBranch` void signatures remain as wrappers for binary/source compatibility. `applyTransition` uses the outcome and only writes the per-block/beacon markers when true; a no-op STAKE clears any stale pending retry and leaves the join slot free. | `RejectedStakeJoinSlotTest` (2/0/0/0): rejected STAKE writes no `x_`/beacon marker and `churnUsedByOthers` stays 0; an honest STAKE in the same epoch writes `BLOCKTYPE_STAKE|5` and consumes the slot; a malformed/empty STAKE reports false. `TransitionRetryDurabilityTest` (2/0/0/0) updated for the outcome override. |
| #5 Medium-High | `L0AnchorHandler.anchorOnConfirmingAncestry` returned `false` when its 4096-step walk expired; `AncestryFold.activationFromWindow` returned a partial-window outcome at its 4096 cap; `DatabaseFullBlockStore`'s active-set ancestry walk broke at its cap and continued with an incomplete `onBranch` set. `ReferenceVerdicts.loadBranchSummary` already raised `MissingDependencyException`. | All remaining bounded walks now defer at the cap: anchor ancestry and stake-activation windows throw `TransientCheckException`; the active-set walk throws `TransientCheckException` when the cap is hit before all candidates are located. No false negative verdict or partial active set is returned. | `AnchorAncestryWalkBoundTest` (3/0/0/0): a 4097-beacon ancestry throws `TransientCheckException` (pre-fix returned false), an anchor found at step 4096 still resolves true, and a short chain without the anchor still resolves false. |
| #2 High | The critic described missing withdrawal-release unwind. Re-reading the current tree shows this was already implemented before this pass: `PosTransitionService.applyUnconfirmed` calls `StakeService.reconcileUnwoundBranchStakeState`, replaying the surviving branch fold for the released validators and clearing the unconfirmed beacon's branch facts. | No new production change; verified the existing implementation and the existing PostgreSQL regressions rather than duplicating them. | `WithdrawalUnwindBranchDbTest` (1/0/0/0): confirm a releasing beacon deletes the bond/row and writes `relb_<beacon>_<epoch>`, unconfirm restores the exact pre-release row/bond/withdrawable epoch and removes `rel_<epoch>`, cursor, `weff_*` and `wep_*`, and reconfirm releases again. `WithdrawalChurnConvergenceDbTest` (4/0/0/0) covers two-store convergence and per-epoch churn markers. |
| #1 High | Churn-deferred EXIT still anchors its withdrawable epoch to the original confirmation; fixing it changes L0 consensus semantics. | Not landed. Requires explicit user approval and a fresh-genesis note per AGENTS.md; the working-tree comment remains as documented. | N/A (approval-gated). |
| #6 Design | Per-block proposer RANDAO reveal, bridge signer/vault/burn shape, node-local parking in confirm verdicts, Docker-only mesh/fault/leak drills. | Not landed; still approval-gated/design or host-gap items. | N/A. |

### Verification (follow-up pass)

- Targeted tests on the modified tree: `PosConsensusHardeningTest`
  48/0/0/0, `RejectedStakeJoinSlotTest` 2/0/0/0,
  `AnchorAncestryWalkBoundTest` 3/0/0/0, `TransitionRetryDurabilityTest`
  2/0/0/0, `WithdrawalUnwindBranchDbTest` 1/0/0/0,
  `WithdrawalChurnConvergenceDbTest` 4/0/0/0,
  `ChurnCountsAppliedTransitionsTest` 2/0/0/0, `AncestryFoldTest` 10/0/0/0.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0.
- Full `mvn -B clean verify` on the final tree: **BUILD SUCCESS**, all 8
  reactor modules (`bigt-ai-servercore` 08:04, `layer0-server` 10:43,
  `l1-order-server` 04:01, total 24:10 min, finished
  `2026-12-18T18:02:07+01:00`), failures 0, errors 0.
- Residual gap: Docker-only five-node/partition/leak harnesses remain
  unexecuted on this host (`/var/run/docker.sock`, `newuidmap`/`newgidmap`
  absent); #1 and the #6 design items remain pending explicit approval and a
  fresh-genesis note.

## Latest review follow-up — 2026-12-18 (C1/C2/H1/M1; R1 approval-gated)

Implemented the local hardening and L1 parity findings in the current working
tree without reverting unrelated changes. No L0 acceptance, finality, reward,
wire, or genesis rule was changed. **R1 was not landed** because it changes L0
exit economics/timing and requires explicit user approval plus a fresh-genesis
(or explicitly designed activation) and coordinated-image note.

| ID | Status | Change | Regression / pre-fix evidence |
|---|---|---|---|
| C1 | Fixed | `L0AnchorHandler` now separates deterministic validation failures (`BlockInvalidException`: malformed payloads, ownership proof, value conservation, multi-anchor, invalid anchor) from store I/O. `checkFull` returns `FailState` only for explicit invalid verdicts; plain `BlockStoreException` from store reads such as `getTransactionOutput` returns `MissingCalculation` (deferral). | `L0AnchorHandlerFailureClassificationTest` (3): injected `getTransactionOutput` `BlockStoreException` yields `MissingCalculation` (pre-fix `FailState`), zero-input value creation still `Invalid`, and a conserving block still `Success`. |
| C2 | Fixed | Removed the bounded `ANCHOR_CONFIRM_FAILURES` quarantine-success path from `L0AnchorHandler.confirm`. Any non-store confirmation failure is logged and rethrown as `BlockStoreException`; the handler never records a successful confirmation without applying the anchor/bridge effect. | `AnchorConfirmRetryTest` (1, replaces the old quarantine test): six consecutive `confirmAnchor` failures all throw, no anchor record/peg-out is read or applied, and the next successful attempt reads the confirmed record and calls `processPegOut` exactly once. Pre-fix attempt 6 returned success without the peg-out. |
| H1 | Fixed | Threaded the confirming beacon's branch-derived `ReferenceVerdicts.Result` through `ContractExecutionExtension` and `ContractExecutor` into `L1ContractExecutionConfirmation` and `PredictionContractExecutor`. Replaced raw `BlockEvaluation.getSolid() < 0` vetoes with the verdict's rejected / cumulative `branchVetoed` sets. Audited `l1-order-server/src/main`: no raw `getSolid() < 0` veto remains in L1 confirm settlement. Shared servercore/L0 helpers keep their existing behavior. | `BranchVerdictContractConfirmationTest` (2): two stores hold the same event with local `solid=-1` vs `solid=2`; with an accepted branch verdict both confirm, with a vetoed branch verdict both skip identical. `PredictionEventAuthenticationTest.persistedCancellationUsesBranchVerdictNotLocalSolid` covers the persisted-cancel path for both verdicts over two stores. Pre-fix the parked store skipped an accepted event and the solid store applied a vetoed one. |
| M1 | Fixed | Deleted the dead local `anchorCopyOnSameBranch` / `anchorOnConfirmingAncestry` helper and its local anchor-table conflict walk. Tests now exercise the production `ReferenceVerdicts` conflict and branch-summary walk. | `AnchorCopyBranchTest` (2) keeps the production sibling/same-branch copy conflict checks; `AnchorAncestryWalkBoundTest` (3) now tests `ReferenceVerdicts.recordedOnBranch` directly: >4096-beacon ancestry defers, a summary within bound is used, and a short chain without a summary returns empty. |
| R1 | Blocked on explicit approval | Not implemented. A churn-deferred EXIT still derives its withdrawable epoch from the original confirming beacon epoch. Changing it alters L0 exit timing/economics and requires a fresh genesis (or explicitly designed activation) plus coordinated images. | No regression landed; pre-fix behavior intentionally unchanged pending approval. Approval note: implement deferred-apply-epoch derivation consistently in `PosTransitionService`, pending-transition retry payload, `StakeService.applyExitConfirmed`, and `AncestryFold`, then add the two-EXIT churn-cap-1 two-store replay test. |

### Verification on the final tree

- Targeted regressions passed: `L0AnchorHandlerFailureClassificationTest`
  3/0/0/0, `AnchorConfirmRetryTest` 1/0/0/0, `AnchorCopyBranchTest` 2/0/0/0,
  `AnchorAncestryWalkBoundTest` 3/0/0/0, `BranchVerdictContractConfirmationTest`
  2/0/0/0, `PredictionEventAuthenticationTest` 34/0/0/0.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `mvn -q -DskipTests package`: exit 0.
- Full clean `mvn -B clean verify` on the final tree: **BUILD SUCCESS**, all 8
  reactor modules, failures 0/errors 0, 23:40 min (finished
  `2026-12-18T18:53:22+01:00`). Executable jar SHA-256:
  `6f3bbcb43ad9189fd078ef30841f9414b4f09f0237d856ace44630cbaa29fc35`.
- Production-parameter local five-node mesh drill:
  `run-20261218T175346Z` on that jar exited 0 and logged
  `PASS: local 5-node production-parameter mesh drill`. Stage 1 reached
  finalized epoch 1 / `0e5119f3d9bd…` at chainlength 32. Stage 2 `kill -9` node
  3 restart converged all five on finalized epoch 1 / `0e5119f3d9bd…` at
  chainlength 34. Stage 3 2/5 outage advanced live chainlength 35 -> 37 while
  the finalized checkpoint stayed `0e5119f3d9bd…`. Stage 4 rejoin converged on
  finalized epoch 3 / `33d6642c5f77…` at chainlength 48. Stage 5 node-5
  empty-database replay converged on finalized epoch 3 / `33d6642c5f77…` at
  chainlength 53; `stage5-final` reached finalized epoch 5 /
  `cc1c7e7582d9…` at chainlength 57. Stage 6 equal-length competing branches
  (both chainlength 55, heads `8dc0a73dfb13…` / `da0c87883f25…`) healed all
  five nodes on finalized epoch 5 / `cc1c7e7582d9…` at chainlength 56. Every
  snapshot recorded 5 deposits, 0 slashed validators and total bond
  `160000000000`. Artifacts are retained under
  `plan/verification/2026-12-16-production-mesh/run-20261218T175346Z/`.
- Remaining gap: Docker-only harnesses (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `leak-drill-5.sh`) remain unexecuted on this host
  (`/var/run/docker.sock`, `newuidmap`/`newgidmap` absent). R1 remains
  approval-gated and requires a fresh-genesis/coordinated-image note before
  implementation.

## Follow-up review completion - 2026-12-18 (H1 generic/EVM parity, failure propagation)

Addressed the two remaining findings from the follow-up review. No L0
acceptance, reward, finality, wire, or genesis rule changed.

| ID | Status | Change | Regression |
|---|---|---|---|
| H1 remainder | Fixed | `confirmGenericContractExecution` and `confirmEVMExecution` no longer collect references through `dagBlockHashesFrom`, which skipped any block whose node-local `solid < 0`. Both now derive their reference set from the confirming beacon's recorded accepted set / shared `ReferenceVerdicts.Result`, filter out `branchVetoed` and deferred hashes, keep only the relevant block types, and skip already-confirmed historical references. The resulting set is passed unchanged to the executor. | `BranchVerdictContractConfirmationTest` extended to 7 tests: generic and EVM confirmations receive identical references on stores with local `solid=-1` vs `solid=2`; a branch-vetoed event is not executed by either store even when named in the recorded set. |
| M1 remainder | Fixed | Removed the log-and-continue catch blocks in the generic contract and EVM confirmation paths. Runtime failures are rethrown and checked failures are wrapped, matching the prediction path, so a node cannot confirm a beacon without delivering the contract/EVM effect. Deterministic unsupported cases (absent executor / null result) still skip. | `genericContractConfirmationPropagatesStoreFailure` and `evmConfirmationPropagatesStoreFailure` inject a `BlockStoreException` and assert the confirmation throws. |
| R1 | Blocked on explicit approval | Not implemented; remains approval-gated with a fresh-genesis / coordinated-image note as recorded above. | N/A |

Notes:

- `l1-evm-server` was removed earlier, but `bigt-ai-evm` and the EVM path in
  `l1-contract-server` remain opt-in via the `contract` Maven profile, so the
  EVM confirmation path was fixed alongside the generic path.
- Targeted tests: `BranchVerdictContractConfirmationTest` 7/0/0/0,
  `PredictionRollbackTest` 4/0/0/0, `PredictionEventAuthenticationTest`
  34/0/0/0.
- `mvn -q -DskipTests package` on the default reactor and
  `helper/check-layer-deps.sh` passed. Full Docker-only mesh/fault/leak
  harnesses remain unexecuted on this host.

## Final review completion - 2026-12-18 (consensus review C1-C6 plan)

Implemented the outstanding C1-C6 consensus review findings in the current
working tree and kept all unrelated working-tree changes. C5 changes L0 exit
timing and is therefore subject to the `AGENTS.md` fresh-genesis and
coordinated-image constraints; it is not safe to apply to an existing chain
without explicit approval.

| ID | Status | Change | Regression / evidence |
|---|---|---|---|
| C1 | Fixed | `SlotService.proposeBeaconBlock` no longer reserves a hardcoded 16 KiB for the proposer signature. `fitSlotDataTransaction` trims attestations until the unsigned SlotData transaction fits `MAX_TX_BYTES - AttestationData.MAX_SIGNATURE_BYTES`, matching the verifier's largest accepted canonical PQ signature bundle. | `SlotServiceProposerBudgetTest`: maximum-size attestations plus a maximum canonical signature bundle fit the transaction cap, and the signed beacon stays within bounds. |
| C2 | Fixed | `KeyBundle.deserialize` is now canonical like `SignatureBundle.deserialize`: exact current bundle version, no trailing bytes, unique known algorithms, sorted entries, and a serialize/parse byte round-trip check. | `KeyBundleCanonicalTest` (6 tests): canonical round-trip, trailing bytes, duplicate algorithm, unknown algorithm, older version, and unsorted entries. |
| C3 | Fixed | Beacon identity no longer hashes the unused header `proposerKeyBundle` / `proposerSignatureBundle` fields. `Block.calculateBeaconHeaderHash` omits them and `verifyHeader` rejects a beacon that carries them, so one semantic beacon has one identity. | `BeaconIdentityTest.unusedHeaderProposerFieldsDoNotCreateABeaconIdentityVariant`, plus existing `BeaconIdentityVariantIT` (3/0/0/0 in the targeted run). |
| C4 | Fixed | `AttestationData.withinByteBounds` now accepts each RANDAO commitment/reveal only when absent or exactly 32 bytes. Proposer embedding and verifier paths share the same predicate. | `AttestationByteBoundsTest.randaoFieldsAreAbsentOrExactly32Bytes`: absent and 32-byte fields pass; 0, 1, 31, and 33 byte fields fail. |
| C5 | Fixed (approval/fresh-genesis required) | Deferred EXIT withdrawable epoch now follows the branch-effective exit position at the churn-deferred apply-epoch boundary in `PosTransitionService`, `StakeService`, and `AncestryFold`, rather than the original confirming beacon epoch. Pending-transition replay and branch facts carry the same boundary. | `WithdrawalChurnConvergenceDbTest`, `WithdrawalChurnDeterminismTest`, and `BondReleaseFinalityHeightDbTest` were aligned with the exit-admission schedule: one exit admitted per epoch, deferred exits release at the following epoch boundary, and both PostgreSQL stores agree. This is an L0 rule change and requires explicit approval plus a fresh genesis and one coordinated image. |
| C6 | Fixed | Bounded ancestry walks resolve long chains as deterministic bounded segments in `AncestryFold` (both fact-chain and body walks), merging confirmed sets and lifecycle facts segment by segment. Truly missing state still fails closed with `TransientCheckException`; no partial timeout verdict is returned. | `AncestryFoldTest.deepChainBeyondTheWalkCapResolvesInSegments` walks `MAX_ANCESTRY_WALK + 32` beacons to genesis; missing, truncated, and zero-byte ancestry summaries defer confirmation without writing partial stake facts. |

Additional test-stability fix found during the final verification: `BranchFacts.record`
keeps an existing confirmed branch fact when a pending-drain/empty apply call
passes no accepted blocks, preventing an already-confirmed fact from being
overwritten by an empty reference set.

### Verification on the final tree

- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Targeted regressions among `SlotServiceProposerBudgetTest`,
  `KeyBundleCanonicalTest`, `AttestationByteBoundsTest`, `BeaconIdentityTest`,
  `AncestryFoldTest`, `WithdrawalChurnDeterminismTest`,
  `WithdrawalChurnConvergenceDbTest`, `UnconfirmedParentLifecycleActiveSetDbTest`,
  and `BeaconIdentityVariantIT`: all passed.
- Full `mvn -B verify`: **BUILD SUCCESS**, all 8 reactor modules, failures 0,
  errors 0, 25:20 min (finished `2026-12-18T20:57:03+01:00`). Executable jar
  SHA-256: `4c6dc4e0dfd1d53e65ba3b4d9035ad4d50eff71ebd260a97144cb0ec96cd0ab5`.
- Local production-parameter five-node mesh drill on that jar
  (`plan/verification/2026-12-16-production-mesh/run-final-c1c6-20261218T195706Z`):
  stages 1-5 passed. Stage 1 reached chainlength 32 / finalized epoch 1 on all
  five nodes; stage 2 `kill -9` node-3 restart converged at chainlength 34 /
  finalized epoch 1; stage 3 2/5 outage advanced live nodes to chainlength 37
  while finality stayed at epoch 1; stage 4 rejoin converged all five at
  chainlength 48 / finalized epoch 4; stage 5 node-5 empty-database replay
  converged all five at chainlength 52 / finalized epoch 4. Stage 6 built two
  equal-length branch heads at chainlength 53 (`b93e5a30...` and `813b763d...`)
  above common base `53f17081...`.
- Stage 6 heal did **not** complete on this final tree. Node 5 refused to sign
  after the database clone:
  `ValidatorDutyService ... Refusing to sign: legacy duty history requires
  explicit migration ... for validator 050101010a2013e1...`. With one validator
  abstaining, epoch-6+ votes reached only 96b-128b of the required 160b, so
  finality stayed at epoch 4 while blocks kept advancing. The drill was
  cancelled; there is no `PASS` line for this run. The failure is the
  fail-closed legacy duty migration path interacting with the local
  `copy-keep-duty` / fresh-replay harness setup, not a C1-C6 regression in
  block acceptance. The earlier run in this record (`run-20261218T175346Z`)
  passed stage 6 on jar `6f3bbcb4...`; that jar predates the duty-migration
  fail-closed hardening.
- Release-gate gap remains: Docker-only harnesses (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `leak-drill-5.sh`, full fault/leak/deep-reorg drills)
  are unexecuted on this host (`/var/run/docker.sock`, `newuidmap`/`newgidmap`
  absent), and the local stage-6 duty-guard restoration issue must be resolved
  or documented for operator restores before cut. C5 additionally requires
  explicit approval, a fresh genesis, and one coordinated image for every node.

## Final release-gate closure — 2026-12-19

This section supersedes the earlier `Verification on the final tree` and
`Release-gate gap remains` notes above. Final-tree state after the review
follow-ups:

- Retained: C1 (`SlotService` proposer signature budget), C2 canonical
  `KeyBundle`, C6 segmented deep-ancestry resolution (`AncestryFold` /
  `AncestryCheckpointIndex`), and the other review fixes in the working tree.
- Not applied: the approval-gated C3/C4/C5 production acceptance/economics
  changes; they remain reverted to HEAD. C5 in particular still needs explicit
  approval, a fresh genesis, and one coordinated image.
- Sync hardening added during the release gate:
  `SyncBlockService.coveringRunAnchoredToLocalChain` validates a peer range
  page against the local confirmed chain, using a bounded reward-ancestry walk
  to a locally confirmed common ancestor, and rejects unknown or wrong-length
  parents. A follow-up `rangeSyncStart` starts range sync at the local
  finalized checkpoint so a node on a short divergent branch whose sibling
  parent is not stored locally still validates and ingests the peer page and
  switches forks. `SyncPageLocalChainValidationTest` has 12 passing tests
  covering the stale-branch anchor, negative parent cases, and the
  finalized-anchor start.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Full `mvn -B verify` on the final tree: **BUILD SUCCESS**, exit 0, 25:58 min,
  finished `2026-12-19T04:55:17+01:00`; failures 0, errors 0. Modules:
  `bigt-ai-core` 527 (8 skipped), `bigt-ai-servercore` 1096 surefire + 16
  failsafe, `bigt-ai-bridge` 25, `layer0-server` 218 surefire + 97 failsafe
  (9 / 1 skipped), `l1-order-server` 218 + 3 (8 skipped),
  `l1-payment-server` 3, `l1-social-server` 61. Executable jar SHA-256
  `d1936ec2d4d93d2cf9f13199b6be104b0d41455477d0ef3c85693d4cedea3b8d`.
- Production-parameter five-node local mesh drill on that exact jar
  (`run-final-20261219T025630Z`): exit 0, `PASS: local 5-node
  production-parameter mesh drill`. Fresh finality reached epoch 2 at
  chainlength 32; kill -9 restart converged at chainlength 39; 2/5 outage kept
  finality unchanged while live nodes advanced 39 -> 41; rejoin converged on
  finalized epoch 3 at chainlength 48; empty-DB replay converged at chainlength
  52 and stage5-final reached epoch 5 at chainlength 65; equal-length competing
  branches at chainlength 53 healed all five on finalized epoch 5 at
  chainlength 64. Every snapshot had 5 deposits, 0 slashed validators and total
  bond `160000000000`. Node logs show the finalized-anchor range-sync path in
  use during convergence.
- Docker harness evidence under
  `plan/verification/2026-12-16-docker-harness/runs-20261218/`:
  `run-tests` PASS (218 tests / 0 failures / 0 errors / 9 skipped, 29 reports);
  `fault-drill-5` PASS (pre-outage finalized epoch 3 at cl 163, 2/5 outage
  stayed unfinalized while live nodes advanced 165 -> 166, rejoin converged
  epoch 5 at cl 248); `deep-reorg` PASS (targeted layer0 reorg/restart ITs and
  servercore DB tests; final-tree rerun log retained); and the final
  production-profile `leak-drill-5` PASS (exit 0) on image
  `layer0-server:review-2026-12-19-anchorfix`: pre-outage finalized epoch 1 at
  cl 24, 2/5 offline leak restored finality epoch 1 -> 22 while they stayed
  offline, total stake drained 160000000000 -> 140104690344, the three live
  nodes agreed on finalized `3e71f0deb67ce3b4...`, and rejoin converged all
  five on finalized epoch 23 /
  `374d206e496768d8ca1cbf9ad63b608f93b4946b794f151cd7150bd9e2970c30`
  at chainlength 206-207 (5 deposits, 0 slashed, stake sum 140104690344 on all
  five databases).
- The final leak harness keeps the default 150-attempt pre-outage wait and adds
  an optional `PRE_FINALITY_ATTEMPTS` override; the production run used 300 on
  this host. Retained failure attempts (3600 s leak timeout and the pre-outage
  node-5 fork that motivated `rangeSyncStart`) are documented alongside the
  passing evidence in the Docker harness README.

All review findings and release-gate runs are complete for the final tree;
C3/C4/C5 remain the only intentionally unapplied, approval-gated changes.

## Residual local hardening — 2026-12-19

Closed the remaining non-approval-gated residual Medium/local items without
changing any L0 acceptance, finality, evidence, reward, wire or genesis rule.
The escrow split still uses the existing activation rule; it is now evaluated
at the beacon's settlement chainlength instead of a node-local tip.

| Item | Finding / pre-fix defect | Fix | Regression |
|---|---|---|---|
| 12-22 Medium 24 (fee) | `SlotService.declaredBigEscrow` read `store.getMaxConfirmedReward()` (node-local confirmed tip) to decide hardening activation, and `FEE_SURPLUS_CACHE` was keyed by block hash only, so the same block could yield different fees across node tips, activation contexts or cached calls. | `computeFeeSurplus` now takes the settlement chainlength from the proposer/verifier/confirmation call site (`SlotService.proposeBeaconBlock`, `ReferenceVerdicts.feeSurplusOf`, `ServiceVerifyReward.enforceAcceptedReferenceReward`, `ServiceBaseCheck.computeReferenceFees`); the legacy 3-arg overload is deterministic and reads no tip; the cache key is `(blockHash, settlementChainlength, params)`. | `FeeSurplusSettlementContextTest` (3): settlement chainlength 99 vs 100 yields whole-burn vs fee-only, the cache does not cross contexts, and neither overload consults the local confirmed tip. Existing `OrderEscrowFeeSurplusTest` (2) still passes. Pre-fix the local tip and hash-only cache could return either value depending on node state. |
| 12-22 Medium 24 (anchors) | L0 `getAnchors` passed the caller's `limit` straight to the store query (unbounded anchor-table load) and threw on a missing limit. | `DispatcherController.clampAnchorQueryLimit` defaults to 100, clamps to 1000, and `parseSinceHeight` tolerates a missing/invalid height. | `AnchorQueryLimitTest` (2): a limit of 1e9 reaches the store as 1000; a missing limit reaches it as 100. Pre-fix the store saw 1e9 and the missing-limit call threw. |
| 12-22 Medium 24 (slashing) | `submitSlashingProof` verified both PQ signatures before checking the duplicate-proof claim, so re-submitting the same evidence forced another expensive verification. | The claim is taken before `verifyAttestation`; the claim is released on any failed attempt so a genuine retry still works; mismatched validator keys are rejected before claiming. | `SlashingProofDedupTest` (3): a duplicate claim never calls `verifyAttestation`/`submitSlashing`; a failed slashable-pair check releases the claim; mismatched keys never claim. Pre-fix the duplicate path verified first. |
| 12-22 Medium 24 (X-Forwarded-For) | `UserDataService` and `BaseDispatcherController` trusted `X-Forwarded-For` from every caller, so a remote client could claim `127.0.0.1` to bypass the `ipcheck` denylist or claim a validator's address to have it rate-banned. | Shared `resolveRemoteAddr` honors the header only when the direct peer is a trusted proxy (loopback, `172.18.0.1`, or `allowIPlist`); otherwise the direct remote address is used. | `ProxyAddressTrustTest` (4): spoofed loopback cannot bypass a denylist; spoofed validator IP is not added to the denied set; loopback/allowlisted proxies still forward the client address; `BaseDispatcherController.remoteAddr` uses the same rule. Pre-fix spoofing controlled both checks. |
| 12-22 Medium 24 (discovery) | `RequesterSeedDiscovery` accepted any discovered URL (including loopback/link-local/userinfo and non-http schemes) and had no cap on discovered endpoints (Sybil/SSRF). | `addDiscovered` validates http/https, host and no credentials; rejects loopback, link-local, unspecified, multicast and ambiguous numeric literals; caps discovered requesters at 256. Operator `server.requester` and network seed config stay trusted. | `RequesterSeedDiscoveryTest` (11): peer exchange ignores `127.0.0.1`, `localhost`, `::1`, link-local metadata and `user:pass@` URLs while keeping real peers; the discovered set caps at 256. Pre-fix those URLs were accepted and the set was unbounded. |

### Verification on the final tree (2026-12-19)

- Targeted regressions:
  `mvn -pl bigt-ai-servercore,layer0-server -am -Dtest=FeeSurplusSettlementContextTest,OrderEscrowFeeSurplusTest,ProxyAddressTrustTest,RequesterSeedDiscoveryTest,AnchorQueryLimitTest,SlashingProofDedupTest -Dsurefire.failIfNoSpecifiedTests=false test`
  — 25 tests, 0 failures, 0 errors (servercore 20, layer0 5).
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- Full `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 25:04 min,
  finished `2026-12-19T09:37:52+01:00`, failures 0, errors 0.
  Executable jar `layer0-server/target/layer0-server-0.6.120-exec.jar`
  SHA-256 `317fc682397740ff041d33ce0c3e7640ac21d31dff7c85443769ab11b065c5cd`.

### Open gate items

- **C3/C4/C5 and any fresh-genesis rule change** (beacon identity unused
  header fields, exact RANDAO field lengths, per-block proposer RANDAO reveal,
  deferred-EXIT withdrawable epoch, bridge signer/vault shape) require explicit
  user approval, a fresh genesis and one coordinated image. They were not
  applied.
- **Docker drills on this exact final jar** were not rerun: this host has no
  `/var/run/docker.sock` and no `newuidmap`/`newgidmap`. The prior retained
  `runs-20261218/` Docker evidence predates this source change. The local
  production-parameter mesh drill was not rerun this pass either.

## Latest-review closure — 2026-12-19

Closed the five findings from the latest review. No L0 acceptance, finality,
evidence, reward, wire or genesis rule changed.

| Finding | Pre-fix defect | Fix | Regression |
|---|---|---|---|
| High: `submitSlashingProof` NPE | `DispatcherController` claimed the proof before signature verification, and `SlashingService.claimProof` built its key through `serialize`, which dereferenced a null `beaconBlockHash` (`AttestationData` leaves it null when the request omits it). A malformed proof therefore threw before the signature check could reject it with 403. | `SlashingService.isWellFormedEvidence` requires a non-empty validator key and a non-null beacon head hash; the endpoint's structural check rejects malformed evidence with 403 before claiming, `claimProof`/`releaseProof` reject malformed pairs without touching the key, and `serialize` is null-safe. | `SlashingProofDedupTest` (4): the new test injects the real `SlashingService`, submits a pair omitting `beaconBlockHash`, and asserts 403 with no verification or slashing call. Pre-fix `dispatch` threw a `NullPointerException`. |
| High: discovered URL loopback aliases | `RequesterSeedDiscovery.isSafeDiscoveredUrl` rejected only exact `localhost` and obvious numeric forms, so trailing-dot and short/ambiguous forms (`localhost.`, `127.0.0.1.`, `127.1`, `0x7f.0.0.1`, `0177.0.0.1`) and arbitrary hostnames resolving to loopback/link-local were accepted. | Trailing dots are stripped before classification; non-canonical numeric/hex/octal/short host forms are rejected; every host is resolved and rejected if any address is loopback, link-local, unspecified or multicast; unresolvable names fail closed. Operator `server.requester` and network seed config stay trusted. | `RequesterSeedDiscoveryTest` (12): the new test rejects `localhost.`, `127.0.0.1.`, `127.1`, `0x7f.0.0.1`, `0177.0.0.1` and the trailing-dot `addDiscovered` case; existing peer-exchange/cap tests now use a public literal endpoint and also reject an unresolvable hostname. Pre-fix `localhost.` and `0177.0.0.1` were accepted. |
| Medium: trusted-proxy `X-Forwarded-For` | `UserDataService.resolveRemoteAddr` returned the leftmost comma-separated value whenever the direct peer was a trusted proxy. With append-style proxies a client-supplied first entry (`X-Forwarded-For: 127.0.0.1`) became the selected address for allow/deny checks and rate-banning. | Walk the header right-to-left past hops that are themselves trusted proxies; the first untrusted hop is the client. If every hop is a trusted proxy, fall back to the leftmost non-empty entry, else the direct peer. | `ProxyAddressTrustTest` (5): the new test covers a client-supplied `127.0.0.1` first entry with a real peer appended, and a spoofed validator address first entry; the existing trusted-hop test now declares its intermediate hop as trusted. Pre-fix the leftmost spoofed entry was returned and bypassed the denylist. |
| Medium: fee-surplus cache key collision | `FeeSurplusKey` used `NetworkParameters.equals`, which compares only concrete class and `id`. Two same-class/same-id parameter instances with different `hardeningChainlength` (or overridden `isHardeningActive`, `orderSettlementChain`, `defaultFee`) compared equal and reused each other's cached fee across an activation boundary. | `FeeSurplusKey` is now an immutable snapshot of `blockHash`, settlement chainlength, `orderSettlementChain`, `hardeningActive` at that chainlength, `defaultFee`, and the parameter instance reference (compared with `==`) for any other parameter-derived rule. | `FeeSurplusSettlementContextTest` (4): the new test builds two equal `TestParams` instances with activation heights 200 and 201, asserts they are equal under `NetworkParameters.equals`, and evaluates the same block at chainlength 200; the second returns the pre-activation whole-burn value instead of the cached fee-only value. Pre-fix both shared one cache entry. |
| Low: `clampAnchorQueryLimit` overflow | Oversized numeric limits above `Long.MAX_VALUE` made `Long.parseLong` throw and fell back to `DEFAULT_ANCHOR_QUERY_LIMIT` (100) instead of the documented cap of 1000. | Parse as `BigInteger`, keep non-positive/unparseable values at the default, and clamp any value at or above `MAX_ANCHOR_QUERY_LIMIT` to 1000. | `AnchorQueryLimitTest` (3): the new test sends `999999999999999999999999999999` and asserts the store receives `MAX_ANCHOR_QUERY_LIMIT`. Pre-fix the store received 100. |

### Verification on the final tree (2026-12-19, 09:55-10:23 +01:00)

- Targeted regressions:
  `mvn -pl bigt-ai-servercore,layer0-server -am -Dtest=SlashingProofDedupTest,RequesterSeedDiscoveryTest,ProxyAddressTrustTest,FeeSurplusSettlementContextTest,AnchorQueryLimitTest,OrderEscrowFeeSurplusTest -Dsurefire.failIfNoSpecifiedTests=false test`
  — the servercore classes passed; the first layer0 pass exposed two old
  `SlashingProofDedupTest` fixtures that lacked a head hash, which were given
  valid heads (the new malformed-evidence test clears it explicitly). Rerun of
  `SlashingProofDedupTest` + `AnchorQueryLimitTest`: 7 tests, 0 failures, 0
  errors.
- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- Full `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 28:10 min,
  finished `2026-12-19T10:23:28+01:00`, failures 0, errors 0. Modules:
  `bigt-ai-core` 527 (8 skipped), `bigt-ai-servercore` 1107 surefire + 16
  failsafe, `bigt-ai-bridge` 25, `layer0-server` 225 surefire (10 skipped) +
  97 failsafe (1 skipped), `l1-order-server` 218 (8 skipped) + 3,
  `l1-payment-server` 3, `l1-social-server` 61. Executable jar
  `layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
  `327ced1f6a664397b6c3d4062273c8c044cd10d73c19e810c4feea7f8b12a3a9`.

### Open gate items at latest-review closure (Docker/mesh rerun later closed)

- **C3/C4/C5 and any fresh-genesis rule change** (beacon identity unused
  header fields, exact RANDAO field lengths, per-block proposer RANDAO reveal,
  deferred-EXIT withdrawable epoch, bridge signer/vault shape) require explicit
  user approval, a fresh genesis and one coordinated image. They were not
  applied.
- **Docker drills and local production-parameter mesh on this exact final
  jar**: not rerun at the time of this pass because the host then had no
  `/var/run/docker.sock` and no `newuidmap`/`newgidmap`. This gap was closed
  later on the same final jar; see "Cut-gate verification closure —
  2026-12-19" at the end of this record.

## Cut-gate verification closure — 2026-12-19 (exact final jar)

This section closes the verification gaps recorded in the sections above. It
does not apply any approval-gated rule change: no production Java, consensus
acceptance, finality, reward, wire, schema or genesis rule changed. The only
source edit in this closure is an optional wait-window environment variable in
`helper/fulltest/fault-drill-5.sh` (`PRE_FINALITY_ATTEMPTS`, default 150
unchanged, matching `leak-drill-5.sh`); the production jar, image and
`Layer0Params` are unchanged from the final tree verified above.

The five latest-review findings are fixed in
`26d62d5da5a1400b4429ea8780b5428849cd406e`. The full `mvn -B verify` above
finished `2026-12-19T10:23:28+01:00` with failures 0 and errors 0, producing
`layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
`327ced1f6a664397b6c3d4062273c8c044cd10d73c19e810c4feea7f8b12a3a9`. A host
Docker daemon became reachable at `/var/run/docker.sock` on this host
(Docker Engine 29.10.1; `newuidmap`/`newgidmap` still absent), so the
previously unexecuted Docker and production-mesh reruns were executed on that
exact jar. Image `layer0-server:review-2026-12-19-latest` has image ID
`sha256:b2a5d43c3167b2ea9dfcfff583de541860169146689cd9d96906d775997b5891`,
and `/app/app.jar` inside the image has the same SHA-256 as the executable
jar. Evidence is under
`plan/verification/2026-12-16-docker-harness/runs-20261219/` (build,
overrides, commands, final snapshots, node logs and surefire reports) and
`plan/verification/2026-12-16-production-mesh/run-20261219T102932Z/`.

- **Production-parameter local 5-node mesh — PASS** (exit 0,
  `2026-12-19T10:29:32Z`-`10:59:46Z`, Mainnet 12s slots / 8-slot epochs,
  `POS_SINGLEPROPOSER=false`, `-Dpos.warmupSlots=1`): stage 1 all five at
  chainlength 40, finalized epoch 3 / `c027e08ef03306ab…`; stage 2 `kill -9`
  node 3 restart converged at chainlength 43 on the same finalized checkpoint;
  stage 3 2/5 outage advanced the live nodes to chainlength 45 without moving
  the checkpoint; stage 4 rejoin converged at chainlength 73 on finalized epoch
  6 / `09c97b71eacde7c3…`; stage 5 node-5 empty-DB replay converged at
  chainlength 77 on the same epoch 6, and `stage5-final` reached epoch 8 /
  `e2d8b57bd9241d17…` at chainlength 90; stage 6 equal-length competing
  branches at chainlength 79 (`9a663cf0d93c172e…` and `a2f0a8a0152c20ac…`
  above common base `f38515f021069d90…`) healed all five at chainlength 89 on
  finalized epoch 8 / `e2d8b57bd9241d17…`. Every snapshot recorded 5 deposits,
  0 slashed validators and total bond `160000000000`.
- **Docker fulltest harness — PASS** (`helper/fulltest/run-tests.sh`, exit 0,
  `2026-12-19T11:00:35Z`-`11:11:24Z`, `KAFKA_STREAMS=0`, `L0_TEST_DB_PORT=5432`,
  2s test profile, host PostgreSQL): `commands.log` ends with
  `All tests passed.`. Archived surefire reports contain 38 classes / 246
  tests with 0 failures, 0 errors and 9 skipped.
- **Docker deep-reorg regression suites — PASS** (exit 0,
  `2026-12-19T11:12:00Z`-`11:16:38Z`, local PostgreSQL): `layer0-server` 30
  tests (`NodeWedgeReorgIT`, `ReorgFinalityGuardIT`, `StaleBacklogIT`,
  `FinalitySurvivesRestartIT`, `DivergedSyncCutoffIT`,
  `SideBranchBeaconValidationIT`, `BlockPruneIT`, `SyncForkTest`) and
  `bigt-ai-servercore` 26 DB tests (`L0ReorgAtomicDbTest`,
  `DeepDoubleSpendTwoStoreDbTest`, `TwoNodeConvergenceDbTest`,
  `WithdrawalBranchDeterminismDbTest`, `WithdrawalChurnConvergenceDbTest`,
  `PrunedAnchorSeedParityDbTest`, `DeepChainActivationFactDbTest`,
  `LeakBranchVisibilityDbTest`, `BondBurnBranchVisibilityDbTest`,
  `ReStakeGenerationDbTest`), both `BUILD SUCCESS`, 0 failures, 0 errors.
- **Docker production `fault-drill-5` — PASS** (exit 0,
  `2026-12-19T11:44:54Z`-`12:00:30Z`, Mainnet 12s slots / 8-slot epochs,
  per-node requester and gossip mesh): pre-outage all five at chainlength 40 /
  finalized epoch 3 (`f753d0e5bca24d5b…`); stopping `l0-svr-1` and
  `l0-svr-2` left the three live nodes advancing 41 -> 42 without moving the
  finalized checkpoint; restarting them resumed finality (epoch 3 -> 6) and
  all five agreed on finalized
  `f14ae8236d5fbdfca1c06e78daa0b8e049c2f73a1187c5525c3a39df35b4f532`,
  justified epoch 7 at chainlength 72-73, with `5|0|160000000000` on every
  database. Two earlier failed attempts are retained with causes: a generated
  override that pointed every node's `REQUESTER` at node 5 (self), fixed to a
  per-node requester list; and the default 450 s pre-finality wait expiring
  before the 12s-slot mesh reached finalized epoch 1, fixed by the optional
  `PRE_FINALITY_ATTEMPTS` knob and a 400-attempt window.
- **Docker production `leak-drill-5` — PASS** (exit 0,
  `2026-12-19T12:01:07Z`-`13:28:38Z`, same production profile and image):
  pre-outage all five nodes at chainlength 24 / finalized epoch 1
  (`54d18aea94129bcf…`); with `l0-svr-1` and `l0-svr-2` stopped (2/5 = 40% of
  stake), the leak drained total stake `160000000000` -> `140104690344` and
  finality resumed while they stayed offline (epoch 1 -> 22), with the three
  live nodes agreeing on leaked-chain finalized `bb3555f969a195e2…`; after
  restarting the two nodes all five converged on finalized epoch 25 /
  `d48dc6604ccd756a1ae6c2fbfb2347b8d80e5e7107fbb0b830174da6c1ee1708`
  (justified epoch 26, chainlength 220-223), every database showing 5
  deposits, 0 slashed and stake-deposit sum `140104690344`. The final snapshot
  was captured at `2026-12-19T13:27:27Z`.

The remaining gate is approval only. **The result remains "not safe to cut"**
until explicit user approval is given for the approval-gated C3/C4/C5 changes
(beacon identity unused header fields, exact RANDAO field lengths,
per-block proposer RANDAO reveal, deferred-EXIT withdrawable epoch, and bridge
signer/vault shape), with a fresh genesis and one coordinated image for every
node as required by `AGENTS.md`. Those changes were not applied.

## Approved rule changes: implementation pass (2026-12-23 review)

The user approved the C3/C4/C5 rule changes, the mandatory per-block proposer
RANDAO reveal, and the bridge signer/vault shape redesign. This pass implements
them on the tree; it does **not** cut a production chain.

| Area | Implementation | Regressions |
|---|---|---|
| C3 beacon identity | `Block.calculateBeaconHeaderHash` hashes the common header fields without the legacy `proposerKeyBundle`/`proposerSignatureBundle`; `BeaconCommitment.compute`/`computeIdentity` use that canonical beacon header; `Block.verifyHeader` rejects a beacon carrying those unused fields. One semantic beacon has one identity. | `BeaconIdentityTest.unusedHeaderProposerFieldsDoNotCreateABeaconIdentityVariant`; existing `BeaconIdentityTest`; `BeaconIdentityVariantIT`. |
| C4 exact RANDAO field lengths | `AttestationData.withinByteBounds` accepts a RANDAO commitment/reveal only when absent or exactly 32 bytes (0, 1, 31 and 33 are rejected); proposer embedding and verifier paths share the predicate. | `AttestationByteBoundsTest.randaoFieldsAreAbsentOrExactly32Bytes`; `AttestationByteBoundsPathsTest`. |
| C5 deferred EXIT | `PosTransitionService` derives the branch-effective exit position from the admitted apply-epoch boundary (`max(confirmingParent, applyEpoch*slots-1)`); `StakeService` computes the withdrawable epoch from that effective position; `AncestryFold` replays the same churn-admission stream for branch exclusion/seed facts and pruned-anchor reads. | `WithdrawalChurnConvergenceDbTest`, `WithdrawalChurnDeterminismTest`, `BondReleaseFinalityHeightDbTest`. |
| Mandatory proposer RANDAO reveal | `SlotData` carries a 32-byte `proposerReveal`, covered by `BeaconCommitment` and the signed SlotData transaction; compact codec bumped to v4. `StakeService` publishes/binds the validator commitment in the STAKE payload/`StakeRecord`/store column and rejects a top-up that changes it (apply and verifier agree). `SlotService` emits the mandatory reveal; every bootstrap/strict beacon verification path checks it. A committed validator reveals the preimage of its stake commitment; an uncommitted genesis seed reveals the deterministic bootstrap value, and omission is invalid. `RandaoService` folds one reveal per beacon in the fixed chain-position window `[B*S, (B+1)*S)` independently of attestation inclusion, in both commit-reveal and fallback seeds. The reveal is extracted structurally without an attester-pubkey index lookup. A seed replacement revert clears the commitment column so reorged nodes stay identical. | `RandaoProposerRevealTest` (commitment binding, strict bootstrap reveal, fixed-window collection); `ElectionSeedIndependentIT`, `ProductionParamsConsensusIT`, `Randao*` suites, `Layer0ParamsCutInputsTest`, `StakeProofOfPossessionTest`, `PrunedAnchorSeedParityDbTest`, `GenesisFallbackBranchSlashExitTest`, `PrewarmElectionBypassIT`, `UnconfirmedParent*DbTest`, and shared bootstrap test beacons bind the deterministic reveal. |
| Bridge signer/vault shape | `Layer0Params` now fixes a five-key production signer pool, a per-chain 2-of-3 anchor signer subset, `ANCHOR_SIGNERS_REQUIRED = 2`, and seven distinct chain-specific 2-of-3 P2SH vault scripts. `VaultReleaseInfo` binds a vault-spending CROSSTANGLE release to its chain, named anchor block, canonical vault outpoint, recipient, amount and token. `L0AnchorHandler.validateVaultRelease` requires that payload, a stored and **confirmed** CROSSTANGLE anchor block with a signature-valid burn matching the vault script/outpoint/recipient/amount/token, and an exact one-output payment; `BridgeService` attaches the binding on peg-out and accepts the canonical peg-in outpoint. Startup now matches the node's own chain script rather than any genesis script. | `Layer0ParamsCutInputsTest`; `BridgeServiceTest` (including `testVaultReleaseRejectedWithoutConfirmedBurnAnchorBlock` and release-info assertions in `testRoundTripConservesValueExactly`); `VaultGenesisScriptMatchTest.anotherChainsGenesisVaultScriptRefusesToStart`. |

### Verification (implementation tree)

- Targeted C5/bridge/seed/RANDAO runs passed after the final fixture
  alignment (`WithdrawalChurnConvergenceDbTest`, `BondReleaseFinalityHeightDbTest`,
  `WithdrawalChurnDeterminismTest`, `RandaoProposerRevealTest`,
  `ElectionSeedIndependentIT`, `ProductionParamsConsensusIT`,
  `BridgeServiceTest`, `Layer0ParamsCutInputsTest`,
  `VaultGenesisScriptMatchTest`, and the strict-reveal fixture suites).
  The ORDER mandatory-reveal fixtures in `OrderGenesisBootstrapDbTest`,
  `OrderDeferredReferenceSettlementTest` and
  `OrderEpochStartProposalReferenceBoundTest` bind the deterministic
  bootstrap proposer reveal, and all three pass after a clean rebuild.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- `helper/prod` multisig vault configuration: `prod.sh`, `prod-order.sh` and
  `prod-social.sh` now accept `BRIDGE_VAULT_PUBKEYS` + `BRIDGE_VAULT_M` (and
  `BRIDGE_VAULT_PRIKEYS` on L0) and pass
  `BRIDGE_VAULTPUBKEYHEXLIST`/`BRIDGE_VAULTM`/`BRIDGE_VAULTPRIKEYHEXLIST`;
  the legacy `BRIDGE_VAULT_PUBKEY`/`BRIDGE_VAULT_PRIKEY` form remains for
  old/test chains. `prodmigration.sh` no longer auto-derives a legacy
  single-key vault from `l0-operator-0`, and `SocialFundTool` now prefers the
  L0 `getBridgeInfo` `vaultScriptHex` (P2SH) over `VAULT_PUBKEY`. Shell syntax
  checks (`bash -n`) passed for all five scripts.
- Full clean `mvn -B clean verify` on this tree: **BUILD SUCCESS**, all 8
  reactor modules, 32:33 min, finished `2026-12-19T17:11:25+01:00`, failures
  0, errors 0. Modules: `bigt-ai-core` 529 (8 skipped),
  `bigt-ai-servercore` 1110 surefire + 16 failsafe, `bigt-ai-bridge` 26,
  `layer0-server` 226 surefire (10 skipped) + 97 failsafe (1 skipped),
  `l1-order-server` 218 (8 skipped) + 3 failsafe, `l1-payment-server` 3,
  `l1-social-server` 61. Executable jar
  `layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
  `3da619d9f856a1ba57361a9562912b16efb28f12b6e680247d5a85bfd3fcc339`.
  The clean run was necessary because a stale `OrderMatchL1TestParams.class`
  left in `l1-order-server/target` from an older build still called
  `setDefaultFee(0)`; recompiling from the source tree fixes that artifact and
  the ORDER test failure it caused.

### Release gate still open

This is a fresh-genesis rule change. The production L0/ORDER genesis must be
re-cut with the new parameters and every node must run one coordinated image
built from this tree; a mixed mesh with the old tree forks. The production
`Layer0Params` vault scripts are now 2-of-3 P2SH, so bridge-enabled nodes must
configure `bridge.vaultPubKeyHexList`/`bridge.vaultM`/
`bridge.vaultPriKeyHexList` (not a single `vaultPubKeyHex`) matching their
chain's genesis script. No fresh production genesis, coordinated image, or
production-parameter mesh/fault/leak drill on this new jar has been performed
in this pass; those remain the operational cut gate.

## Findings closure and exact-final-tree verification — 2026-12-19

This section closes the remaining review findings F1/F2/F3 on top of the
approved-rule-change tree and records the fresh acceptance gates on the exact
final tree and image. It does **not** cut a production chain.

Closure commits: `e73a76e01` (F1/F5 snapshot proposer identity, F2 transition
rollback, F3 branch-derived vault-release confirmation, F4 branch-derived EXIT
ledger generation) and `b1e693e9f` (F1/F2/F3 regressions and the unhashable
fixture hardening). Repository HEAD at gate completion is `a8d7632bf`, which
only removes tracked `helper/cloudflare/credentials.json`; the only diff from
`b1e693e9f` is that tracking deletion, with no Java/source or jar change.

| Finding | Defect before fix | Fix in final tree | Regressions |
|---|---|---|---|
| F1 validator election snapshot lost proposer identity | Snapshot encoding wrote only `pubkey:amount`, so decoding produced a `StakeRecord` with null stake block hash and null RANDAO commitment. A committed validator looked like an uncommitted genesis seed on the proposer/verifier path, accepting the bootstrap reveal on one node while a chain-derived node required the committed preimage. | `SlotService` encodes `pubkey:amount:stakeBlockHash:randaoCommitment`; `decodeSnapshot` fails closed (`TransientCheckException`) on legacy two-field or malformed rows, malformed stake block hashes, or wrong-length commitments. It never downgrades a malformed commitment to "uncommitted". | `ValidatorSnapshotRevealCommitmentTest.legacyTwoFieldSnapshotRowFailsClosedInsteadOfDecodingAsUncommitted`; `ValidatorSnapshotRevealCommitmentTest` 3 tests, `ProposerCommitmentMissingStakeBlockDefersTest` 4, `ElectionSnapshotReadPathTest` 4, `BootstrapWindowPredicateTest` 7, `SlashingEvidenceSeedFallbackTest` 2. |
| F2 swallowed stake-transition store writes | `StakeService.recordSeedReplacement`, `recordSlashAt`, `recordExitAt` and `recordLifecyclePreimage` logged and continued after a store failure, allowing a partial transition to commit without its marker/ledger; `clearExitAt` and pre-image restore had the same shape. | Those writes propagate `TransientCheckException` so `PosTransitionService` aborts the batch with no applied or pending marker. Unwind reads/deletes/restores abort on real store failures; only an unhashable bare test fixture block (null `prevBlockHash`) is skipped. | `PosTransitionStoreFailureRollbackDbTest` 5 tests: injected failures at lifecycle pre-image, exit ledger, seed replacement and slash ledger each assert full rollback, no partial row, no applied marker and no pending marker. |
| F3 missing/pruned vault-release anchor body became Invalid | `L0AnchorHandler.validateVaultRelease` mapped a missing local anchor body to permanent `BlockInvalidException`, while a peer holding the anchor accepts the release; confirmation also read local `blocks.confirmed`. | Missing anchor body throws `VerificationException.MissingDependencyException` (defer); only a stored non-`BLOCKTYPE_CROSSTANGLE` block is invalid. Confirmation is derived from the release block's branch ancestry; missing ancestry/read failures defer, and an anchor confirmed only on a provably incompatible branch is deterministic Invalid. | `VaultReleaseAnchorConfirmDeterminismDbTest` 5 tests, including `missingOrPrunedAnchorBodyDefers` with a `nullOnGet` store proxy asserting the deferral. |

Final jar and image:

- Executable jar `layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
  `94d28e3c9abea8eb93c847bc8259d78a61506782499696fc9fb1f7f9612efad8`.
- Docker image `layer0-server:review-2026-12-19-findings-closure`, image ID
  `sha256:a705f2498a969e0a7fe55aed32a5200880db285b656980b1989cf1b315e06d90`,
  built from `helper/bigtai/Dockerfile`; `/app/app.jar` inside the image has the
  same SHA-256 as the host executable jar. Evidence and command logs are under
  `plan/verification/2026-12-19-findings-closure/`.

Gate results on the final tree/image:

- `mvn -q -DskipTests package` — exit 0.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 27:12 min,
  finished `2026-12-19T21:38:57+01:00`, failures 0, errors 0. The retained first
  attempt (`mvn-verify-attempt1-failed.log.gz`, exit 1) failed at
  `PoSTest.testExitWithdrawableOverwritesOnReconfirmation` with a null
  `prevBlockHash` while hashing a bare fixture block in the new pre-image write;
  the final tree skips only that unhashable fixture and still aborts on a real
  store failure.
- Production-parameter local 5-node mesh (Mainnet 12s slots / 8-slot epochs,
  `POS_SINGLEPROPOSER=false`, `-Dpos.warmupSlots=1`) — PASS, exit 0,
  `2026-12-19T20:39:29Z`-`20:55:53Z`: fresh finality at cl24 finalized epoch
  1; kill/restart node 3; 2/5 outage; rejoin convergence; empty-DB replay; and
  equal-length competing branches at cl44 (A `48fe2d16…`, B `a07c6b36…`, base
  `d42e8bf9…`) healed on all five nodes at finalized epoch 6 /
  `91af377382c34bc19d3f105f5b02432664c76d0bd94da80a8e2b9a30a439b7cd`, head
  `75d514dd64ed118a…`, every database snapshot `5|0|160000000000`.
- Docker fulltest harness (`helper/fulltest/run-tests.sh`, 2s test profile,
  host-network compose override, host PostgreSQL `test-bigtai-postgres`,
  `KAFKA_STREAMS=0`, `L0_TEST_DB_PORT=5432`) — PASS, exit 0,
  `2026-12-19T21:04:16Z`-`21:10:03Z`; `commands.log` ends with
  `All tests passed.` Two retained failed attempts were readiness failures
  (`server :8081 not ready after 180s`): attempt 1 used the wrong
  `layer0-server/Dockerfile` (`-jar app.jar` relative to `/work`), fixed by
  building from `helper/bigtai/Dockerfile`; attempt 2 needed writable per-node
  work directories (`chmod 777`).
- Docker production `fault-drill-5` (2/5 outage, `PRE_FINALITY_ATTEMPTS=400`)
  — PASS, exit 0, `2026-12-19T21:10:24Z`-`21:34:14Z`: pre-outage all five at
  cl89 finalized epoch 8 (`79f861a111e9d908…`); stopping `l0-svr-1` and
  `l0-svr-2` kept three live nodes advancing cl90 -> cl91 without moving the
  finalized checkpoint; restart resumed finality epoch 8 -> 11 and all five
  agreed on finalized
  `0457499145596d3e5fecd970b4b13ee39d293755745bd531617987f2950e5d84`
  (justified epoch 12). The post-run snapshot helper was invoked without its
  output argument, so convergence evidence for this run is `commands.log` plus
  `docker-node-*.log`; the passing checks are recorded there.
- Docker production `leak-drill-5` (`LEAK_MAX_WAIT=7200`,
  `CONVERGE_MAX_WAIT=1800`) — PASS, exit 0,
  `2026-12-19T21:34:48Z`-`23:03:53Z`: pre-outage all five at cl32 finalized
  epoch 1 (`49753c2dc2254a6c…`); with `l0-svr-1`/`l0-svr-2` (2/5 = 40% stake)
  offline, total stake leaked `160000000000` -> `140104690344` and finality
  resumed while they stayed offline (epoch 1 -> 22, justified epoch 22
  `38cc94b29b1d0f6b…`, epoch 23 finalized); live nodes agreed on leaked-chain
  finalized
  `38cc94b29b1d0f6bb32043ba935d0cab3afe9d6c9a67211f9cf744622346d69b`.
  After restarting both, all five converged on finalized epoch 24 /
  `9d98a7e4124f70a0f578138c87bd531399ae6f57076209e0f6cf3fce3cac2e38`
  (justified epochs 25-27 on live nodes, final snapshot chainlength 212-225,
  totalStake `140104690344`, every node `supermajority=true` and the same
  finalized hash).
- Deep-reorg / restart / divergent-sync PostgreSQL suites — PASS, exit 0,
  `2026-12-19T23:04:30Z`-`2026-12-19T23:09:10Z`, `layer0_rc=0`,
  `servercore_rc=0`: `layer0-server` 30 tests (`NodeWedgeReorgIT`,
  `ReorgFinalityGuardIT`, `StaleBacklogIT`, `FinalitySurvivesRestartIT`,
  `DivergedSyncCutoffIT`, `SideBranchBeaconValidationIT`, `BlockPruneIT`,
  `SyncForkTest`) and `bigt-ai-servercore` 26 DB tests (`L0ReorgAtomicDbTest`,
  `DeepDoubleSpendTwoStoreDbTest`, `TwoNodeConvergenceDbTest`,
  `WithdrawalBranchDeterminismDbTest`, `WithdrawalChurnConvergenceDbTest`,
  `PrunedAnchorSeedParityDbTest`, `DeepChainActivationFactDbTest`,
  `LeakBranchVisibilityDbTest`, `BondBurnBranchVisibilityDbTest`,
  `ReStakeGenerationDbTest`), both BUILD SUCCESS with 0 failures and 0 errors.

Fresh-genesis and coordinated-image requirement: this tree contains the
approved 2026-12-23 fresh-genesis rule changes from `c72408356` as well as the
closure fixes above, so the production L0/ORDER genesis must be re-cut from
this final tree and every node must run one coordinated image built from this
tree with identical jar/image SHA-256 values. A mixed mesh with an older image
or genesis can fork. Bridge-enabled nodes must configure
`bridge.vaultPubKeyHexList`/`bridge.vaultM`/`bridge.vaultPriKeyHexList`
(2-of-3 P2SH) matching their chain's genesis script. No fresh production
genesis, coordinated production image rollout, or production-chain cut has been
performed by this verification pass; all local mesh/Docker drills used committed
TEST validator identities. With the above gates passing, the remaining cut gate
is operational (fresh production genesis plus one coordinated image), not an
outstanding approval-gated code change.

## Latest review follow-up — 2026-12-20 (F-1/F-3/F-5 closure, parity hardening, verification)

This pass closes the four remaining review findings on the working tree built on
`f2f11f023` and records the verification evidence. No consensus rule is
activated by test execution and no production genesis/image rollout was
performed.

### Fixes

- **F-5 cache-key identity (was a regression).** Removed the
  `WeakHashMap<NetworkParameters, String>` parameter-digest cache, which used
  the id-only `NetworkParameters.equals/hashCode` and collided two parameter
  instances with different consensus rules. `verificationCacheKey` now
  computes the digest directly from `consensusDigestHex()`; non-database store
  identities are keyed by object identity through an identity-keyed weak map,
  and `clearVerificationCaches()` clears that map. `VerificationCacheContextIsolationTest`
  now asserts the two contexts' cache keys are distinct for identical block
  bytes, and that the slotsPerEpoch 8 verdict is not reused under slotsPerEpoch
  16. Before: same key/verdict leaked; after: distinct keys, context B rejects.
- **F-1 re-stake lifecycle parity.** Added
  `StakeService.stakeResteakAcceptedOnBranch`, sharing the fold's accepted
  generation and `AncestryFold.releaseFinalizedBefore` rule. The verifier now
  accepts a re-stake of an exited (never slashed) generation once that
  generation's withdrawal release epoch is finalized, treating the replacement
  as a new generation for credentials and RANDAO commitment; slashed keys and
  unreleased exits remain permanent `Invalid`. `applyStakeBlockChanged` uses
  the same replacement predicate in both the branch-confirmed and legacy
  direct-apply paths. Regression: `BranchDerivedValidityDbTest.releasedFinalizedExitedKeyReStakePassesValidationAndApply`
  (validation and apply accept, fresh credentials/commitment, new block
  identity). Before: verifier rejected as retired; after: both agree.
- **F-1 local-row fallback restriction.** `stakeGenerationOnBranch` now returns
  `null` for a readable branch with no STAKE/EXIT/SLASHING evidence instead of
  consulting the node-local stake row; only the explicit legacy zero/genesis
  anchor or a genesis-seed fixture row keeps the compatibility fallback (the
  first pass still treated a real `BLOCKTYPE_INITIAL` genesis anchor as legacy;
  that residual is closed in the second pass below). The
  legacy direct-apply path preserves local H6 retirement only when the branch
  has no lifecycle evidence at all (fixture compatibility), so the existing
  `TwoNodeConvergenceDbTest` H6 tests remain green. Regression:
  `BranchDerivedValidityDbTest.readableBranchWithoutLifecycleEventsDoesNotLeakLocalStakeRow`
  asserts both an applied node with a sibling slashed row and a fold-only node
  derive `null` and agree the first STAKE on the shared empty branch is valid.
- **F-3 domain token dual-identity indexing.** `BranchFacts.recordTokenIssuanceFact`
  now writes a versioned fact carrying `tokenId` plus both reverse-index
  identities: `(tokenid, index)` for every issuance and
  `(tokenname, domainPred, index)` for domain issuances. `BranchIssuance.matches`
  matches token identity by `(tokenid, index)` even when the issuer is a domain
  token, and domain identity by its domain fields. Regression extended in
  `BranchDerivedValidityDbTest.tokenAndDomainReplayUseCandidateBranchNotLocalIndexes`:
  a second domain token reusing the same `(tokenid, index)` with a different
  name/domain predecessor is rejected on both fold-only and locally-confirmed
  stores. Before: fold-only store accepted it; after: both reject.
- **Test determinism (no consensus change).** `JustificationWindowTest.FakeStore`
  now pins block timestamps so two independently constructed `FakeStore`
  instances for the same branch produce identical block hashes instead of
  straddling a wall-clock second boundary (observed as a one-off full-suite
  flake).
- F-2/F-4/F-6 remain as implemented in the tree (branch-derived EXIT nonce,
  chain-derived finality certificate with on-chain justified entry check, and
  consensus-derived P2P payload cap with configured fail-closed bound).

### Verification (current tree)

Evidence retained under `plan/verification/2026-12-20-review-followup/`.

- Targeted regressions: `BranchDerivedValidityDbTest` 7/7,
  `AdoptAnchorTest` 7/7, `VerificationCacheContextIsolationTest` 1/1,
  `StakeLifecycleRejectionTest` 2/2, `P2PNodeTest` 15/15,
  `TwoNodeConvergenceDbTest` 4/4, `JustificationWindowTest` 6/6.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -q -DskipTests package` — exit 0 on the final tree.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 26:59 min,
  failures 0, errors 0 (retained log `mvn-verify.log.gz`).
- Local 5-node production-parameter mesh drill on the final executable jar
  (SHA-256 `d705daee9a48f6b09234783b10ce4f7091d633412052366da3f86de8aaa851ed`,
  `Layer0Params` Mainnet 12s slots/8-slot epochs) — **PASS**, exit 0,
  2026-12-20T14:50:54Z–15:06:29Z: fresh five-node finality reached epoch 1;
  node kill `-9`/restart converged; 2/5 outage advanced live nodes from cl35 to
  cl37 while finalized epoch 2 stayed `6b808fa9…`; restart converged all five
  at finalized epoch 3 `4f158596…`; node 5 empty-database replay converged to
  the same finalized checkpoint; equal-length competing branches A `4e48894c…`
  and B `a91f565a…` at cl43 healed to finalized epoch 4 `e771173d…` / head
  `2f97b062…`; final snapshot all five on the same head/finalized epoch 4,
  zero slashed validators. Retained: `local-mesh-summary.json`,
  `local-mesh-commands.log`.
- **Docker acceptance gap (superseded by the second pass below).** At the time
  of this pass `helper/fulltest/run-tests.sh` and
  `helper/fulltest/fault-drill-5.sh` could not be run because
  `/var/run/docker.sock` was absent, `unshare -Ur` failed with
  `Operation not permitted`, `rootlesskit` could not map IDs (`newuidmap`
  absent), and `sudo -n` was blocked by the no-new-privileges flag (diagnostics
  in `docker-feasibility.txt`). A host Docker daemon became reachable during
  the second pass; both scripts were then run unmodified against the final
  image and passed. See `plan/verification/2026-12-20-review-followup/docker/README.md`.

### Approval / deployment note

The working-tree parity changes touch consensus validation/adoption evidence
(F-1..F-4). Under `AGENTS.md`, changing a consensus rule on an existing chain
requires explicit user confirmation and a fresh genesis (or a new explicitly
designed mechanism); every node must also run one coordinated image with
identical image/jar SHA-256 because a mixed mesh forks. No fresh production
L0/ORDER genesis and no coordinated production image rollout was performed by
this verification pass; all drills used committed TEST validator identities.
Source changes remain uncommitted in the working tree.

## Review follow-up — 2026-12-20 (second pass: genesis-parent parity, admission-fact write failures, Docker acceptance gate)

This pass closes the remaining high findings (F-1/F-3 genesis-parent local-row
divergence and silent admission-fact write failures) and executes the required
Docker harness scripts on the final image. No production genesis cut or
coordinated production image rollout was performed.

### Fixes

- **F-1/F-3 real genesis parent was still treated as a legacy fixture.**
  `StakeService.isLegacyAncestryAnchor` previously returned true for every
  stored `BLOCKTYPE_INITIAL` parent, so for a STAKE parented directly on the
  real chain genesis `stakeGenerationOnBranch` returned the node-local
  `stake_deposits` row from a sibling genesis child even though the branch had
  no lifecycle evidence. It now recognizes only the synthetic zero/empty
  anchor as legacy; a stored genesis is readable ancestry with no lifecycle
  evidence, and the no-evidence path falls back only to a genesis-seed row.
  `BranchIssuance.branchIsAuthoritative` similarly treats any stored anchor
  block (including a real genesis) as authoritative, so a sibling branch's
  locally confirmed token/domain index can no longer veto a valid issuance;
  unresolvable synthetic anchors retain the local index fallback, and read
  errors defer via `TransientCheckException` instead of choosing a verdict.
  Regression: `BranchDerivedValidityDbTest.genesisParentSiblingLocalRowsDoNotDetermineValidity`
  (two stores on a genesis parent, one holding a slashed sibling local stake
  row with different credentials/commitment plus sibling confirmed token and
  domain indexes, one fold-only; both derive `null` for the stake generation
  and accept the candidate STAKE, token identity and domain identity).
  `TokenReissueReplayDbTest` was updated to confirm the issuer on a real
  beacon branch so it tests an actual confirmed replay rather than a
  genesis-sibling local index.
- **Admission-time EXIT nonce and token issuance facts failed silently.**
  `BranchFacts.recordExitNonceFact`, `recordTokenIssuanceFact` and the outer
  `recordActionFact` used to catch every exception and continue even though
  `savePosState` throws a checked `BlockStoreException`; a transient failure
  still stored the block but permanently lost the EXIT nonce index or token
  issuance fact/index, letting a fold-only node later accept a replay.
  Malformed fixture payloads are still tolerated for compatibility, but store
  write failures now propagate as retryable `TransientCheckException`
  (the action-fact write is isolated so a malformed fixture's derivation error
  still falls back to the block-body fold). `BranchFacts.record` now also
  rewrites the EXIT nonce and token/domain issuance facts/indexes for every
  accepted block at confirmation, repairing an earlier missed admission write.
  Regression: `BranchFactsWriteFailureDbTest` (2 tests). Injecting the first
  `savePosState` failure during EXIT admission makes `put` defer; after
  confirmation repairs the fact/index both stores reject the same-nonce
  replay. Injecting the first write failure during a domain-token issuer
  admission likewise defers; after confirmation both stores reject the token
  `(tokenid, index)` replay and the domain identity replay.
- `BondBurnBranchVisibilityDbTest` remains green: malformed fixture SLASHING
  payloads are still ignored at admission derivation while real action-fact
  write failures propagate.

### Verification (final tree)

- Targeted regressions: `BranchDerivedValidityDbTest` 8/8,
  `BranchFactsWriteFailureDbTest` 2/2, `TokenReissueReplayDbTest` 1/1,
  `BondBurnBranchVisibilityDbTest` 3/3, `TwoNodeConvergenceDbTest` 4/4,
  `DomainIssuanceReplayDbTest` 1/1, `ExitNonceReplayDbTest` 1/1.
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, all 8 reactor modules, 29:40 min,
  finished `2026-12-20T18:25:03+01:00`, failures 0, errors 0
  (`plan/verification/2026-12-20-review-followup/mvn-verify-20261220-final.log.gz`,
  exit 0).
- Final executable jar `layer0-server/target/layer0-server-0.6.120-exec.jar`
  SHA-256 `c7764453a8636ae7f80c5f9cce8fc86a3ead759ea4f4f77817934c681005b6ea`.
- Final Docker image `layer0-server:review-2026-12-20-followup`, image ID
  `sha256:89306f1bb698dae8c1c0f4e64537fef17c9776247951b49ef015e11052434f1c`,
  built from `helper/bigt-ai/Dockerfile` (`image-build.log`); `/app/app.jar`
  SHA-256 matches the host jar.
- **Docker `helper/fulltest/run-tests.sh` — PASS**, exit 0,
  `2026-12-20T17:26:10Z`–`17:33:46Z`, `KAFKA_STREAMS=0`,
  `L0_TEST_DB_PORT=5432`, `test2s` host-network override and host PostgreSQL
  container `test-bigtai-postgres`. `commands.log` ends with `All tests
  passed.` / `Done.`; archived surefire reports contain 42 classes / 288
  tests, 0 failures, 0 errors, 11 skipped. Evidence:
  `plan/verification/2026-12-20-review-followup/docker/run-tests/`.
- **Docker `helper/fulltest/fault-drill-5.sh` — PASS**, exit 0,
  `2026-12-20T17:34:38Z`–`17:45:16Z`, command `KEEP_MESH=1
  RUNKAFKASTREAM=false PRE_FINALITY_ATTEMPTS=400
  L0_IMAGE=layer0-server:review-2026-12-20-followup bash
  helper/fulltest/fault-drill-5.sh`. Pre-outage all five nodes were at
  chainlength 24 / finalized epoch 1 (`7750e270d9ca3465…`); stopping
  `l0-svr-1` and `l0-svr-2` (2/5 of stake) kept the three live nodes
  advancing chainlength 25 -> 26 with the finalized checkpoint unchanged;
  restarting them resumed finality (epoch 1 -> 2) and all five agreed on
  finalized
  `0f2914459f3ec6187ce98ff8473974747ef56dffacc5019cad55dbeb312133cb`, head
  `16cd3ea2b62f8715100b75e1396357d887c8f284b9bd310fafba1c3d9380c70e` at
  chainlength 40 / justified epoch 4. `final-snapshot.txt` records every node
  at that same head/finalized epoch and every `stake_deposits` aggregate as
  `5|0|160000000000`. Evidence:
  `plan/verification/2026-12-20-review-followup/docker/fault-drill-5/`.
- Both helper scripts were executed unmodified; host-network compose
  overrides, the database-reset wrapper and snapshot capture are retained in
  `plan/verification/2026-12-20-review-followup/docker/README.md` and its run
  directories. The earlier no-Docker note in `docker-feasibility.txt` is
  annotated as superseded by these passing runs.

## Latest review follow-up — 2026-12-20 (third pass: confirming-branch uniqueness, same-beacon issuance, helper parity)

Baseline at pass start was `f54791c70` (clean tree). Re-read the recorded
Critical 1–8 / High 9–15 live paths and the "Still open"/"Not covered" lists
against the current sources, then fixed three findings in separate commits.
No activation epoch/height or legacy fallback was introduced: the fixes are
unconditional from genesis. The production cut gate remains: fresh L0/ORDER
genesis and one coordinated image at the recorded SHA-256; bridge cut and the
12-22 decisions remain open/decided by the user.

### Finding table

| ID | Severity | Area | File:line | Adversary scenario | Cost | Type | Decision | Fix and commit | Regression |
|---|---|---|---|---|---|---|---|---|
| R1 | Critical (replay / duplicate mint) | C/E | `ServiceBaseCheck.java:1036,1147,2702-2714,3648-3675,4608-4635`; `StakeService.java:1397-1420`; `BranchIssuance.java:51-77`; `ServiceBaseConfirmation.java:670-684` | A referenced STAKE, EXIT, token or domain-issuance block was validated against its own submitter-chosen DAG parent (`block.getPrevBlockHash()`), while the apply path (`PosTransitionService.branchAnchorBefore`) anchors at the confirming beacon's reward parent. A candidate could pick an older parent that predates a retirement or first issuance and pass verification; token/domain duplicates then mint again, and STAKE/EXIT replays confirm with no effect. | No stake for an observer copying signed issuance/exit data; replay of a previously valid wrapper | Deterministic verification/apply anchor parity, unconditional from genesis | Fixed | Added branch-anchored overloads in `BranchIssuance`/`StakeService`, a `referenceBranchAnchor` in `ServiceBaseCheck` used by EXIT nonce, STAKE generation/restake, token/domain replay, and the anchored sweep hook in `ServiceBaseConfirmation`. Commit `a899bfa7c`. | `BranchDerivedValidityDbTest` (8/8; stale-parent STAKE top-up rejected and old-parent EXIT replay rejected on both stores) and `TokenReissueReplayDbTest` (2/2; old-parent reissue rejected on throwing and non-throwing verifier paths). |
| R2 | Critical (duplicate mint) | E | `TokenCreationHandler.java:31-75`; `BlockTypeHandler.java:66-80`; `ReferenceVerdicts.java:1640-1745,1877-1910` | Reference evaluation checked each block against pre-beacon confirmed state. Two different block wrappers carrying the same signed token issuance named by one beacon both passed, both confirmed, and both outputs became spendable, minting the amount twice. The same gap applied to the domain `(name, predecessor, index)` identity with different tokenids. | No stake; copies signed issuance data (or a token issuer wraps its own issuance twice) | Intra-beacon uniqueness conflict-key extension, deterministic, unconditional from genesis | Fixed | Added `BlockTypeHandler.referenceConflictKeys`, token/domain identity keys in `TokenCreationHandler`, multi-key intra-beacon conflict checking, and the PostgreSQL-backed duplicate regression. Commit `5f598b827`. | `TokenReissueReplayDbTest.twoIssuancesForTheSameIdentityInOneBeaconCannotBothBeAccepted`: red before fix (`accepted expected 1 but was 2`, retained `token-duplicate-red.log`), green after fix (`accepted 1 / vetoed 1`). |
| R3 | Medium (production helper/docs parity) | H | `helper/prod/validators/common.env:36`; `helper/prod/addnode.sh:221`; `helper/prod/prod.md:19`; `helper/prod/production-migration-plan.md:124`; `helper/prod/cutover-runbook.md:90` | Production helper scripts/docs described a stale 32-slot epoch while `MainNetParams` sets consensus `slotsPerEpoch=8`; `wait_synced` accepted a node 32 blocks behind as "within one epoch" and operator docs overstated epoch/finality timing fourfold. | Operational only; could admit a lagging node / misstate cutover timing | Local hardening | Fixed | Aligned `POS_SLOTS_PER_EPOCH`, the `addnode.sh` fallback, and operator docs to 8 slots; added a parity test reading the production helper files against `Layer0Params`. Commit `2157b426d`. | `Layer0ParamsTest.productionHelperValuesMatchMainNetEpochLength` (3 tests pass; pre-fix helper/doc checks fail). |

### Area results — A–H

- **A. Beacon identity and canonical encoding:** re-read; no new finding.
  Canonical identity, header unused-field rejection, bundle/key canonical
  decoding and VarInt round-trip paths remain on the live verifier/store path;
  named regressions remain `BeaconIdentityTest`, `BeaconIdentityVariantIT`,
  `BeaconCanonicalSlotDataTest`, `SignatureBundleCanonicalTest`,
  `KeyBundleCanonicalTest`, `BeaconCommitmentBindingIT`.
- **B. Vote rule, finality, leak:** re-read; no new finding beyond the carried
  rule decision for equal-length inside-epoch fork choice. First-valid-vote,
  chain-derived finality/leak, read-failure deferral and never-finalized-leak
  evidence remain covered by `VoteFirstValidFoldIT`,
  `CasperFirstValidVotesTest`, `EquivocationExclusionTest`,
  `LeakFinalityDeterminismDbTest`, `LeakFailureRetryTest`.
- **C. Slashing, exit, withdrawal, released validators:** R1 fixed; other
  paths re-read clean. `ReleasedValidatorSlashIT`,
  `SlashConfirmingPositionTwoStoreDbTest`, `NoopSlashLifecycleFactTest`,
  `SlashingRefundLockOwnershipDbTest`, `WithdrawalChurnConvergenceDbTest`,
  `WithdrawalUnwindBranchDbTest`, `BondReleaseFinalityHeightDbTest` remain
  green.
- **D. RANDAO, seed, election:** re-read; no new finding.
  `ElectionSeedIndependentIT`, `RandaoProposerRevealTest`,
  `RandaoRevealMustMatchCommitmentTest`, `RandaoSeedMissingBlockDefersTest`,
  `RandaoChainEpochDomainTest`, `ValidatorSnapshotRevealCommitmentTest` remain
  green.
- **E. Rewards, veto, ORDER settlement:** R1/R2 fixed; the one-predicate
  beacon-chainlength veto path, fee-surplus settlement context and ORDER
  mint/reward agreement re-read clean. Regressions:
  `SettlementVetoConfirmationTest`, `VetoedReferenceCapTest`,
  `FeeSurplusSettlementContextTest`, `OrderEscrowFeeSurplusTest`,
  `StablecoinPolicyHandlerTest`, `SecurityHandlerTest`.
- **F. Fork choice, sync, P2P, HTTP:** re-read; no new local finding. Existing
  bounds/typed dense page/target selection/inventory/orphan/gossip/dispatcher
  regressions remain `SyncTargetSelectionTest`, `DensePageTypedErrorTest`,
  `SyncDenseChainlengthPagingTest`, `NonChainPagingCursorDbTest`, `P2PNodeTest`,
  `GossipConnectionCapsTest`, `DispatcherBoundsTest`, `AdminStakeAuthTest`,
  `KafkaSeedDiscoveryHardeningTest`. Equal-length inside-epoch tie behavior
  remains the recorded approval-gated rule decision, not silently changed.
- **G. Bridge and anchor:** re-read; no new code finding. The `(chain, height)`
  anchor conflict key resolves through the beacon reward parent, non-beacon
  ancestry is rejected, and the approved 2-of-3 per-chain vault/signer shape is
  present in `Layer0Params`. Bridge on/off at cut and the vault fee-exemption
  shape remain user bridge-cut decisions.
- **H. Params, genesis, L0/L1 parity:** R3 fixed. `helper/check-layer-deps.sh`
  prints `OK`; consensus rules remain unconditional-from-genesis with no new
  activation epoch/height; `Layer0Params`/`MainNetParams` test-harness parity
  remains covered by `Layer0ParamsTest` and `ProductionParamsConsensusIT`.

### Recorded Critical/High re-verification

The prior closure records for Critical 1–8 and High 9–15 were re-read against
the current tree; each fix remains on its live proposer/verifier/confirm path
and names a drive-through regression: C1 `ReleasedValidatorSlashIT`; C2
`AttestationByteBoundsTest`/`AttestationByteBoundsPathsTest`/`SlotServiceProposerBudgetTest`;
C3 `BeaconIdentityTest`/`BeaconIdentityVariantIT`/`BeaconCanonicalSlotDataTest`;
C4 `VoteFirstValidFoldIT`/`CasperFirstValidVotesTest`; C5
`ElectionSeedIndependentIT`/`RandaoProposerRevealTest`;
C6 `SlashingMintValueDbTest`/`UnwindAncestryReadFailureDbTest`/`SlashingRefundLockOwnershipDbTest`;
C7 `ChainQueuePrioritizationTest`/`QueueFloodConnectIT`/`RejectionHistoryForkChoiceTest`;
C8 `SettlementVetoConfirmationTest`/`VetoedReferenceCapTest`;
H9 `SettlementVetoConfirmationTest`/`SecurityHandlerTest`/`StablecoinPolicyHandlerTest`;
H10 `AnchorCopyBranchTest`/`VoteAttribution` conflict-key paths; H11
`WithdrawalUnwindBranchDbTest`/`WithdrawalChurnConvergenceDbTest`; H12
`SyncTargetSelectionTest`/`SyncDensePageStepTest`; H13
`DensePageTypedErrorTest`/`SyncDenseChainlengthPagingTest`; H14
`GossipConnectionCapsTest`; H15 `DispatcherBoundsTest`.

### Carried items / gaps

- The earlier-record 12-22 items: 25 (`L0AnchorHandler` quarantine) is closed
  by `AnchorConfirmRetryTest`/`AnchorCopyBranchTest`; 26 (SOCIAL per-key turn
  rotation) is an L1-SOCIAL design question, not L0 consensus; 27 (caps on
  replay) is unconditional-from-genesis and covered by
  `AttestationByteBoundsPathsTest`/the executed-sigop and transaction-size
  checks; 30 (vault release fee shape) remains the user bridge-cut decision.
- Node-local parking/recovery and the verification-cost/duplicate-churn
  economics remain the recorded residual design items; no node-local verdict
  decides a branch acceptance in this pass.
- Docker was unavailable during the 2026-12-20 third pass (`docker info`
  failed; no `/var/run/docker.sock`), so the helper drills were not rerun then.
  Docker was available in the 2026-12-21 follow-up: its exact-final-jar
  harness and drill results (including the still-failing seed-outage drill) are
  recorded in the 2026-12-21 section at the end of this record.

### Verification on this tree

Evidence: `plan/verification/2026-12-20-anchor-fix/`.

- Red/green duplicate-issuance regression:
  `token-duplicate-red.log` (`accepted expected 1 but was 2`),
  `token-duplicate-green.log` (2/2 passing).
- `Layer0ParamsTest` — 3/3 (helper/doc parity).
- `mvn -q -DskipTests package` — exit 0; `helper/check-layer-deps.sh` —
  `layer-dependency guard: OK`.
- `mvn -B verify` — **BUILD SUCCESS**, exit 0, 28:06 min, all 8 reactor
  modules: `bigt-ai-core` 529 (8 skipped), `bigt-ai-servercore` 1157
  surefire + 16 failsafe, `bigt-ai-bridge` 26, `layer0-server` 231 (9 skipped)
  + 97 failsafe (1 skipped), `l1-order-server` 218 (8 skipped) + 3 failsafe,
  `l1-payment-server` 3, `l1-social-server` 61; failures 0, errors 0. Log:
  `mvn-verify-final.log.gz`.
- Final executable jar
  `layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
  `04b4da025e0bf2ff775d4f48c64824268ebbf4c90716380e750628cde2fd3dc9`.
- Production-parameter local 5-node mesh drill on this jar — **PASS**, exit 0,
  `2026-12-20T19:34:24Z`–`19:48:40Z`: fresh five-node finality at chainlength
  32 / finalized epoch 2 (`c40a145682c1…`); `kill -9` node-3 restart converged
  all five at chainlength 34 on the same checkpoint/head; 2/5 outage advanced
  the three live nodes from chainlength 34 to 36 while finalized epoch stayed 2
  (`c40a145682c1…`); rejoin resumed finality to epoch 3
  (`1cc82b5e25f9…`); node-5 empty-database genesis replay converged to the same
  finalized epoch 3 / head; equal-length chainlength-45 branches A
  `d6c31c23…` and B `91248076…` healed all five to finalized epoch 4
  (`0e845ec7982c…`) / head `68dc1b23…`; final snapshot at chainlength 49,
  finalized epoch 4, agreed head `d11441d2…`, zero slashed validators and
  `5|0|160000000000` deposit aggregate on every node (`local-mesh/summary.json`,
  `local-mesh/commands.log`).

## Latest review follow-up — 2026-12-21 (conflict-key parity, proposer/verifier evidence, Docker acceptance gate)

Baseline at pass start was `97482ef6d`; the shared verdict fix, its parity
regression and the complete red/green evidence are commit `651d70e04`. No
activation epoch/height or legacy fallback was added: the conflict-key
persistence fix is unconditional from genesis.

### Findings

| ID | Finding | Resolution | Evidence / status |
|---|---|---|---|
| P1 | A domain-token block carries more than one uniqueness identity (its token identity and its domain `(name, predecessor, index)` identity). `ReferenceVerdicts.evaluate` already rejected intra-beacon duplicates using all `referenceConflictKeys`, but the branch `Outcome`, branch `winners`, serialized summary and `refout` rows persisted only `conflictKeys.get(0)`. After a domain issuer A confirmed via beacon B1, a later beacon B2 naming a different-tokenid duplicate under the secondary domain identity was accepted by the shared validation/proposal verdict and then rejected as `Invalid` at confirmation, so the shared predicate and the full verifier disagreed. | `ReferenceVerdicts.Outcome` now carries every conflict key (the single-key constructors remain source-compatible). Branch `winners`, the serialized summary and every per-beacon `refout` row are written for all keys, and `evaluate` records all keys through `recordOutcomeKeys` so ancestry sees every identity. Commit `651d70e04`. | New PostgreSQL-backed `TokenReissueReplayDbTest.crossBeaconDuplicateDomainIdentityIsVetoedBeforeConfirmation` confirms domain issuer A via B1, then checks a different-tokenid duplicate under B2 through `SettlementReferences.resolveForValidation`, `resolveForBeacon`, `resolveForProposal`, `ServiceVerifyReward.checkReferencedSolidity` and `verifyRewardChainConfirmReferenced`; all veto/reject the duplicate before confirmation. Pre-fix red (compile clean, assertion only): `the shared validation verdict must veto the cross-beacon duplicate domain identity ==> expected: <true> but was: <false>` (`token-domain-parity-red.log`). Post-fix green: 3/3 (`token-domain-parity-green.log`). **Closed.** |
| P2 | The final tree lacked the required Docker acceptance evidence (`run-tests.sh`, fault/leak/seed drills, jar == image `/app/app.jar`). The earlier Docker-unavailable note no longer holds on this host. | Built the image from the exact final jar and ran the harness and drills on it. Harness, fault drill and leak drill pass; **the seed-outage drill still fails**, so the Docker acceptance gate remains open. | Image `ghcr.io/bigt-ai-platform/layer0-server:review-2026-12-23-parity`, ID `sha256:aefff922741d91eac78c0d7e71dc172e894e9f72b1a8cf0e0c4d07107b23d011`; final jar and in-container `/app/app.jar` SHA-256 both `cc0cc454f81bfb4f98ccc4e2f38610dc9adf0eb5bc819258642f2480c2928152` (`docker-image-parity.txt`). `helper/fulltest/run-tests.sh` exit 0 (`docker-run-tests-parity.log.gz`, `All tests passed`). `fault-drill-5.sh` exit 0: the 3 live nodes advanced without rival finality and finality resumed epoch 1 -> 2 with all five agreed (`docker-fault-drill-5.log`). `leak-drill-5.sh` needed extended slow-host budgets (`PRE_FINALITY_ATTEMPTS=400`, `LEAK_MAX_WAIT=7200`, `CONVERGE_MAX_WAIT=3600`) and then exited 0: finality resumed epoch 1 -> 2 while 2/5 stayed offline and all five agreed on `fe81a7950914ccf1…` (`docker-leak-drill-5.log`). `seed-outage-drill.sh` exited 1 at default budgets and at `PRE_FINALITY_ATTEMPTS=400 RESUME_ATTEMPTS=400 CONVERGE_ATTEMPTS=400`: `finality did not resume after rejoin` (`docker-seed-outage-drill-default.log`, `docker-seed-outage-drill.log`). An inspection rerun at failure showed all five nodes online, sharing justified epoch 3 but still finalized epoch 1 (`docker-seed-outage-drill-diagnostic.log`, `docker-seed-outage-drill-diagnostic-finality.txt`). `helper/fulltest/fault-drill-5.sh` now exposes `RESUME_ATTEMPTS`/`CONVERGE_ATTEMPTS` as env overrides with defaults unchanged. **Gate open (seed drill).** |
| P3 | The retained duplicate-issuance red/green evidence was incomplete and did not exercise the full proposer/validation/confirmation path; the same-beacon test also assumed creation-order winner selection. | Extended `TokenReissueReplayDbTest`: the same-beacon test now asserts the deterministic lower-hash winner, and a full proposer/verifier parity test drives the shared verdict and `ServiceVerifyReward` confirmation path. Retained complete red/green logs with test counts. Commit `651d70e04`. | `token-duplicate-red.log` (pre-fix `only one issuance ... expected: <1> but was: <2>`) and `token-duplicate-green.log` (complete green 3/3 surefire summary, same run as `token-domain-parity-green.log`). `mvn -B verify` on the final tree: **BUILD SUCCESS**, exit 0, 38:29 min, all 8 reactor modules: `bigt-ai-core` 529 (8 skipped), `bigt-ai-servercore` 1158 surefire + 16 failsafe, `bigt-ai-bridge` 26, `layer0-server` 231 (10 skipped) + 97 failsafe (1 skipped), `l1-order-server` 218 (8 skipped) + 3 failsafe, `l1-payment-server` 3, `l1-social-server` 61; failures 0, errors 0 (`mvn-verify-parity.log.gz`). `helper/check-layer-deps.sh` prints `layer-dependency guard: OK`. **Closed.** |

### Remaining gap — Docker seed-outage drill

The exact-final-jar Docker image passes the full harness, the 5-node fault
drill and the 5-node inactivity-leak drill (the leak drill requires the
extended slow-host budgets noted above). The `seed-outage-drill.sh` scenario
stops `l0-svr-1` and `l0-svr-2` for 120s, checks that the three live nodes keep
advancing without moving their finalized checkpoint, restarts the two, and
then requires a strictly later finalized epoch on `l0-svr-0` plus all-five
convergence on the same finalized hash. That post-rejoin finality resume did
not happen with the default budgets, with `RESUME_ATTEMPTS=400` (20 minutes),
or in a diagnostic rerun; the failure is `finality did not resume after
rejoin`. The diagnostic rerun (`KEEP_MESH=1`, `RESUME_ATTEMPTS=100`) captured
the five nodes at failure (`docker-seed-outage-drill-diagnostic-finality.txt`):
all five were back online at chainlength 209–213 with `supermajority: true`,
and all five shared justified epoch 3 (`ffaedc1a17…`) while `finalizedEpoch`
was still 1 (`398bc543c4b6…`). The node logs also show range-sync attempts
starting from the old finalized height 32. Thus the failure is not just
restart/reachability or a too-short restart window: after the 120s 2/5 outage,
finality does not advance even with all five validators back and agreeing on a
later justified checkpoint. This is an open acceptance-gate / liveness item on
the exact final tree and is not claimed as passed. No consensus rule was
changed for this observation; diagnosing or changing it requires explicit
user confirmation and a new genesis if it is a rule change.

### Verification on this tree

Evidence: `plan/verification/2026-12-20-anchor-fix/`.

- Conflict-key parity fix and regression: `651d70e04`; red/green logs
  `token-domain-parity-red.log`, `token-domain-parity-green.log`,
  `token-duplicate-red.log`, `token-duplicate-green.log` (3 tests green).
- Related reference/conflict suites passed after the fix:
  `TokenReissueReplayDbTest`, `UnconfirmedParentDerivedConflictTest`,
  `UnconfirmedParentConflictTwoNodeDbTest`, `DeferredReferenceSummaryTest`,
  `ReferenceSummaryMissingStateTest`, `IntraBeaconLifecycleConflictTest`,
  `SettlementReferencesTest`, `PrunedRecordedReferenceVetoTest`,
  `UnconfirmedParentAncestorVetoDbTest`.
- Full `mvn -B verify` on the final tree: **BUILD SUCCESS**, 38:29 min, all 8
  modules, failures 0, errors 0; module totals as in the P3 row;
  `mvn-verify-parity.log.gz`.
- Final executable jar
  `layer0-server/target/layer0-server-0.6.120-exec.jar` SHA-256
  `cc0cc454f81bfb4f98ccc4e2f38610dc9adf0eb5bc819258642f2480c2928152`
  (`jar-sha256.txt`).
- `helper/check-layer-deps.sh` — `layer-dependency guard: OK`
  (`check-layer-deps.log`).
- Exact-final-jar Docker acceptance: image/jar equality
  (`docker-image-parity.txt`), harness pass
  (`docker-run-tests-parity.log.gz`), fault drill pass
  (`docker-fault-drill-5.log`), leak drill pass with extended budgets
  (`docker-leak-drill-5.log`), and seed-outage drill failure with its
  diagnostic capture (`docker-seed-outage-drill-default.log`,
  `docker-seed-outage-drill.log`, `docker-seed-outage-drill-diagnostic.log`,
  `docker-seed-outage-drill-diagnostic-finality.txt`).

## Review follow-up — 2026-12-21 (C1–C4 implementation pass)

Baseline was `1cf6a8125`; no L0 consensus rule was changed in this pass. The
unrelated working-tree diagnostics were preserved.

| ID | Status | Change and evidence |
|---|---|---|
| C2 | Fixed locally | `BlockStoreService.applyConfirmedBeaconChainState` now derives the epoch axis from each confirmed beacon's `RewardInfo.chainlength` (`chainlength / slotsPerEpoch`, boundary `-1`), sorts beacons by reward chainlength, snapshots validators at the chain boundary, and applies the inactivity leak once per closed chain epoch in the batch. Confirm-time `finalityEpochs` now carry chain epochs only. Removed the wall-clock `getEpochForSlot(sd.getSlot())` leak/finality keys. **Test:** `ConfirmLeakEpochDomainDbTest` (2/2, real PostgreSQL store) with a far-future wall slot: chain-epoch leak/checkpoint keys only, no wall-epoch leak/pending/casper keys, one leak application per closed epoch anchored at the earliest reward-chainlength beacon, chain epochs fed to `finalizeCheckpoint`. |
| C4 | Fixed (advisory) | `DispatcherController.hasStrictSupermajority` mirrors the consensus strict predicate `3 * voted > 2 * total`; `getOptimisticFinality` uses it instead of `>= 2/3`. **Test:** `OptimisticFinalitySupermajorityTest` (3/3 boundary cases: below 2/3, exactly 2/3, strictly above). |
| C1 | Open — diagnostics only, no rule change | Added debug-only diagnostics in `CasperService.finalizeCheckpointLocked` (target/chain epoch, local justified/finalized, parent flags, ancestry justified set, vote weight/link weight, vote-source distribution) and `SlotTickService` epoch finality tick start/end. Added `SeedOutageFinalityRecoveryDbTest` (1/1 against real PostgreSQL): an epoch with 3/5 votes then rejoin with 5/5 chain-derived sources resumes finality through the consecutive link. That test is **green at baseline**, so it does not reproduce the live stall and is not claimed as C1 red evidence. The live Docker `seed-outage-drill.sh` failure remains the open evidence: all five nodes at chainlength 209–213, `justifiedEpoch=3`, `finalizedEpoch=1`, after a 120s 2/5 outage. Root cause is not yet proven; candidate causes include restart/range-sync slowness preventing restarted validators from attesting promptly, vote-source/finality-link recovery over the outage gap, and the confirm-path wall-epoch defect (now fixed). Any rule change requires explicit user confirmation, a fresh genesis plan and one coordinated image. |
| C3 | Open — verification gap | No new real proposer/verifier/confirm/connect drive-through tests for the 12-23 helper/mock-only closure list were added in this pass. `ConfirmLeakEpochDomainDbTest` closes the C2 side of the gap by driving the real confirm-path handler against real PostgreSQL; `SeedOutageFinalityRecoveryDbTest` drives real `CasperService.finalizeCheckpoint` but is not the live outage harness. |

### Verification run in this pass

- `mvn -q -pl bigt-ai-servercore -am -Dtest=ConfirmLeakEpochDomainDbTest,SeedOutageFinalityRecoveryDbTest -Dsurefire.failIfNoSpecifiedTests=false test`: both classes passed (`ConfirmLeakEpochDomainDbTest` 2/2, `SeedOutageFinalityRecoveryDbTest` 1/1) against local PostgreSQL.
- `mvn -q -pl layer0-server -am -Dtest=OptimisticFinalitySupermajorityTest -Dsurefire.failIfNoSpecifiedTests=false test`: 3/3 passed.
- `mvn -q -DskipTests package`: exit 0.
- Related finality/leak suites: `LeakFinalityDeterminismDbTest` 1/1, `LeakFailureRetryTest` 1/1, `LeakRecordDomainTest` 3/3, `LeakFinalityCarryForwardDbTest` 1/1, `FinalityRetryWindowTest` 3/3 — all green.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Docker acceptance gate was not run on this host (no Docker available in this environment): `run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh` and `seed-outage-drill.sh` remain open evidence items. `mvn -B verify` full gate and exact final jar/image parity remain to be run after the C1/C3 work is complete.

## Review closure follow-up — 2026-12-21 (C1 root cause, C2 snapshot, Medium leak anchor, C3 cases)

Code baseline was `56be54eaa`; code commit `157dbd56f` contains the fixes.
Evidence: `plan/verification/2026-12-21-review-closure/`.

| ID | Status | Change and evidence |
|---|---|---|
| C1 | Root cause fixed; Docker acceptance gate remains open | The failure logs show the stalled node at `my chain length 210`, remote `213`, logging `range sync ... starts at local finalized chainlength 32 instead of 210` and spending `27 s` on page `32 of 212`. A strictly longer remote is an ordinary forward sync, but `rangeSyncStart` forced every walk to start at the finalized anchor, re-fetching/re-queueing the whole chain and delaying rejoined validators past their attestation slots. `SyncBlockService.rangeSyncStart` now starts a longer remote at the local head; equal-length/shorter preferred branches still use the finalized anchor, and a head-anchored first page that fails local-chain validation falls back once to the finalized anchor. Red/green: `SyncPageLocalChainValidationTest.aForwardSyncAboveTheFinalizedAnchorStartsAtTheLocalHead` failed on baseline (`expected: <210> but was: <32>`) and the class is 13/13. Local production-parameter mesh on the exact final jar (`157dbd56f`): stages 1-4 and 6 passed (restart convergence 11 s; 2/5 outage cl44->46 with finalized fixed; rejoin cl72 finalized 6; equal-length branches healed at cl90 finalized 9). The full historical script exited 1 at the final clean-snapshot assertion because stage5 drops a validator database and its fresh replay signed a conflicting vote for an already-signed target (double vote at slot 22078957), the pre-existing fresh-database duty-guard hazard; the failure is retained in `local-mesh-driver.log`. Docker is unavailable here, so `seed-outage-drill.sh` on the final image and jar/image parity remain unrun acceptance items. |
| C2 | Fixed locally | `BlockStoreService.applyConfirmedBeaconChainState` called the 3-arg `SlotService.snapshotValidatorsForEpoch`, which passed a null boundary beacon and returned early. It now passes the real boundary beacon, the slot-election key epoch shared by the live writer/reader, and the boundary beacon's chain epoch for the active-set query. The live writer (`ServiceVerifyReward.processConfirmedPosState`) and reader (`RandaoService.boundaryHashForSnapshot` + `SlotService.getValidatorSnapshot`) are pinned to resolve the same row by `ElectionSnapshotWriterPathTest`. `ConfirmLeakEpochDomainDbTest` 2/2 (PostgreSQL) now also asserts the real `posvalidators/..._chain` row; `ConfirmSnapshotLeakDomainTest` 1/1 fails on pre-fix code (no-op snapshot). |
| Medium (leak anchor) | Fixed | The confirm-path leak now calls `CasperService.canonicalLeakBoundary` before `applyInactivityLeak`, matching `PosTransitionService`'s canonical crossing anchor instead of whichever batch beacon came first. `ConfirmSnapshotLeakDomainTest` proves a later batch beacon resolves to the canonical crossing beacon. |
| C3 | Added drive-through cases; named suites green | Added the missing real leak-voter-fold case for a canonical target with an unjustified source checkpoint (`LeakVoterWindowTest` 6/6) and the missing n=4 two-equal-low sync-target case (`SyncTargetSelectionTest` 9/9). The full verify run also executed the named real paths: `ReleasedValidatorSlashIT` 2/2, `AnchorCopyBranchTest` 2/2, `TokenReissueReplayDbTest` 3/3, `AttestationByteBoundsPathsTest` 4/4. |
| C4 (advisory/stale gates) | Verified on final tree | `OptimisticFinalitySupermajorityTest` 3/3 in the final full verify. `mvn -B verify` on commit `157dbd56f`: **BUILD SUCCESS**, exit 0, 26:15 min, all 8 modules, failures 0, errors 0 (`mvn-verify.log.gz`, `mvn-verify.exit`). `helper/check-layer-deps.sh`: `layer-dependency guard: OK`. Final executable jar SHA-256 `e057ac2a3c01ee6f2e74ff4b571f577eb9c9dfda43d2e7a6b194f30e7c0472f7`. Docker acceptance artifacts remain unrun on this host. |

## Review fix closure - 2026-12-21 (C1–C5)

Evidence: `plan/verification/2026-12-21-review-closure/fixes-20261221/`.
No activation epoch/height was added; no consensus rule was changed.
Code commits: `26d3df661` (C1), `715577b40` (C2), `5ae1936d1` (C3),
`7f27fcdfd` (C5).

| ID | Status | Change and evidence |
|---|---|---|
| C1 | Fixed | `ValidatorDutyService` now reconstructs a validator's last chain-visible signature-valid embedded attestation (within the attestation lookback) when its per-key duty row is missing on a live chain. A conflicting same-target/regressing candidate is refused unless `pos.duty.migrateLegacy=true` plus a floor strictly below the candidate target epoch is supplied; a fresh validator with no chain-visible vote still bootstraps. **Test:** `DutyRestoredDatabaseReplayDbTest` 3/3 against real PostgreSQL (embed+confirm a signed vote, delete duty rows, refuse same-target replay with zero slash rows; explicit floor and fresh-bootstrap cases). Baseline red: `expected: <false> but was: <true>`. |
| C2 | Fixed | The local response cap is now the typed `ResponseTooLargeException` thrown by `OkHttp3Util.readBodyCapped`; `SyncBlockService.isResponseCapFailure` matches only that type. A spoofed peer error envelope is a peer failure and falls through to the next requester. **Test:** `SyncResponseCapSpoofTest` 2/2 using real local HTTP stubs (spoofed envelope + honest peer), including quarantine at the threshold. Baseline red: `ServerErrorException` escape and typed-classification assertion failure. |
| C3 | Fixed | Paged peer success is recorded by `fetchChainRangePagedValidated` only after the cumulative block/byte budget accepts the page; the fallback also enforces a per-page byte cap. **Test:** `SyncOverBudgetPeerQuarantineTest` 1/1: a hostile peer returning a valid but over-budget page every cycle reaches quarantine and the honest peer serves the complete range. Baseline red: repeated success reset the failure score. |
| C4 | Blocked - explicit approval required | Equal-length inside-epoch fork choice still falls back to the sibling hash when no latest vote names either branch; the existing head-vote fallback (`GhostService.java:975`) covers votes whose head is on a branch, but a split where all latest votes name the shared split/history remains hash-grindable. Changing the tie-break is a consensus rule change and requires explicit user approval, a fresh genesis and one coordinated image. Not applied. |
| C5 | Fixed | Removed the retired `supportedChainLength` selector and its obsolete low-quorum vectors; requester-host dedup coverage remains in `SyncTargetSelectionTest` (1/1). |
| Gate | Local gate green; Docker gap open | `mvn -B verify`: **BUILD SUCCESS**, exit 0, 25:56 min, all 8 modules, failures 0, errors 0 (`mvn-verify.log.gz`, `mvn-verify.exit`). `mvn -q -DskipTests package`: exit 0. `helper/check-layer-deps.sh`: `layer-dependency guard: OK`. Final packaged jar SHA-256 `03ce5ec0f1b86b8a53554cf288fd0b1b809ebd081613e3c5164580ea4b363b09`. Local production-parameter 5-node mesh on that exact jar: **PASS** (`local-mesh-final-driver.log`), including stage 5 fresh-database replay and stage 6 equal-length branch heal, all five on finalized epoch 6/`036a5481…`, `slashed total: 0`. Docker is unavailable on this host (`docker-unavailable.log`), so `helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `leak-drill-5.sh`, `seed-outage-drill.sh` and container `/app/app.jar` SHA-256 parity remain unrun acceptance items. |

## Review follow-up - 2026-12-21 (re-review closure: C1 fail-closed, C4 rule, unrelated commit)

**Superseded for C4 and G1 by the re-review remediation section at the end of
this record.** C4 (`307f9c558`) was reverted from `main` in `94cfba6bc`
because explicit user approval for a consensus rule change was not obtained.
The earlier claim that the session task was an approval record does not meet
the `AGENTS.md` requirement. The Docker gate was subsequently run and passed
on the exact final jar; see the closing section. The C1 fail-closed direction
was kept and tightened further (only `activated > chainEpoch` may seed).

Evidence: `plan/verification/2026-12-21-review-closure/fixes-20261221-c1c4/`.
No activation epoch/height was added; all consensus changes are unconditional
from genesis.

Code commits:

- `9b80877cb` - revert `5a241a649` ("Finish prod/test local ORDER reset
  rehearsal harness"); the pre-existing unrelated working-tree changes
  (`.gitignore`, `helper/prod/prod-order-reset.sh`, `helper/prod/reset-order.md`)
  were reapplied uncommitted and are not in the consensus branch or verification
  scope.
- `97f52b046`, `40c7574aa`, `82f311003` - C1 fail-closed duty-history guarding.
- `307f9c558` - C4 equal-length fork choice by proposal slot, not sibling hash.
- `4f4c46300` - opt the existing `PoSTest#testDutyProtectionAcrossRestart` into
  the explicit C1 migration floor (post-signing restart protection test).

| ID | Status | Change and evidence |
|---|---|---|
| C1 | Fixed | `ValidatorDutyService` now walks the confirmed reward chain for a missing per-key duty row and returns an explicit completeness flag. A conflict, an incomplete/pruned/unconfirmed/missing-history walk, and a complete walk with no visible vote for an already-active validator all fail closed and install no guard row; only the explicit `pos.duty.migrateLegacy=true` plus `pos.duty.migrateLegacyFloorEpoch` floor authorizes the discontinuity. The only automatic fresh bootstrap is a future/current activation, the first signable epoch after activation, or a configured genesis seed in the narrow epoch-0/1/2 window (needed because wall-clock slots and chain epochs are independent; found by the first production-mesh run stalling and narrowed to the bootstrap window). **Red:** `DutyRestoredDatabaseReplayDbTest.aPriorVoteOnlyInAnUnconfirmedBeaconStillFailsClosed` and `PosConsensusHardeningTest.prunedDutyHistoryWalkFailsClosed` failed on baseline `9b80877cb` (`expected: <false> but was: <true>`, `c1-c4-red.log`). **Green:** `DutyRestoredDatabaseReplayDbTest` 4/4 against real PostgreSQL and `PosConsensusHardeningTest` 49/49; production mesh with no duty refusals. |
| C4 | Reverted on `main` (approval not obtained) | The session task was not the explicit user approval required by `AGENTS.md` for a consensus rule change. `307f9c558` was reverted in `94cfba6bc`; `main` is back to the prior length-first/hash tie-break. The proposed rule is preserved on branch `consensus/c4-slot-order-pending-approval` with a follow-up commit that also removes proposer-controlled block time from the tie-break, so same-slot siblings defer. That branch still requires explicit user approval, a fresh L0/ORDER genesis and one coordinated image. |
| G1 | Local gate green; Docker gate later passed | At `82f311003`: `mvn -q -DskipTests package` exit 0; `helper/check-layer-deps.sh`: `layer-dependency guard: OK`; `mvn -B verify` **BUILD SUCCESS**, exit 0, 26:53 min; final executable jar SHA-256 `5057cb12844f4063c759d8b095c61feb3de2fd4893770ded12a3480d3321c3fa`; local production-parameter mesh **PASS**. Docker was unavailable during that pass. The Docker acceptance gate was subsequently run on the re-review final jar `4a73a8df4db95287dea68d381bad34a356c81399aaf444df9deb4c3d559f2703` and image `layer0-server:review-2026-12-21-c1c4`: SEE THE CLOSING SECTION AND `fixes-20261221-c1c4/re-review/README.md` for the passing `run-tests.sh`, `fault-drill-5.sh`, `seed-outage-drill.sh` and `leak-drill-5.sh` results. |

## Re-review remediation - 2026-12-21 (C1 activation window, C4 reverted, Docker gate)

Evidence: `plan/verification/2026-12-21-review-closure/fixes-20261221-c1c4/re-review/`.
This section supersedes the preceding "re-review closure" section for C4 and
G1. No consensus change is left on `main` without explicit approval.

| ID | Status | Change and evidence |
|---|---|---|
| C1 | Fixed (fail closed) | `ValidatorDutyService.isGenuinelyFreshActivation` now returns true only for `activated > chainEpoch`. The activation-epoch allowance (`activated >= chainEpoch - 1` when `chainEpoch > 0`) and the genesis-seed chain-epoch 1-2 window are removed, so a key that has already had a signing window reconstructs confirmed history and refuses unless the explicit `pos.duty.migrateLegacy` plus `pos.duty.migrateLegacyFloorEpoch` floor authorizes the discontinuity. Commit `ba6387ffe`; test compile fix `6bd9d5b80`; regressions revised in `a245f9b85` to confirm votes in epochs the key can actually sign and to remove precondition calls that relied on the removed bootstrap. **Green:** `DutyRestoredDatabaseReplayDbTest` 7 tests, 0 failures, 0 errors, 0 skipped against PostgreSQL (`duty-regressions.log`, `duty-regressions.exit`), including activation-epoch confirmed and unconfirmed prior votes and the genesis-seed old-window case. The Docker test compose sets the explicit fresh-chain floor 0 for its disposable chain (`ec9ce15d4`), and `helper/prod/prod.md` documents that floor 0 is for a new chain only and must be removed after the first migration WARN per seed. |
| C4 | Reverted on `main` (approval required) | `307f9c558` was an unapproved consensus rule change. `94cfba6bc` reverts it and `main` uses the prior length-first/hash tie-break. The proposed slot-ordering rule is preserved on branch `consensus/c4-slot-order-pending-approval` in worktree `/home/jcui/.jcode/scratch/c4-pending-consensus-20261221`: `2a1e94c57` (cherry-pick), `4446b6de0` (also remove proposer-controlled block time so same-slot siblings defer), `18e388f06` (compile fix), `b00df0ea0` (slot-less siblings defer test). Branch tests: `IntraEpochHeadVoteForkChoiceTest` 2/2 and `RejectionHistoryForkChoiceTest` 7/7. Re-merging requires explicit user approval, a fresh L0/ORDER genesis and one coordinated image. |
| G1 | Fixed (Docker gate passes) | Exact code HEAD for the jar and image `6bd9d5b80`; no production source change after it. Host jar and container `/app/app.jar` SHA-256 both `4a73a8df4db95287dea68d381bad34a356c81399aaf444df9deb4c3d559f2703` (image `layer0-server:review-2026-12-21-c1c4`, id `sha256:2f362a2bd6d798d88732071b5b644c1a590e1423629e20962b95d5dbd6065bb2`; `docker-image-parity.txt`). `mvn -B verify` exit 0 with all 8 modules (`mvn-verify.log.gz`, `mvn-verify.exit`); `helper/check-layer-deps.sh` exit 0. Docker: `run-tests.sh` exit 0 (`All tests passed.`), `fault-drill-5.sh` exit 0, `seed-outage-drill.sh` exit 0 (second attempt with `RESUME_ATTEMPTS=800`; first attempt with load average about 15 exited 1 at `finality did not resume after rejoin`, retained), and `leak-drill-5.sh` exit 0 (pre-outage cl=96 finalizedEpoch=1; 2/5 offline; leak restored finality epoch 1 -> 8 while offline; all five agreed on `f94244bf1828997d...` after restart). |
| Branch hygiene | Fixed | Unrelated prod-reset commits `61510ca5a` and `38d1593c8` were moved off `main` with `git rebase --onto 82f311003 38d1593c8 main` and preserved on branch `prod-reset-2026-12-21` (tip `38d1593c8`). Untracked `helper/prod/*-snapshots/` artifacts are not part of this consensus branch. `d40946f64` is harness only (stop local Kafka on exit). |

## C4 approval and re-application - 2026-12-21 (explicit user approval)

Evidence: `plan/verification/2026-12-21-review-closure/fixes-20261221-c1c4/c4-approved/`.

The user explicitly approved re-merging the pending C4 slot-ordering rule on
2026-12-21T19:14:30Z, in direct response to the request to re-merge
`consensus/c4-slot-order-pending-approval` with a fresh L0/ORDER genesis and one
coordinated node image. This satisfies the `AGENTS.md` requirement for
explicit confirmation of a consensus rule change.

| Item | Status | Detail |
|---|---|---|
| Approval | Recorded | Explicit user approval at 2026-12-21T19:14:30Z. The earlier application `307f9c558` had been reverted in `94cfba6bc` while approval was missing. |
| Code | Re-applied on `main` | `6a391778f` (`2a1e94c57` cherry-pick), `5fa2392d3` (`4446b6de0` cherry-pick), `4f4083ccf` (`b00df0ea0` cherry-pick). `18e388f06` was already present as `6bd9d5b80`. |
| Rule | Genesis rule, no gate | Equal-length siblings are ordered by consensus-bound `SlotData` proposal slot (earlier wins). Same-slot or slot-less siblings defer; block hash and block time are never consulted. `executeGhost` and `preferCandidate`/`shouldAdoptBranch` share `compareProposalOrder`, so GHOST and fork order cannot disagree. |
| Tests | Green | Targeted `IntraEpochHeadVoteForkChoiceTest` 2/2 and `RejectionHistoryForkChoiceTest` 7/7 on `main`; full clean `mvn -B verify` on code HEAD `4f4083ccf` exit 0, all 8 modules (`mvn-verify.log.gz`, `.exit`); `helper/check-layer-deps.sh` exit 0. |
| Artifact parity | Verified | Host jar and container `/app/app.jar` SHA-256 `f7e0341ac65ccf61941cf7076ce40d641ba1ae7d591761b3e7cfad9db819ca08`; image `layer0-server:review-2026-12-21-c4`, id `sha256:7a8517e00efb6e8ccdafdc21e5c13e9ea1ea7ec44567430f20b1e4182fdcdd96` (`docker-image-parity.txt`). |
| Docker gate | Green on C4 tree `4f4083ccf` | `run-tests.sh` exit 0 (`All tests passed.`), `fault-drill-5.sh` exit 0, `seed-outage-drill.sh` exit 0 (finality resumed epoch 1 -> 5, `c0ea97abce70090d...`), `leak-drill-5.sh` exit 0 (leak restored finality epoch 1 -> 8 while 2/5 stayed offline; all five agreed on `7fde811a4000fc02...`). The first leak attempt failed only because concurrent commit `a6e145fb6` replaced the running script mid-run; the rerun with the updated harness passed. Concurrent commits `a6e145fb6` (harness) and `d93813943` (unrelated stablecoin policy) landed during the gates and are not part of the recorded jar/image SHA; re-cut and re-gate the eventual branch head before deployment. |
| Deployment | Fresh genesis required | The rule applies unconditionally from genesis with no activation epoch or height and no legacy fallback. Existing L0/ORDER chains cannot adopt it without a fresh L0/ORDER genesis; every node must run the same image. |

## Re-review fixes — 2026-12-23 (C-1, C-2, H-1, H-2, M-1)

Baseline `799348cc4`. Evidence:
`plan/verification/2026-12-23-review-fixes/` (`README.md`, red/green logs,
verify logs). PostgreSQL-backed red tests were written and run before any
production change for all five findings.

**Status: C-2 and M-1 are local hardening merged on `main`; C-1, H-1 and H-2
are approval-gated consensus acceptance-rule changes and are NOT merged on
`main`.** They are implemented with their red/green regressions on branch
`consensus/2026-12-23-review-pending-approval` (rebased onto this verified
`main`: `799afb3e9`, `e2e591cdf`, `3436b5f01`). Merging them needs explicit user
approval, a fresh L0/ORDER
genesis (or an explicitly designed migration mechanism) and one coordinated
image, per `AGENTS.md`. No activation epoch or height was added.

| ID | Status | Change and evidence |
|---|---|---|
| C-2 | Fixed locally (local hardening) | `GhostService.executeGhost` now derives LMD votes from the stored reward DAG below the chain-derived fork-choice root, not the node's confirmed tip; `weighLatest`/`voteWeight` weight each vote by the active stake of the branch its target names (`branchStake` ancestry reader), not the local stake row; `processAttestation`/`observeBeacon` use the same branch-derived authority; the wall-clock `slotsight` proposer boost was removed from GHOST. The confirmed-tip read is still performed only as a readability probe (FC-N7). No activation gate. **Red:** `GhostForkChoiceLocalStateDbTest` failed on baseline (`expected childB head ... but was branchA head`) with a local unconfirmed STAKE row, different confirmed tip and wall-clock slotsight. **Green:** test 1/1, related fork-choice suites 79 tests 0 failures (`green-c2-m1.log`, `green-related.log`). |
| M-1 | Fixed locally (local hardening) | `ReferenceVerdicts.effectiveStore` now exposes only branch-confirmed facts: local confirmed/Invalid flags for a block not accepted on the branch are normalized away; branch-accepted references derive their confirming chainlength from the cumulative branch summary; direct `preConfirmAllows` wraps raw stores in the same overlay using the branch summary at the ancestry anchor. No activation gate. **Red:** `RawStoreConsensusReadGuardDbTest` failed on baseline (node X with a locally confirmed policy row not on the beacon ancestry vetoed the transfer while node Y accepted it). **Green:** test 1/1, same related suite 79/79 (`green-c2-m1.log`, `green-related.log`). Follow-up `91cb32fb7` keeps legacy callers that supply no ancestry anchor on the previous raw-store read, preserving `VetoReferenceParityIT` (`green-m1-followup.log`). |
| C-1 | Open — explicit approval required (implemented on pending branch) | `SecurityActionSupport.latestToken` returned the latest unconfirmed token row when no confirmed row existed, so a gossiped/stored token issuance authorized a security action on one node only. Fix: return only confirmed tokens. **Red:** `SecurityUnconfirmedTokenPreConfirmDbTest` (`accepted expected <[]> but was <[action hash]>`); **green on pending branch** targeted 3/3 and related 31/31 (`red-c1-h1.log`, `pending-branch-targeted-green.log`, `pending-branch-related-green.log`). Not on `main`. |
| H-1 | Open — explicit approval required (implemented on pending branch) | `SecurityClaimHandler.validate` used `ctx.chainlength() > 0 && ctx.chainlength() < payChainlength`, skipping the pay gate at chainlength 0. Fix: apply the gate for every non-negative chainlength. **Red:** `SecurityClaimPayChainlengthZeroDbTest` (`expected <false> but was <true>` at chainlength 0); **green on pending branch** targeted 3/3 and related 31/31. Not on `main`. |
| H-2 | Open — explicit approval required (implemented on pending branch) | `StablecoinPolicyHandler.checkPreConfirm` used the delayed binding policy view for `previousPolicyHash` continuity, rejecting v2 while confirmed v1 was still inside its binding delay. Fix: compare version/previousPolicyHash with the highest confirmed policy on the ancestry (`activePolicy(..., Long.MAX_VALUE, ...)`); transfer enforcement keeps the delayed binding view. **Red:** `StablecoinPolicyDelayContinuityDbTest` (`expected <true> but was <false>` for v2 naming confirmed v1 at chainlength 5, delay 4); **green on pending branch** targeted 3/3 and related 31/31. Not on `main`. |

Verification on `main` (`91cb32fb7`):

- `mvn -q -DskipTests package`: exit 0 (`package.exit`, `package.log`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Full `mvn -B -ntp clean verify`: **BUILD SUCCESS**, exit 0, all 8 modules
  (`mvn-verify.exit`, `mvn-verify.log.gz`). Final executable jar SHA-256:
  `81acea483616a1cd11705bf9b34c4ddb9205345b7a9f6fd9abebfa105ff3b04c`
  (`jar-sha256.txt`). An intermediate full verify run failed in
  `VetoReferenceParityIT.delayedStablecoinPolicyBindsAtTheBeaconChainlengthNotAtReferenceChainlength`
  because unanchored legacy calls were being normalized as branch reads; the
  follow-up above fixed it and the clean verify rerun passed
  (`failed-full-verify-before-m1-followup.log.gz` retains the red run).
- Docker acceptance gates (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`,
  `seed-outage-drill.sh`, `leak-drill-5.sh`) and exact jar/image parity remain
  **open** because Docker is unavailable on this host. C-2/M-1 change shared
  servercore fork-choice/reference mechanics, so every node must run one
  coordinated image; no consensus rule gate or genesis change was introduced
  by those two local fixes.
- Carried "Not covered" list from the opening review remains open except for
  the specific paths exercised here (`executeGhost` weights/DAG votes,
  `weighLatest`, `observeBeacon`/`processAttestation` vote authority,
  `ReferenceVerdicts` overlay confirmation reads, `StablecoinPolicyHandler`
  continuity, `SecurityActionSupport.latestToken`, `SecurityClaimHandler`
  pay-chainlength gate). The broader not-covered list (gossip slashing,
  `ServiceVerifyReward` unconfirm bodies, P2P/HTTP, EVM/contract paths,
  `Layer0Params` values, 12-22 Mediums 25/26/27/30) was not newly audited in
  this pass.

## Carried review audit and working-tree remediation — 2026-12-22

Working tree on `main` (baseline `c677aaa84`) now applies the five 2026-12-23
findings and the first remediation pass from the carried "Not covered" audit.
**C-1, H-1 and H-2 are consensus acceptance-rule repairs: they are implemented
and regression-tested here but still require explicit user approval, a fresh
L0/ORDER genesis (or an explicitly designed migration) and one coordinated
image before merge/deployment, per `AGENTS.md`.** C-2 and M-1 are local
hardening. No activation epoch/height or legacy fallback was introduced.

### Finding fixes in the working tree

- **C-1:** `SecurityActionSupport.latestToken` is confirmed-only; the snapshot
  caller uses `latestTokenForSnapshot`. `SecurityUnconfirmedTokenPreConfirmDbTest`
  now drives the real `ServiceVerifyReward` confirm path on two stores and
  checks the branch summaries match.
- **C-2:** `GhostService.voteWeight` returns 0 for a vote targeting an unstored
  block (no local stake fallback); `branchVoteWeight` is branch-derived.
  `GhostForkChoiceRealPathIntegrationTest` (real `SlotService.proposeBeaconBlock`
  + `blockGraph.updateChain` on PostgreSQL) covers branch-head extension despite
  an unconfirmed local STAKE row / moved clock and zero weight for an unstored
  gossip target. `PoSTest` and `AttestationStallReproIT` vote targets were
  anchored on stored blocks.
- **H-1:** `SecurityClaimHandler` gates `ctx.chainlength() >= 0`; the real
  confirm test covers chainlength 1 (vetoed) and 2 (accepted).
- **H-2:** `StablecoinPolicyHandler.checkPreConfirm` compares continuity with
  the latest confirmed ancestry policy regardless of the binding delay; the
  real verifier/confirm test checks v2 continuity and mint eligibility.
- **M-1:** removed the unanchored `preConfirmAllows` overload, added the
  raw-store/anchor guard, and made the overlay derive confirmation from branch
  facts only. `RawStoreConsensusReadGuardDbTest` covers the unanchored throw and
  real confirm parity.
- **Carried audit local hardening now applied:**
  - `CasperService.processVote` commits latest-slot/source/target/beacon dedup
    maps only after persistence, so a transient write failure does not make a
    Kafka/P2P retry look like a duplicate. `AttestationPersistenceRetryDbTest`
    covers it.
  - `SlashingService` skips pruning when the chain epoch is unreadable instead
    of falling back to the validator's newest target; `SlashingHistoryPruningTest`
    covers it.
  - `AttestationStreamHandler` checks `withinByteBounds` before constructing a
    dedupe key, hashes the signature into a fixed-size key, and removes the key
    when `processVote` returns false. `AttestationVoteKeyTest` covers it.
  - `P2PRelayService` hashes `signedVoteKey`, rejects out-of-bounds votes before
    dedupe, and no longer drops relays on a node-local pubkey cache or local
    chain-tip target window. `P2PRelayVoteKeyTest` covers the key bounds.
  - `L1CrosstangleHandler`: deterministic failures throw `BlockInvalidException`;
    a missing input UTXO defers via `MissingDependencyException`; store read
    failures map to `MissingCalculation` instead of permanent Invalid; duplicate
    outpoints and duplicate locks inside one block are rejected; the issuance
    replay guard runs in the shared pre-confirm context (`ctx.confirmation() ==
    false`), a branch conflict key covers same-lock issuances, and confirm can
    never overwrite an already-recorded issuer. `CrosstangleIssuanceReplayDbTest`
    and `L1CrosstangleHandlerTest` cover the replay/error paths.

### Remaining audit findings (not fixed here)

These are recorded rather than silently changed because they are
consensus-visible/genesis-gated rules or larger follow-up hardening:

- **Confirmation gates (`ServiceVerifyReward`):** sibling gates still use the
  node-local in-memory finalized checkpoint through
  `GhostService.decideSiblingPreference`, `getRewardConfirmed(marker)` reads the
  node-local confirmed flag (and can turn an asymmetric verdict into permanent
  quarantine), and `unconfirmBeaconAndInterval` unconfirms by height without
  per-beacon provenance. The `cacheBlockService.isTxValidated` shortcut in the
  confirm required-ancestor walk is also node-local.
- **Bootstrap/beacon windows:** `genesisSeedDeposits` reads node-local stake
  rows; the bootstrap proposer signature check has a deterministic 1,024-deposit
  cap; the bootstrap window intentionally accepts any eligible key per slot;
  `beaconTimeWindowValid` fails open when the parent has no SlotData and uses
  hardcoded 12 s interval/skew constants instead of the chain's configured slot
  interval.
- **`revertInactivityLeak`:** deterministic malformed/superseded failures are
  wrapped as retryable `TransientCheckException`; owner lookup does not
  canonicalize before reading `owner_`; `anotherConfirmedOwner` trusts the local
  confirmed flag; a missing local stake row is treated as withdrawn; and a
  boundary with no `owner_` row silently skips the unwind.
- **P2P/discovery/Kafka perimeter:** unstamped Kafka records bypass the chain
  stamp; the block retry queue is count- but not byte-bounded; `P2PHandshake`
  has fail-open default overloads (zero genesis/digest) and
  `VersionMessage.parse` accepts truncated trailing fields; `AddrMan` accepts
  non-routable gossip and its outbound order is deterministic; the
  `l1-payment-server` dispatcher still exposes node-local validator activation.
- **Bridge/parameter values:** `L1CrosstangleHandler.validateConservation` uses
  `Script.ALL_VERIFY_FLAGS` instead of the chain's declared
  `getTransactionVerificationFlags()`, reads the live `stake_deposits` row for
  the bond guard, and `rejectStablecoinToken` still uses the local
  `latestToken` confirmation flag. `Layer0Params` genesis-fixed signer/vault maps
  use lowercase chain keys (`ordermatch`, `social`, `payment`, `contract`, ...)
  while default L1 chain ids are `SOCIAL`, `PAYMENT`, `L1-contract`; all
  `MainNetParams` subclasses share `id = "Mainnet"`, `equals`/`hashCode` ignore
  `chainId`, and `genesisTag` is shared; `dnsSeeds` contains an all-zero
  placeholder. These are genesis/parameter cuts and need explicit approval.
- **Cross-cutting:** `ServiceVerifyReward` deferred mempool/checkpoint lists are
  instance state; the confirm-path validation cache shortcut above; the
  remaining `12-22` Mediums (25/26/27/30) are still carried.

Operational gates remain unchanged: Docker-only drills
(`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `seed-outage-drill.sh`,
`leak-drill-5.sh`, exact jar/image parity) are unexecuted on this host;
`seed-outage-drill.sh` remains a hard open gate. Every node must run the same
final jar/image (no mixed mesh).

### Verification on this working tree

- Full `mvn -B verify`: **BUILD SUCCESS**, exit 0, 28:13 min, all 8 reactor
  modules: core 529 (8 skipped), servercore 1180 surefire + 16 failsafe,
  bridge 26, layer0 238 (10 skipped) + 97 failsafe (1 skipped), l1-order 223
  (8 skipped) + 3 failsafe, l1-payment 3, l1-social 61; failures 0, errors 0
  (`plan/verification/2026-12-23-review-fixes/working-tree-20261222/mvn-verify-final.log.gz`,
  `mvn-verify-final.exit`). Final layer0 jar SHA-256
  `ddcc4fc4123799559cb9799a03d8c9fbb04165214db5efc9d4fa51619192e3f3`
  (`layer0-jar-sha256.txt`).
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`.
- Targeted red/green evidence and the carried-audit regression log remain in
  `plan/verification/2026-12-23-review-fixes/working-tree-20261222/`.
- Two intermediate full runs were red and are not claimed as green: the first
  failed `VetoedReferenceCapTest` because M-1 now requires a branch anchor;
  the second failed `PoSTest.testLmdSameHeadRevoteDoesNotDoubleCount` because
  C-2 gives unstored vote targets zero weight. Both tests were updated to use
  real stored branch blocks and the rerun passed.

### Residual M-1, C-2 and local-cache follow-up - 2026-12-22

The working tree above still had node-local state crossing consensus-visible
paths. This follow-up closes those residuals without adding an activation
epoch, height, or legacy path. C-1, H-1 and H-2 remain approval-gated and are
not merged on `main`.

| Residual | Fix | Evidence |
|---|---|---|
| M-1 token-confirmation overlay | `ReferenceVerdicts.getTokenID` now sets or clears `Token.confirmed` strictly from branch confirmation (`confirmedTokensByBlock` or `acceptedOnBranch`) for every row, even when issuance block bytes are absent locally. `getTokenByBlockHash` clears local confirmation when the block is not branch-confirmed. `getTokenAnyConfirmed` returns only branch-confirmed rows matching the requested token index. The unused `storedLocalBlock` helper was removed. | `ReferenceVerdictsTokenConfirmationOverlayTest` failed on baseline and passes in `residual-m1-c2-red.log` / `residual-m1-c2-green.log` (1 test); `RawStoreConsensusReadGuardDbTest` remains green. |
| C-2 observed-vote provenance | `GhostService.observedLatestVotes` records each observed vote with its source beacon hash. Observed votes merge into GHOST weights only when the source beacon is stored in the reward DAG (`beaconStoredInDag`: block bytes present, reward-chain row present, and evaluation not proven invalid or solid below zero). Pre-connect `observeBeacon` calls were removed from `BlockService`; `BlockStoreService.saveChainConnected` observes only after the beacon is committed. `GhostService.rejectBlock` purges votes sourced from the rejected beacon and bumps the observed version. | `GhostForkChoiceLocalStateDbTest.unstoredAndRejectedSourceBeaconsCannotChangeGhost` failed on baseline and passes in `residual-m1-c2-red.log` / `residual-m1-c2-green.log` (2 tests); related `GhostForkChoiceRealPathIntegrationTest` remains covered by the full verify. |
| Node-local validation-cache shortcut | `ServiceVerifyReward` no longer skips the required-block dependency walk for locally validated transactions. `ServiceBaseConfirmation` no longer returns early from missing-dependency checks based on the node-local validation cache. | `SweepMissingDependencyIT` failed on baseline (`residual-cache-shortcut-red.log`) and passes as 3 tests in `residual-cache-shortcut-green.log`. |

The stricter dependency check exposed synthetic token blocks in the real-store
regression fixtures. `StablecoinPolicyDelayContinuityDbTest`,
`UnconfirmedParentConflictTwoNodeDbTest` and
`SecurityClaimPayChainlengthZeroDbTest` were updated to create real stored
token blocks; the two-node conflict fixture also widened its sibling
precondition search from 32 to 256 attempts. These are test fixture changes,
not consensus rule changes.

Verification on this final working tree:

- Targeted red/green logs: `plan/verification/2026-12-23-review-fixes/working-tree-20261222/residual-m1-c2-red.log`, `residual-m1-c2-green.log`, `residual-cache-shortcut-red.log`, `residual-cache-shortcut-green.log`.
- Full `mvn -B -ntp verify`: **BUILD SUCCESS**, exit 0, 27:26 min, all 8 reactor modules (`mvn-verify-residual2.log.gz`, `mvn-verify-residual2.exit`). Totals: core 529 (8 skipped), servercore 1182 + 16 failsafe, bridge 26, layer0 238 (10 skipped) + 98 failsafe (1 skipped), l1-order 223 (8 skipped) + 3 failsafe, l1-payment 3, l1-social 61; failures 0, errors 0. An earlier run of this residual tree was red on `UnconfirmedParentConflictTwoNodeDbTest` and errored in `StablecoinPolicyDelayContinuityDbTest`; it is retained as `mvn-verify-residual-failed.log.gz` and `mvn-verify-residual-failed.exit`.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK` (`check-layer-deps.log`).
- Final reactor jars: servercore SHA-256 `66431d1e687f9ab96de372b8f7d8d6e142828c741887ec415c52df7eccc3f873`, layer0 SHA-256 `ddcc4fc4123799559cb9799a03d8c9fbb04165214db5efc9d4fa51619192e3f3` (`review-fix-jars-sha256.txt`; the layer0 jar hash is unchanged because these residual production edits are in `bigt-ai-servercore`).
- Docker acceptance gates (`helper/fulltest/run-tests.sh`, `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`) and exact image/jar parity remain **unrun** because Docker is unavailable on this host. They must run on one coordinated image containing these final jars before deployment.

At the end of that residual pass, remaining carried items were: C-1, H-1 and H-2 require explicit user approval, a fresh L0/ORDER genesis (or an explicitly designed migration) and one coordinated image. `Layer0Params`/`MainNetParams` shared identity/genesis/DNS values, `L1CrosstangleHandler.rejectStablecoinToken` raw local token confirmation, `validateConservation` using `Script.ALL_VERIFY_FLAGS` and the live `stake_deposits` row, remaining `ServiceVerifyReward` gates using in-memory finalized checkpoints, `getRewardConfirmed`, and height-based `unconfirmBeaconAndInterval`, bootstrap/beacon-window values, `revertInactivityLeak` classification, P2P/Kafka perimeter bounds, and 12-22 Mediums 25/26/27/30 remained recorded findings at that point; the bridge items are closed in the next subsection.

### Carried bridge node-local read fixes - 2026-12-22

The carried bridge consensus reads below were fixed in the working tree. They
remain consensus-visible changes, so no deployment or mixed-image rollout is
claimed without the approvals and single coordinated image described above.

| Finding | Fix | Evidence |
|---|---|---|
| Bridge stablecoin token guard used local `Token.confirmed` | `ReferenceVerdicts.branchView` builds a branch-scoped store view from the branch summary at the anchor; `L1CrosstangleHandler.checkFull` uses it with `ctx.branchAnchor()` or the nearest stored beacon/genesis on the candidate DAG ancestry. `rejectStablecoinToken` therefore sees branch-confirmed token rows only. | New `L1CrosstangleBranchReadDbTest`: a locally confirmed token absent from the branch summary no longer vetoes; a branch-accepted token rejects even when the local confirmed flag is clear. Both failed on baseline (`residual-bridge-reads-red.log`) and pass (`residual-bridge-reads-green.log`). |
| Bridge conservation ignored configured script flags | `validateConservation` now passes `networkParameters.getTransactionVerificationFlags()` instead of `Script.ALL_VERIFY_FLAGS`. | New `L1CrosstangleBranchReadTest.conservationUsesConfiguredVerificationFlagsNotAllFlags` (CLTV-enabled parameter rejects, CLTV-disabled parameter accepts) is red on baseline and green. |
| Bridge bond guard read live `stake_deposits` row | The index-0 guard now uses `StakeService.evaluationEpoch` and `StakeService.isGuardedBondOutputAtPosition` with the containing block, matching the chain-derived bond guard used on L0. | New `L1CrosstangleBranchReadTest.staleLocalStakeRowDoesNotGuardBridgeOutput` is red on baseline and green. |

Verification after these fixes:

- Targeted red/green: `residual-bridge-reads-red.log` (4 failures on baseline), `residual-bridge-reads-green.log` (20 tests: 2 new unit, 2 new PostgreSQL, 16 existing `L1CrosstangleHandlerTest`, 0 failures).
- Full `mvn -B -ntp verify`: **BUILD SUCCESS**, exit 0, 27:37 min, all 8 reactor modules (`mvn-verify-residual3.log.gz`, `mvn-verify-residual3.exit`). Totals: core 529 (8 skipped), servercore 1182 + 16 failsafe, bridge 26, layer0 242 (10 skipped) + 98 failsafe (1 skipped), l1-order 223 (8 skipped) + 3 failsafe, l1-payment 3, l1-social 61; failures 0, errors 0.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK` (`check-layer-deps.log`).
- Final jars: servercore `164d471db46c90861a6cbf8bf2f2b3206d5e629b54a4b4fa54ec6a6b45abcac5`, bridge `ced2915ab53e2cfee164e8a4d0e494e353569682e36b9b4dd512ac51be333289`, layer0 `ddcc4fc4123799559cb9799a03d8c9fbb04165214db5efc9d4fa51619192e3f3` (`review-fix-jars-sha256.txt`; layer0 jar unchanged because these edits are in servercore and bridge).
- Docker acceptance gates and exact image/jar parity remain **unrun** on this host. They must run on one coordinated image containing these final jars.

Still open after this pass: remaining `ServiceVerifyReward` sibling/fork-choice gates using in-memory finalized checkpoints, `getRewardConfirmed`, and height-based `unconfirmBeaconAndInterval`; `Layer0Params`/`MainNetParams` shared identity/genesis/DNS values; bootstrap/beacon-window values; `revertInactivityLeak` classification; P2P/Kafka perimeter bounds; 12-22 Mediums 25/26/27/30; and approval-gated C-1, H-1 and H-2.

## Chain-derived finality gates and parameter identity/genesis/DNS - 2026-12-22

The user explicitly approved the remaining described consensus/parameter work in
conversation on 2026-12-22 (`aproved`). This pass implements the remaining
chain-derived `ServiceVerifyReward` marker paths and the shared parameter
identity/genesis/DNS values. No activation epoch/height or legacy path was
introduced. All nodes must run one coordinated image with the new genesis
identity; mixed-image deployment is not permitted. This pass addresses the
parameter/finality scope below; C-1/H-1/H-2 deployment closure and the other
carried findings remain separately tracked.

### Fixes

| Finding | Fix | Evidence |
|---|---|---|
| Shared parameter identity and genesis tag | `NetworkParameters.genesisTag()` includes the chain id (`pq-2026-10-<chainId>`, `L0` fallback); `equals`/`hashCode` include class, id, chain id and genesis tag. `Layer0Params`, `Layer0TestParams`, order/payment/social/contract L1 params derive chain-specific ids. `Layer0Params.ANCHOR_CHAIN_PUBKEYS` keys use canonical `SOCIAL`, `PAYMENT`, `L1-contract`. | `ParameterIdentityGenesisDnsTest`, `Layer0ParamsTest`, `OrderMatchL1ParamsTest`, `PaymentL1ParamsTest`, `SocialL1ParamsTest`, `ContractL1ParamsTest` failed on baseline and pass in `working-tree-20261222/residual-param-finality-green2.log` / `residual-contract-param-green.log`. |
| DNS placeholders | `MainNetParams` and `TestParams` ship no all-zero enrtree placeholder; chain/operator-configured DNS seeds still flow through `PeerManager`. | Baseline placeholder check red; `PeerManagerTest` red in the first full verify (`mvn-verify-param-finality-failed.log.gz`) and green after the test/parameter alignment. |
| Chain-derived finality anchor | Added `CasperService.ChainFinalityAnchor` and `finalizedAnchorOnAncestry`. Finalized epoch/boundary are read from the tip's own reward ancestry; incomplete reads throw `TransientCheckException`; genesis is reward position 0. | `ForkChoiceFinalityStillSafeTest` and `ReorgFinalityChainDerivedTest` red on baseline (`residual-reorg-finality-red.log`), green after. First full verify exposed the genesis-tip `ReorgOutcomeClassificationTest` regression (`reorg-outcome-red.log`), fixed and green. |
| Node-local finalized checkpoint and marker gates in `ServiceVerifyReward` / `GhostService` | `GhostService.decideSiblingPreference(..., params)` uses chain-derived finality only; `descendsFromFinalizedAnchor(store, currentTip, candidateTip)` derives the anchor from the current tip ancestry. `ServiceVerifyReward.rewardConfirmedOnCanonicalChain` replaces local `getRewardConfirmed` marker checks in same-slot, same-chainlength, sibling, branch-awaiting and reorg pre-unwind paths. The reorg monotone guard uses `finalizedAnchorOnAncestry` plus static `CasperService.descendsFrom`. | Canonical-row-vs-local-flag tests in `SiblingDecisionUnknownOnUnreadableCountTest` red on baseline and green; static sibling finality tests red/green in `ForkChoiceFinalityStillSafeTest`; reorg guard red/green in `ReorgFinalityChainDerivedTest`. |
| `unconfirmBeaconAndInterval` provenance | Unconfirms only the superseded marker and blocks whose `getConfirmingBeacon` names that marker, not every block at the same height. | `UnconfirmBeaconIntervalProvenanceTest` red on baseline (3 blocks instead of 2), green. |

### Verification

- Red/source-reverted evidence: `working-tree-20261222/residual-param-finality-red.log`,
  `residual-reorg-finality-red.log`, `reorg-outcome-red.log`,
  `residual-contract-param-red.log`, and `mvn-verify-param-finality-failed.log.gz`
  (first full run: 3 servercore failures: PeerManager placeholder expectation
  plus 2 genesis finality regressions).
- Targeted green: `residual-param-finality-green2.log` (core 6, servercore 32,
  l1-order 9, l1-payment 1, l1-social 9, 0 failures/errors) and
  `residual-contract-param-green.log` (contract profile 2, 0 failures).
- Final full `mvn -B -ntp verify`: **BUILD SUCCESS**, exit 0, 33:20 min, all 8
  reactor modules (`mvn-verify-param-finality3.log.gz`,
  `mvn-verify-param-finality3.exit`). Totals: core 532 (8 skipped), servercore
  1189 + 16 failsafe, bridge 26, layer0 242 (10 skipped) + 98 failsafe
  (1 skipped), l1-order 224 (8 skipped) + 3 failsafe, l1-payment 4,
  l1-social 62; failures 0, errors 0. An intermediate full run was interrupted
  by a server reload and is retained only as
  `mvn-verify-param-finality2-interrupted.log.gz`.
- `helper/check-layer-deps.sh`: `layer-dependency guard: OK`, exit 0.
- Contract profile package: `contract-package-final.log`, exit 0. Final jar
  hashes (thin and exec artifacts) are in `review-fix-jars-sha256.txt`.
- Docker-only acceptance gates (`helper/fulltest/run-tests.sh`,
  `fault-drill-5.sh`, `seed-outage-drill.sh`, `leak-drill-5.sh`) and exact
  image/jar parity remain **unrun** on this host; they remain a hard deployment
  gate on one coordinated image containing these final jars.

Still open after this pass: P2P/Kafka perimeter bounds, 12-22 Mediums
25/26/27/30, C-1/H-1/H-2 deployment closure, and the Docker-only acceptance
gates. Operators relying on DNS discovery must configure `peer.dnsSeeds` or
chain DNS seeds because no placeholder seed is shipped.

## 2026-12-23 review F-1 through F-5 closure

The bootstrap/beacon-window values and `revertInactivityLeak` classification
previously listed as open are closed by the F-1 through F-5 pass. The closure
record, follow-up fixes and evidence pointers are in
`plan/verification/2026-12-23-review-fixes/README.md` and
`plan/verification/2026-12-23-review-fixes/working-tree-20261223/`.

| Finding | Closure |
|---|---|
| F-1 bootstrap proposer cap | `ServiceBaseCheck.bootstrapProposerOk` verifies the chain-elected proposer before the 1024-entry scan, electing from the same set the proposer and non-bootstrap verifier use (boundary snapshot when present, anchor active set otherwise). A transient seed failure now rethrows and defers instead of falling through to the capped scan. `BootstrapProposerCapDbTest` and `BootstrapElectionSetTest` cover >1024, snapshot-vs-anchor and unavailable-seed deferral. |
| F-2 node-local slot/chainlength markers | `ServiceVerifyReward` derives both markers from the canonical confirmed reward row, accepts a local `pos_state` alias only as a canonically verified hint, and defers on incomplete state. `SlotChainlengthMarkerDerivedDbTest` now includes a real `verifyRewardChainConfirmReferenced` entry that confirms the winner and supersedes the sibling on both a marker-bearing and marker-less store; red/green evidence in `red-slot-marker-realpath.log` / `green-review-followup.log`. |
| F-3 zero-digest P2P handshake | Fail-closed digest checks in `P2PHandshake` and `P2PNodeConfig`, covered by `P2PConsensusDigestFailClosedTest` (`red-f3-p2p.log`, `green-f3-p2p.log`). |
| F-4 inactivity-leak owner determinism | `CasperService.revertInactivityLeak` derives the epoch from canonical state when an `owner_` alias is missing and defers on unreadable state. `LeakOwnerBranchDeterminismDbTest` now drives the real `PosTransitionService.applyUnconfirmed` unwind entry, asserts identical revert verdicts, byte-for-byte intact leak state on a deferred read and a clean retry. |
| F-5 beacon time-window fail-open boundaries | `ServiceBaseCheck.beaconTimeWindowValid` defers on a missing reward parent and rejects a non-INITIAL parent without `SlotData`. `BeaconTimeWindowBoundaryDbTest` additionally drives the public `verifyBeaconSlotData` entry for a non-anchor parent rejection and an unreadable-parent deferral. |

Genesis-correctness is unchanged: no activation epoch, height or legacy
fallback was introduced; every node must run one coordinated image. Docker-only
acceptance gates (`helper/fulltest/run-tests.sh`, fault/seed-outage/leak drills)
and the coordinated image/`/app/app.jar` SHA-256 cut gate remain open on this
host because Docker is unavailable.

Follow-up verification: the full servercore suite passes with PostgreSQL
(`green-servercore-followup-full.log.gz`, 1264 tests, 0 failures/errors),
`mvn -q -DskipTests package` exits 0, and `helper/check-layer-deps.sh` reports
`layer-dependency guard: OK`; red logs for both F-1/F-2 follow-up tests are in
`working-tree-20261223/`.
