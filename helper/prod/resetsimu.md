# resetsimu.sh — local consensus-reset snapshot-history simulation

`helper/prod/resetsimu.sh` reads **production L0 data read-only**, builds a
local **consensus-reset snapshot history step by step**, and compares that
history with **production L1** so the two can be diffed.

It is a simulation/rehearsal tool, not a reset: it never drops a database,
never starts or stops a chain container, never writes to a node and never
touches Kafka. Every production query runs in a session that first executes
`SET default_transaction_read_only = on`, and the preflight refuses to
continue if the session is not read-only.

Related: `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`,
`plan/consensus-state-snapshot-history-compaction.md`.

## Usage

```bash
# Full simulation: prod read-only export -> local DB -> step history -> compare
helper/prod/resetsimu.sh

# Read-only prod export only, or re-run simulation/compare on an export
helper/prod/resetsimu.sh export [--dir DIR] [--window N]
helper/prod/resetsimu.sh simulate --dir DIR [--from-epoch N] [--to-epoch N] [--max-steps N]
helper/prod/resetsimu.sh compare  --dir DIR [--allow-no-overlap] [--json]

# Verify the L0 generation that prod L1 actually tracks (see below)
helper/prod/resetsimu.sh run --l0-dump SNAPSHOT.sql[.gz] --l0-max-chainlength N \
    --max-effective-balance N --dir DIR

# Synthetic end-to-end self-test (no prod, no docker)
helper/prod/resetsimu.sh selftest

# Drop the disposable local simulation database
helper/prod/resetsimu.sh down
```

Artifacts default to `helper/prod/reset-sim/<utc-timestamp>/` (gitignored):

| File | Contents |
|---|---|
| `l0/meta.tsv` | exported L0 confirmed tip, genesis hash, window, slots/epoch |
| `l0/blocks.tsv` | L0 block headers in the retained window (no bodies) |
| `l0/pos_state.tsv` | L0 consensus `pos_state` rows (casper/posvalidators/slotmap/...) |
| `l0/ckpt_bodies.tsv` | bodies of the retained checkpoint blocks (slot extraction) |
| `l0/chain.tsv` | full confirmed reward chain (chainlength, hash, prev) for the block sync |
| `l0/epochs.tsv` | confirmed epoch-boundary beacons (epoch, chainlength, hash, height, inserttime) |
| `l0/stake.tsv` | `stake_deposits` rows (active validator-set source for older epochs) |
| `l1/light_client.tsv` | prod L1 `bridge_light_client` rows (its L0 checkpoint history) |
| `MANIFEST.sha256` | checksums of the export |
| `history.tsv` / `history.jsonl` | the local step-by-step snapshot history |
| `compare.tsv` / `compare.json` | per-epoch local vs prod L1 comparison |
| `summary.txt` | verdict, generation, counts, exit code |

The same data is loaded into the disposable local PostgreSQL database
`resetsimu` on the local container `test-bigtai-postgres` when it is running
(`simu_meta`, `simu_blocks`, `simu_pos_state`, `simu_l1_light_client`,
`simu_snapshot_history`, `simu_compare`). Pass `--no-local-db` to stay
file-only.

## Block sync and what one simulation step is

The simulator **syncs the confirmed reward chain block by block**
(`l0/chain.tsv`, ascending chainlength) and emits one history step per
production interval: **every epoch boundary** (`chainlength % slotsPerEpoch ==
0`), i.e. one step per epoch of the chain (50,473 steps for prod L0 today),
not only the pruned `casper/ckpt_*` rows. When `chain.tsv` is absent (a
retained-window-only export) it falls back to the `casper/ckpt_*` rows.

Per step:

1. **Checkpoint** — the last synced reward block with
   `chainlength <= epoch * slotsPerEpoch` (the production epoch-boundary
   selector). `blocks_synced` records how many reward blocks the sync has
   consumed. The confirmed epoch-boundary beacon (`l0/epochs.tsv`) must have
   the same hash; a difference is noted (`boundary-beacon-differs`).
2. **Header** — height/blocktype from the exported headers or the boundary
   beacon; missing header defers in retained-window mode
   (`no-header-in-window`).
3. **Retained slot** — `slotmap/beacon_<slot>` when retained; otherwise the
   checkpoint body's compact `SlotData2` payload (version byte + slot, so v5
   production and v6 payloads both work); otherwise
   `(inserttime - 1532896109000) / slotIntervalMs` (default 12000 ms, checked
   against the retained slot when both exist). Missing slot defers
   (`no-retained-slot`).
