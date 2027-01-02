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

## What one simulation step is

1. **Checkpoint** — `casper/ckpt_<epoch>` from prod L0 `pos_state`
   (`<hash>,<justified>,<finalized>`). Epochs are walked in ascending order.
2. **Header** — the checkpoint block from the exported header window
   (chainlength, height, blocktype). A checkpoint whose header is missing from
   the window defers (`no-header-in-window`).
3. **Retained slot** — inverted from `slotmap/beacon_<slot>` when present;
   otherwise parsed from the checkpoint body's compact `SlotData2` payload
   (the simulation reads the version byte + slot only, so v5 production
   payloads and v6 payloads both work). Missing slot defers
   (`no-retained-slot`).
4. **Active validator set** — `posvalidators/validators_<slotEpoch>_<hash>_chain`
   preferred, else `posvalidators/validators_<slotEpoch>`, decoded from the
   production ASCII snapshot (`pubkey:amount:...`). Missing set defers
   (`no-validator-set`, which is expected for an epoch that is not finalized
   yet).
5. **Canonical step** — the validator set is re-encoded with the production
   `BridgeValidatorSetCommitment` encoding (domain
   `bigtai/validator-set/v1`, sorted raw pubkeys, capped effective weights) and
   the step digest chains the canonical fields to the previous step digest
   (`BIGT-RESETSIMU-STEP-V1`).

Each step is persisted with `ok`/`defer` and its note, so a partially retained
window is visible rather than silently hatched.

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
  the exported L0 genesis (`generation=MATCH|MISMATCH|UNKNOWN`).

Exit codes: `0` all overlapping epochs match; `1` mismatch; `2` no epoch in
common (for example L1 tracks another L0 generation) unless
`--allow-no-overlap`; `3` usage or preflight failure.

## Self-test

`helper/prod/resetsimu.sh selftest` builds a synthetic export and verifies:
the positive case (3 steps, MATCH), a tampered L1 validator set (MISMATCH,
exit 1) and a reference from another generation (NO-OVERLAP, exit 2). It needs
neither prod nor docker and is the regression gate for the script.

## Current production observation (2027-01-02)

Running against prod on 2027-01-02 (`s2001.bigt.ai`) produces:

- local L0 history: 2 `ok` steps (epochs 50452/50453, 3 validators, canonical
  set digest `a0c6fe4d…`, total effective weight 98,999,997,000) and 1 `defer`
  step (epoch 50454 not finalized yet, no validator set);
- prod L1 light client: history epochs 12/15/20/21/22, bootstrap L0 genesis
  `f404fc2e…`, current epoch 22;
- prod L0 genesis `6cbfd401…` → `generation=MISMATCH`, `verdict=NO-OVERLAP`
  (exit 2).

So the current L1 light client is pinned to a different L0 generation than the
live L0 chain; its stored L0 checkpoint history cannot be compared with the
live L0 data until L1 is re-cut/rebootstrapped against the current L0
generation (see `helper/prod/reset-order.md`). Once L1 records checkpoints of
this L0 generation, the same run compares them directly.
