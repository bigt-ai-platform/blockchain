# L0 consensus review — 2026-12-23

This record follows a read-only review of `94c2bcc26` (branch `main`). It
audits the fix commits `288be91fd..94c2bcc26` that answered the 2026-12-22
record and adds findings that are in none of the earlier records.

**Result: not safe to cut.** Eight Critical and seven High findings. Three of
the six 12-22 Criticals are still exploitable (items 1, 2 and 6 there), and
the item 6 fix added a regression (item 9 here).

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
