# BUG: L0 tip fork never converges — `candidate=0/1 current=2 total=3 adopt=false` forever

Status: **partially fixed, live mesh still forked** — the fork-choice deadlock
(0.6.39) and the material-length-lead override (0.6.40) are deployed, but the
diverged nodes do not persist the longer branch's blocks, so the fork does not
rejoin. Manual resync onto the authoritative chain is pending.
Affects: `layer0-server` (PoS L0), image `ghcr.io/bigt-ai-platform/layer0-server:0.6.38`
originally; deployed fixes at `0.6.39` (length-first fork order) and `0.6.40`
(material-length-lead override, `pos.forkOrderLengthLead`).

---

## 1. Symptom

One L0 node burns ~380 % CPU forever and reports `service is not ready` (API
errorcode 103), while the mesh splits into two confirmed chains that never
converge.

Measured on the live mesh (2026-09-25):

- `eu1`/`eu2` confirmed tip ~`64694`, `eu3` confirmed tip ~`65121` (~427 blocks
  apart, and growing) — the chain is forked and neither side reorgs onto the
  other.
- The affected node logs, repeatedly and at ~8–19 ×/s all day:
  ```
  GhostService: branch reconciliation check: candidate=0 current=2 total=3
      forkOrder=false → adopt=false
  ```
  and later `candidate=1 current=2 total=3 … adopt=false`.
- `curl -X POST …/getChainNumber -d '{"domain":"core"}'` → `errorcode 103
  "service is not ready"`.
- `top` shows the `l0-server` java process at ~380 % (4–6 `beacon-*` threads +
  the `pos-chain` driver), with the `GhostService.branch reconciliation check`
  log dominating.

## 2. Environment

- 3 L0 validators, all initially `layer0-server:0.6.38`:
  - `eu1` = s1001.bigt.ai (85.214.37.95) `l0-server`, api :8082, db `layer0`
  - `eu2` = s2001.bigt.ai (85.215.91.140) `l0-server`, api :8082, db `layer0`
  - `eu3` = s2001.bigt.ai (85.215.91.140) `l0-server-1`, api :8083, db `layer0eu3`
- Deployed with `helper/prod/prod.sh up`; shared Kafka transport; full-mesh
  requester/gossip/`pos.gossipPeers`. All three nodes cross-peer to each other.
- Each node has a distinct `POS_VALIDATOR_KEY`; `pos.dutyEnabled=true`.
- Postgres per host (`l0eu-pg`, loopback :5441); one DB per node
  (`layer0`, `layer0`, `layer0eu3`).

## 3. Root cause

### 3.1 The fork-order deadlock (fixed in 0.6.39)

`GhostService.preferCandidate` used a **hash-only** fork-sibling order, while
`shouldAdoptBranch` refuses any candidate **shorter** than the current tip. When
the hash order elects the shorter sibling, neither side can adopt the other:
the longer side won't reorg *down* (monotone-length rule) and the shorter side
keeps its own hash winner — a **permanent tip fork**. The stuck node loops
`candidate=… current=2 total=3 … adopt=false` forever and never reaches ready.

