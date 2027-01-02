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
   effective balance). Missing set defers (`no-validator-set`).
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

## Self-test

`helper/prod/resetsimu.sh selftest` builds a synthetic export and verifies:
the positive case (3 steps, MATCH), a tampered L1 validator set (MISMATCH,
exit 1) and a reference from another generation (NO-OVERLAP, exit 2). It needs
neither prod nor docker and is the regression gate for the script.

## Current production observation (2027-01-02)

Running against prod on 2027-01-02 (`s2001.bigt.ai`) produces:

- full-sync local L0 history: 403,785 reward blocks synced, 50,473 epoch
  steps, all `ok`, every step with the same canonical validator set
  (3 validators, digest `a0c6fe4d…`, total weight 98,999,997,000), local head
  epoch 50472/50473;
- prod L1 light client: history epochs 12/15/20/21/22, bootstrap L0 genesis
  `f404fc2e…`, current epoch 22;
- prod L0 genesis `6cbfd401…` → `generation=MISMATCH`, overlapping epochs
  reported as `generation-mismatch`, `final_result=MISMATCH` (exit 1).

So the current L1 light client is pinned to a different L0 generation than the
live L0 chain; its stored L0 checkpoint history cannot be compared with the
live L0 data until L1 is re-cut/rebootstrapped against the current L0
generation (see `helper/prod/reset-order.md`). Once L1 records checkpoints of
this L0 generation, the same run compares them directly.