4. **Active validator set** — `posvalidators/validators_<slotEpoch>_<hash>_chain`
   preferred, else `posvalidators/validators_<slotEpoch>`; for epochs whose
   snapshot was pruned it is derived from `stake_deposits` with the production
   `BridgeValidatorSetCommitment` rules (positive balance, not
   slashed/exiting/refund-lock, activated by the epoch, weight = capped
   effective balance). The cap (`MAX_EFFECTIVE_BALANCE`) and the minimum
   weight (`MIN_STAKE`) are **per-generation** parameters: they are recorded
   in `l0/meta.tsv` from `--max-effective-balance` / `--min-stake` (default
   32000000000000 / 0, the live L0 values; the pre-reset generations capped at
   32000000000). When the epoch predates a retained
   `leak/delta_<epoch>_<pubkey>` row (`v2:<prev>:<new>:<leaked>`), the export's
   tip balance is rolled back to the balance the validator held at that epoch
   before the weight is capped, so pruned epochs still reproduce the set they
   committed. Missing set defers (`no-validator-set`).
5. **Finality flags** — the retained `casper/ckpt_<epoch>` row when present,
   otherwise monotone finality below the highest retained finalized epoch
   (`finality-derived`).
6. **Canonical step** — the validator set is re-encoded with the production
   `BridgeValidatorSetCommitment` encoding (domain
   `bigtai/validator-set/v1`, sorted raw pubkeys, capped effective weights) and
   the step digest chains the canonical fields to the previous step digest
   (`BIGT-RESETSIMU-STEP-V1`).

Each step is persisted with `ok`/`defer`, `blocks_synced` and its note, so a
partially retained window is visible rather than silently hatched.

### Data blocks at epoch boundaries

Both chains carry data blocks beside the beacons (2027-01-02: L0 `layer0`
404,202 BEACON + 162 TRANSFER + 3 STAKE + 2 CROSSTANGLE + 1 INITIAL; L1
`social` 400,814 BEACON + 96 TRANSFER + 3 STAKE + 2 CROSSTANGLE + 1 INITIAL).
16 confirmed TRANSFER blocks in each chain sit on an epoch-boundary
`chainlength % 8 == 0` position. They are **not** in `txreward`, so they never
enter the reward chain: the step's checkpoint still comes from the reward
chain (`chain.tsv`), the boundary beacon still comes from `epochs.tsv`
(`blocktype = 'BLOCKTYPE_BEACON'`), and every step stays `ok` — 0 steps with a
non-beacon checkpoint in the 50,498-step L0 run and the 50,525-step social run.

If a data block ever became the epoch-boundary reward block, the step notes it
(`checkpoint-not-beacon:<type>` when the header is in the window,
`no-boundary-beacon` otherwise) instead of accepting it silently.

## Comparison with production L1

Prod L1's `bridge_light_client` `pos_state` service stores the L0 consensus
checkpoints it has applied (`history:L0:<epoch>:<checkpointHash>` plus
`current:L0` and `bootstrap:L0`). The comparator decodes those binary
`BridgeLightClientState` records and, for every reference epoch:

- matches on epoch (and detects a checkpoint that appears at another epoch as
  `epoch-mismatch`);
- compares the checkpoint hash and the canonical validator-set bytes exactly;
- reports `match`, `mismatch` (with `checkpoint` / `validator-set` diffs),
  `defer`, `ref-only` or `local-only`;
- compares the L1 bootstrap epoch-0 checkpoint (the L0 genesis L1 trusts) with
  the exported L0 genesis (`generation=MATCH|MISMATCH|UNKNOWN`);
- verifies the **final result**: the last local `ok` step (epoch, checkpoint,
  canonical validator set) against prod L1's `current:L0` state
  (`final_result=MATCH|MISMATCH|UNAVAILABLE`), alongside the chained
  `local_history_digest`.

When the generation differs, overlapping epochs are reported as
`generation-mismatch` instead of `mismatch`.

Exit codes: `0` all overlapping epochs match; `1` mismatch; `2` no epoch in
common unless `--allow-no-overlap`; `3` usage or preflight failure.

## Verifying the L0 generation that L1 tracks (`--l0-dump`)

L1's bridge light client pins the L0 genesis it was bootstrapped on. When that
is not the live L0 genesis (a fresh-genesis cut on L0 without a matching L1
re-bootstrap), the current-chain run cannot match by construction. `--l0-dump`
runs the same simulation against a **snapshot of the generation L1 tracks**
instead of live L0, so the L1 reference itself is checked:

