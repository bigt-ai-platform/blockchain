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

- Root-cause fix 0.6.39 and the 0.6.40 material-lead override are built, pushed
  to `ghcr.io/bigt-ai-platform/layer0-server:{0.6.39,0.6.40}`, and deployed to
  all three nodes via `helper/prod/prod.sh up-one` (idx 2, 1, 0). All nodes are
  on `0.6.40`, readiness OK, no crash-looping.
- The 0.6.40 change compiles cleanly. The fork-specific integration tests
  (`ParallelBranchReconcileTest`, `PosConsensusHardeningTest`) require a local
  postgres on :5432 and could not be executed in this environment; they should be
  run in CI before relying on 0.6.40 for future convergence behavior.
- **Section 4 fix (batch-fetch fall-through) is applied in the working tree but
  not yet built or deployed.** It must ship before `pos.forkOrderLengthLead` can
  ever engage on `eu1`/`eu2`, because the diverged nodes have to obtain `eu3`'s
  fork-gap ancestors before `shouldAdoptBranch` gets a candidate.
- **Remaining:** deploy the section 4 fix to `eu1`/`eu2`, let sync converge, then
  verify `max(chainlength)` rises past 64695 on both. If it still does not, a
  manual resync onto the authoritative (longer) chain remains the fallback.

## 6. Config knobs added

- `pos.forkOrderLengthLead` (int, default 128) — the reward-chain length lead
  required for the length-first order to override a vote supermajority.