This is the exact failure `08071d15e` was written to fix (its message names the
symptom verbatim: *"eu2 … `candidate=0 current=2 forkOrder=false → adopt=false`
forever"*), but that fix only shipped in **0.6.39** while all nodes ran
**0.6.38**. The length-first fork order in 0.6.39 resolves the shorter-refuses-
longer deadlock.

### 3.2 The material-length-lead gap (fixed in 0.6.40)

Even on 0.6.39 the mesh stayed forked with `candidate=1 current=2 total=3
adopt=false`. `shouldAdoptBranch` computes the latest-vote tallies per branch and
only consults the deterministic fork order when **neither** side holds a
supermajority:

```java
if (!supermajority(candTally, curTally, totalValidators)) {
    Boolean preferred = preferCandidate(store, currentTip, candidateTip);
    forkOrder = preferred != null && preferred;
}
```

When `current` holds a 2-of-3 supermajority of latest votes, the order is never
consulted and the node keeps its branch regardless of length. After a first-wins
split this supermajority is **self-referential** — each camp's confirmed chain
embeds its own camp's attestations — so a shorter branch can "own" 2 of 3 votes
purely because the third validator's branch out-ran it. The vote supermajority
then pins the node onto the **shorter** branch forever.

**0.6.40 fix** (`GhostService.shouldAdoptBranch`, new `forkOrderLengthLead()`):
always consult `preferCandidate`, and when the candidate wins the length-first
order **and** is at least `pos.forkOrderLengthLead` (default 128) blocks longer
than the current tip, adopt it even over the current branch's vote supermajority.
The finalized-anchor and monotone-length guards inside `preferCandidate` still
hold, so pre-finality history is never reordered and the longer branch never
reorgs down.

```java
boolean materialLead = preferred != null && preferred && curLen >= 0 && candLen >= 0
        && (candLen - curLen) >= forkOrderLengthLead();
if (materialLead) { return true; }
```

## 4. Why it still does not converge (root cause found, fix applied)

After both fixes are deployed to all three nodes, the confirmed tips remain:

- `eu1` = 64695, `eu2` = 64694, `eu3` = 65130 — still split, `eu1`/`eu2` stuck.

The material-length-lead override **cannot engage** because the diverged nodes
never obtain the fork-gap ancestors below their split, so `shouldAdoptBranch` is
never presented with `eu3`'s tip as a candidate:

- `eu1`'s sync worker correctly observes `eu3` at 65130 and calls
  `blocksFromChainLength` / `requestBlocks` (log: `remote chain length 65130 …
  my chain length 64695`, `start sync … to: 65130`).
- `requestBlocks` only pulls from `min(myLength, remoteLength)` upward, so the
  blocks that matter for the fork (everything between the split at 64695 and
  `eu3`'s tip) are below the requested range. Those ancestors are reachable only
  through `requestMissingReferenced`, which walks down from the queued beacons.
- `SELECT count(*) FROM blocks WHERE chainlength > 64695` → **0** and
  `max(chainlength)` stays 64695: `blocks.chainlength` is the *reward-chain*
  length (initial `-1`, written on connect), so this only proves the reward
  chain never extended — the bytes are absent too, not merely unconnected.

### 4.1 The defect: batch fetch stopped at the first peer that *answered*

`SyncBlockService.requestBlocksByHashes` iterated the requester list and
**broke out of the requester loop after the first peer that answered HTTP 200**,
even when that peer had served **none** of the requested hashes.

- `BlockService.getBlocksByHashList` returns `200` with an empty (or partial)
  list for hashes it does not hold — it never throws for an absent block.
- The requester list is `peer_list()` (the other nodes in `HOSTS` order, self
  excluded), so on `eu1`/`eu2` the first responder is `eu2`/`eu1` — the *other*
  node on the same fork — which holds nothing below the split.
- The peer that actually holds the gap (`eu3`) was therefore never asked.
  Every round of `requestMissingReferenced` fetched nothing, `missing` never
  drained, and no branch could ever connect: the permanent fork.

The legacy per-hash path (`requestBlock`) had no such hole: an absent block made
`makeBlock` throw → `badserver` → the next requester was tried.

### 4.2 Two contributing defects in the walk

1. **Post-fetch expansion read the store, not the fetched map.** A just-fetched
   block lives *only* in `chainblockqueue` until it connects
   (`saveChainBlockQueue` does not `store.put`), so
   `blockService.getBlock(h, store)` returned `null` for it and its ancestors
   were never expanded — the backward walk advanced **one ancestor per sync
   tick** instead of per round.
2. **That expansion lacked the `queuedLocal` guard**, so hashes already pending
   locally were re-listed as missing and re-downloaded every round, burning the
   round budget on no progress.

### 4.3 Fix

- `requestBlocksByHashes` now keeps a per-chunk `pending` set that shrinks as
  requesters answer and loops over **all** requesters until `pending` is empty;
  a null block list is a `continue`, not a `break`; self is skipped by port
  (same rule as `requestBlock`); the legacy per-hash walk is only used when no
  requester supports the batch endpoint. Returns the fetched blocks so the
  caller can expand them directly.
- The round loop uses that returned map for expansion (fix 1) and applies the
  same `queuedLocal` guard as the pre-fetch walk (fix 2).

Regression test: `SyncForkTest#testBatchFetchFallsThroughRequesterThatHoldsNothing`
two in-process batch peers, the first listed one serving nothing — fails on the
pre-fix code, passes after (verified red/green).

## 5. Deployment / mitigation status

- 0.6.39, 0.6.40 (material-lead override) and 0.6.41 (section 4 fix) were built
  with `tag.sh` and pushed to `ghcr.io/bigt-ai-platform/layer0-server:{0.6.39,0.6.40,0.6.41}`;
  **all three nodes now run `0.6.41`** (`prod.sh up-one` for eu2, then
  `helper/prod/upgrade.sh --yes l0` with `ALLOW_NO_VALIDATOR=true` for eu1/eu3 —
  eu1 has no validator key).
- The section 4 fix is confirmed working in production: eu3 logs
  `requestMissingReferenced: fetching 1165 missing block(s)` and correctly falls
  through to the requester that actually holds them
  (`http://85.214.37.95:8082/getBlocksByHashList`). Diverged nodes can now
  obtain the fork-gap ancestors, so `shouldAdoptBranch` finally receives the
  other branch's tip as a candidate and the material-lead override engages
  (log: `branch reconciliation check: … adopt=true (material length lead 64709 → …)`).
- **The 0.6.41 rollout itself exposed two further defects** — see section 7.
  They are fixed in 0.6.42, which is what this tree builds.
- Test gate for 0.6.42: full `layer0-server` suite 230 tests → 1 failure
  (`PoSTest#testDutyProtectionAcrossRestart`, a slot-boundary race in the test
  that also fails on a clean `0.6.40` worktree) + 2 environmental
  `service is not ready` errors (`RewardService2Test`, `TokenTest`).
  `SyncForkTest#shorterCompetingBranchNeverReorgsConfirmedChain`, previously
  flaky ~10-25%, passed 8/8 in isolation plus both full runs after the fix.

## 6. Config knobs added

- `pos.forkOrderLengthLead` (int, default 128) — the reward-chain length lead
  required for the length-first order to override a vote supermajority, and
  (since 0.6.42) the symmetric maximum backward reorg a vote supermajority may
  justify.

## 7. Two follow-on defects found after the 0.6.41 rollout (fixed in 0.6.42)

### 7.1 A materially shorter branch could still roll the confirmed chain backward

Rolling eu1 onto the shorter branch (0.6.41 rollout, `08:05:59`):

```
branch reconciliation check: candidate=3 current=0 total=3 forkOrder=false → adopt=true
fork branch: adopting shorter justified canonical branch (incoming cl=64699 < tip cl=65139)
Reorg proceeding: winning chain (742) inputs fully local
```

`shouldAdoptBranch` compares each validator's **highest-slot attestation
embedded in each branch's blocks**. A branch embeds whatever its proposer
gossiped, so a lagging branch can hold every validator's "latest" slot merely by
including fresher attestations about the *other* branch — the tally is not
evidence that anyone endorses it. `connectRewardBlock` then honoured that tally
through the "shorter justified canonical branch" escape hatch, and eu1 rolled its
confirmed chain from `65139` back to `64699`; the 0.6.40 material-lead rule only
fired *afterwards* (`64699 → 65144`, a 1187-block reorg) and had to undo it.

There was a second, cheaper path to the same rollback: `ghostWinsForkChoice`
falls back to a **hash tie-break when both branches weigh the same**, so a
shorter sibling could win `haveNewBestChain` on a 50/50 coin. That is the
intermittent `SyncForkTest#shorterCompetingBranchNeverReorgsConfirmedChain`
failure (the test asserts exactly "confirmed chainlength must not go backwards").

**Fix**

- `GhostService.shouldAdoptBranch` refuses a candidate that is at least
  `pos.forkOrderLengthLead` blocks *behind* the current tip (the symmetric side
  of the existing `materialLead` rule), and refuses to decide at all when the
  current tip's ancestry walk stopped early — a broken walk yields an
  under-count, observed as a bare `current=0`, which makes any candidate look
  like a supermajority winner. Both checks run *after* `materialLead`, so
  forward convergence is unaffected.
- `BlockStoreService.connectRewardBlock` now additionally requires
  `shouldAdoptBranch` to agree before a **backward** reorg is applied: a
  shorter branch must win on stake supermajority, never on a GHOST hash
  tie-break. Anything shorter stays stored as an unconfirmed parallel branch.

### 7.2 Queue head-of-line livelock: the connect window never reached the rows above the tip

`processChainConnected` and `requestMissingReferenced` both selected the queue
with `… order by chainlength asc limit syncblocks`, then dropped the rows that
were already in the reward chain. On eu2 the head of that window was 1000/1000
connected rows while 5059 queued rows sat above the tip:

| eu2 `chainblockqueue` at 09:38 | rows |
| --- | --- |
| sub-tip (`chainlength <= tip 64708`) | 1721 (1720 of them already in `txreward`) |
| above the tip (the chain that would win fork choice) | 5059 |

Every pass pruned that dead prefix and returned (`selectChainblockqueue with
size 1000` with no following `saveChainConnected time`), so nothing above the
tip was ever connected or fetched — the node froze below its own tip, the batch
producer paused behind the "full" backlog, and the material-lead rule never even
saw a candidate to adopt.

**Fix**

- New store methods `selectChainblockqueueUnrewarded` / `…Connected`
  (`not exists` / `exists` against `txreward`), so the work window is built from
  rows that can still make progress, ascending — a parent is always offered
  before its child, and sub-tip rows that are *not* yet in the reward chain
  (fork-gap ancestors) are still kept.
- `processChainConnected` prunes connected rows on a separate bounded pass
  first, then works the unrewarded window; `requestMissingReferenced` and
  `BlockBatchService.connectQueueSaturated` use the unrewarded window too (the
  latter so dead rows can never report a permanently full backlog).
- Regression test: `StaleBacklogIT#testConnectedQueueDeadWeightNeverStarvesTheConnectWindow`
  — a rowless beacon behind a full prefix of connected rows must still be
  reconnected (fails on the pre-fix window).