```bash
# import a dump into the local container (read-only w.r.t. prod), export,
# simulate, compare against prod L1. --l0-max-chainlength 183 keeps epochs
# 1..22 (prod L1's current epoch); 32000000000 is that generation's stake cap.
helper/prod/resetsimu.sh run \
    --l0-dump /path/to/layer0-fresh-<ts>.sql.gz \
    --l0-max-chainlength 183 \
    --max-effective-balance 32000000000 \
    --dir helper/prod/reset-sim/f404-gen --no-local-db
```

`--l0-dump` accepts a `pg_dump` custom archive (optionally `.gz`), a plain-SQL
snapshot, or a filtered plain-SQL extract of one, and imports it into the
local database `resetsimu_l0src` on `test-bigtai-postgres`; L1 stays prod
read-only. `--l0-max-chainlength N` truncates the imported source at `N` so the
local head lands on the epoch L1 last recorded. A gzipped plain-SQL snapshot
(`.sql.gz`) is decompressed before import: until 2027-01-02 that path
`grep`-ed the still-gzipped bytes, imported nothing, and failed at the
truncate step with `relation "blocks" does not exist`.

## Self-test

`helper/prod/resetsimu.sh selftest` builds a synthetic export and verifies:
the positive case (3 steps, MATCH, with epoch 3 forced onto the
stake-derived validator-set path and a post-epoch leak delta that must be
rolled back), a tampered L1 validator set (MISMATCH, exit 1), a reference
from another generation (NO-OVERLAP, exit 2) and determinism (two independent
simulations of the same export must produce byte-identical `history.tsv`,
`history.jsonl` and `history_sets.tsv`). It needs neither prod nor docker and
is the regression gate for the script.

## Multi-node determinism drill

The simulator is offline: it has no P2P, no votes and no live finality, so a
"5-node" run only tests **determinism across independent nodes**, not
consensus. It is still worth running after a change to the step or validator
set rules, because it is the reset-history form of the plan's "identical root
on two independent stores" criterion:

```bash
# 5 independent workspaces (hard-linked export, no prod access) and 5
# independent local databases
SRC=helper/prod/reset-sim/<export>
for i in 1 2 3 4 5; do
  mkdir -p helper/prod/reset-sim/nodes5/node$i
  cp -al $SRC/l0 $SRC/l1 $SRC/MANIFEST.sha256 helper/prod/reset-sim/nodes5/node$i/
  RESETSIMU_LOCAL_DB=resetsimu_node$i helper/prod/resetsimu.sh simulate \
      --dir helper/prod/reset-sim/nodes5/node$i
done
```

Result on 2027-01-02 (export `20270102T092952Z`, prod L0 chainlength 403,987):
all five nodes produced 50,498 steps, all `ok`, identical `history.tsv`
(`5e91eae9…`), identical `history_sets.tsv` (`99d501c9…`), identical head
epoch 50498 and identical chained head digest `b2b92d25…`; the five local
databases `resetsimu_node1..5` agreed on row count (50,498) and head digest.

What this drill does **not** cover: peer gossip, fork choice, epoch/election,
snapshot vote collection and QC, floor-advance races, Kafka fan-out and DB
contention. Those need the live 5-node mesh (`helper/fulltest/testnodes.sh`)
and the prod drills (`helper/fulltest/fault-drill-5.sh`,
`seed-outage-drill.sh`, `leak-drill-5.sh`).

## Current production observation (2027-01-02)

Running against prod on 2027-01-02 (`s2001.bigt.ai`) produces two results.

**Live L0 chain (genesis `6cbfd401…`, started 2026-12-24):**

- full-sync local L0 history: 403,792 reward blocks synced, 50,474 epoch
  steps, all `ok`, every step with the same canonical validator set
  (3 validators, digest `a0c6fe4d…`, total weight 98,999,997,000), local head
  epoch 50474 checkpoint `a7039a9f…`;
- prod L1 light client: history epochs 12/15/20/21/22, bootstrap L0 genesis
  `f404fc2e…`, current epoch 22 checkpoint `8b1df148…`;
- therefore `generation=MISMATCH`, overlapping epochs reported as
  `generation-mismatch`, `final_result=MISMATCH` (exit 1).

**Which L1 chains record the L0 reference:** only ORDER. Pointing the
simulation at L1 SOCIAL (`RESETSIMU_L1_DB=social`, 2027-01-02) exports the L0
reward chain and epoch beacons, simulates every step `ok`, and reads **0**
`bridge_light_client` rows: SOCIAL has no bridge light client service, so there
is no stored L0 checkpoint to compare with. That run ends `NO-OVERLAP`
(`generation=UNKNOWN`, `final_result=UNAVAILABLE`, `matched=0`), i.e. nothing
is verified and nothing is reported as a mismatch. Verifying SOCIAL's L0
history would first need the light client (or another recorded L0 checkpoint
source) on that chain.

