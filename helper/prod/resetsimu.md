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
local head lands on the epoch L1 last recorded.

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
simulation at L1 SOCIAL (`RESETSIMU_L1_DB=social`, 2027-01-02) exports 404,203
reward blocks and 50,525 epoch beacons, simulates 50,525 steps all `ok`, and
reads **0** `bridge_light_client` rows: SOCIAL has no bridge light client
service, so there is no stored L0 checkpoint to compare with. That run ends
`NO-OVERLAP` (exit 2), `generation=UNKNOWN`, `final_result=UNAVAILABLE` —
nothing is verified, and nothing is reported as a mismatch. Verifying SOCIAL's
L0 history would first need the light client (or another recorded L0 checkpoint
source) on that chain.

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