| L1 SOCIAL run (2027-01-02) | Value |
|---|---|
| reward blocks synced | 404,757 (`l0_max_chainlength`) |
| epoch beacons / simulated steps | 50,594 (`local_ok=50594`, `local_deferred=0`) |
| local head | epoch 50,594, checkpoint `2b67e5b0…`, validator digest `a0c6fe4d…` |
| history digest | `6cbd3757…` |
| reference rows read from prod `l0-pg/social` | 0 (`bridge_light_client` empty) |
| verdict | `NO-OVERLAP` (exit 0 with `--allow-no-overlap`, else 2) |

The numbers grow with the live L0 chain; an earlier run the same day reported
404,203 blocks / 50,525 steps.

### L1 ORDER run (2027-01-02)

L1 ORDER is the one chain that records an L0 reference, so it is the only L1
run that can end in a verdict. Two runs on 2027-01-02 bracket the production
state:

**A. Against the live L0 chain (genesis `6cbfd401…`), default flags.**

| L1 ORDER run, live L0 identity (export `20270102T151801Z`) | Value |
|---|---|
| L0 confirmed tip / window start | chainlength 405,673 / 397,481 |
| exported rows | 405,673 reward blocks, 50,709 epoch beacons, 8,193 window headers, 253 `pos_state` rows, 12 L1 light-client rows |
| reward blocks synced | 405,674 |
| simulated steps | 50,709 (`local_ok=50709`, `local_deferred=0`) |
| local head | epoch 50,709, checkpoint `b772755c…`, validator digest `a0c6fe4d…` |
| history digest | `6cd85d1a…` |
| reference rows read from prod `l0-pg/ordermatch` | 5 (`bridge_light_client`), bootstrap `f404fc2e…`, current epoch 22 checkpoint `8b1df148…` |
| compare | `matched=0 mismatched=5 local-only=50704 ref-only=0` |
| verdict | `MISMATCH`, `generation=MISMATCH` (exit 1) |

Every simulated step is `ok`, so the simulation itself is healthy; the verdict
is a **generation** mismatch. Prod ORDER's bridge light client is pinned to the
previous L0 generation and stopped at its epoch 22, so no epoch number in the
reference can correspond to an epoch of the live chain.

**B. Against ORDER's own generation (`f404fc2e…`), `--l0-dump`.**

`--l0-dump /root/backups/layer0-fresh-s2001-20261226T101439Z.sql.gz
--l0-max-chainlength 183 --max-effective-balance 32000000000` (artifacts under
`helper/prod/reset-sim/f404-gen-20270102T1521Z/20270102T152105Z`):

| L1 ORDER run, reference generation | Value |
|---|---|
| exported rows | 183 reward blocks, 22 epoch beacons, 184 window headers, 260,722 `pos_state` rows, 12 L1 light-client rows |
| simulated steps | 22 (`local_ok=22`, `local_deferred=0`) |
| local head | epoch 22, checkpoint `8b1df148…`, history digest `a2d7afde…` |
| compare | `matched=5 mismatched=0 local-only=17 ref-only=0` |
| verdict | `MATCH`, `generation=MATCH`, `final_result=MATCH` (exit 0) |

The simulator reproduces ORDER's stored L0 history byte-for-byte (checkpoint
hashes and canonical validator-set bytes for epochs 12/15/20/21/22). So the
live run's mismatch is a production **state** issue, not a model difference:
ORDER's light client has not been re-bootstrapped on the current L0
generation. Closing it is the `helper/prod/reset-order.md` re-cut/re-bootstrap,
an operator action; the ORDER snapshot path itself (plan §16.36/§16.37: module
selection, manifest coverage, import round trip, restart preflight gate) is
verified by `OrderSnapshotStateDbTest` and `OrderSnapshotImportRoundTripDbTest`.

SOCIAL's own group state is chain-derived (plan R6a, §16.35, 2027-01-02):
`social_group_ops` is an Include/full-state log of the accepted `social.group*`
records of confirmed blocks (keyed `(blockhash, txindex)`, positioned by
`chainlength`), the `social_groups`/`social_group_members` tables are its
Derived-recompute projection, and the log is written at block confirmation
(`SocialGroupConfirmation`, a `BlockConfirmationExtension`), never at admission.
So every node derives the same group state from the same blocks and a reset
snapshot carries the log and rebuilds the projection from it. The simulator
still does not simulate group state (it rebuilds the reward chain only);
`l1-social-server` `SocialGroupSnapshotDbTest` (7 tests, local PostgreSQL) and
servercore `BlockConfirmationExtensionDispatchTest` (3 tests) pin the
classification, the collected log, the import + rebuild round trip and the
confirmation semantics.

### Pruned ratio (measured 2027-01-02)

How much of each chain the reset's pruning window removes, measured read-only
on prod (`pg_database_size`, `pg_total_relation_size`, `sum(octet_length(block))`,
`avg(pg_column_size(blocks) - pg_column_size(block))`, `txreward` rows):

| Metric | L1 SOCIAL (`l0-pg/social`) | L0 (`l0eu-pg/layer0`) |
|---|---|---|
| database total | 3,317 MiB (3,478,060,055 B) | 3,439 MiB (3,606,281,239 B) |
| `blocks` (total / table / index) | 3,156 / 3,030 / 126 MiB | 3,253 / 3,102 / 151 MiB |
| `blocks` rows | 401,509 | 414,414 |
| block **bodies** | 2,648 MiB = **79.8%** of the DB | 2,697 MiB = **78.4%** of the DB |
| prunable bodies (`BLOCKTYPE_BEACON` + `TRANSFER`, what `pruneBlockBytes` blanks) | 2,648.3 MiB = **99.998%** of body bytes | 2,697.3 MiB = **99.978%** |
| already blanked today | **0** rows (prod runs `full`, not `fullpruned`) | **0** rows |
| mean beacon body / row without body | 6,904 B / 199 B | 6,826 B / 199 B |
| `txreward` | 150 MiB / 401,281 rows (391 B/row) | 166 MiB / 410,558 rows (424 B/row) |
| chainlengths (span) | 401,280 (62.60 days) | 404,760 (62.64 days) |
| chainlength rate | **6,410 / day** | **6,462 / day** |
| R15 window keep (`W_CONFIRMED` 4,688 + 1,024 cadence slack = 5,712) | **1.42%** of chainlengths | **1.41%** |
| pruned at steady state (rows = body bytes) | **98.58%** | **98.59%** |
| retained bodies / retained `txreward` | 38.7 MiB / 2.1 MiB | 39.4 MiB / 2.4 MiB |
| **pruned ratio of the whole DB** (steady state ~58 MiB vs 3,317 MiB) | **~98.3%** (57x smaller) | **~98.3%** (59x smaller) |
| retained window covers | 21.4 h (`W_CONFIRMED` alone: 17.6 h) | 21.2 h (17.4 h) |

So today's pruned ratio is **0%** (nothing is blanked in prod: `pruneBlockBytes`
only runs in `fullpruned` server mode and only for confirmed
`BLOCKTYPE_BEACON`/`BLOCKTYPE_TRANSFER` bodies, and pruning bodies without the
snapshot mechanism would break validation/sync). At the reset's steady state
the same numbers mean **98.6% of chainlengths and 98.6% of block-body bytes are
gone, and the database drops from ~3.3 GiB to ~58 MiB**; the retained ~5,712
chainlengths are the R15 window plus one snapshot interval, and pre-window
`blocks` header rows and `txreward` rows are deleted (R20/B23) rather than
blanked. Steady-state sum for SOCIAL: 38.7 MiB bodies + 1.8 MiB `blocks` index +
2.1 MiB `txreward` + ~12 MiB snapshot artifact + ~2.4 MiB other `pos_state`
state.

**The generation L1 actually tracks (genesis `f404fc2e…`, snapshot
`/root/backups/layer0-fresh-s2001-20261226T101439Z.sql.gz`, chainlength
2060):** with `--l0-dump` and `--l0-max-chainlength 183`,
`--max-effective-balance 32000000000` the same simulation reproduces the L1
reference exactly:

- 183 reward blocks synced, 22 epoch steps, all `ok`;
- `generation=MATCH`, epochs 12/15/20/21/22 `matched=5 mismatched=0`
  (checkpoint hashes and canonical validator-set bytes identical, weights
  32,000,000,000 each);
- `final_result=MATCH` against prod L1 `current:L0` (epoch 22, checkpoint
  `8b1df148…`), exit 0.

So the simulator reproduces prod L1's stored L0 history bit-for-bit for the
generation L1 pins; the remaining difference is a **production state** issue,
not a model difference: L1's bridge light client has not been re-bootstrapped
on the current L0 generation (it also stopped at epoch 22 of a 257-epoch
chain). Fixing that is an L1 re-cut/re-bootstrap per
`helper/prod/reset-order.md`, which is an operator action.
