# ORDER chain reset — what happens to BIG

`helper/prod/prod-order.sh reset --yes` drops the `ordermatch` databases and
brings the chain up on a fresh genesis. This note explains how BIG survives and
how to prove it. Companion to `prod-order.sh`, `resync-order-node.md` and the
L0 runbook `reset.md`.

## What the reset touches

- **L0 is untouched.** `reset_db` drops only the `ordermatch` database on the
  shared postgres server; the L0 database, its ledger and the vault locks stay.
- **The ORDER ledger is replaced.** All L1 state (BIG UTXOs, orders,
  predictions, stake deposits) dies with the `DROP DATABASE`. The
  `bigtangle-*-ordermatch` Kafka topics are purged, so the old blocks cannot
  replay.
- **The fresh genesis carries the BIG ledger** by default
  (`ORDER_RESET_CARRYOVER=1`): the pre-reset unspent BIG outputs become the
  genesis coinbase distribution, so every holder keeps its exact balance.

## How existing BIG comes back

Two preservation modes exist:

1. **Genesis carry-over (default).** Before anything destructive, `reset`
   reads the unspent BIG ledger and writes
   `helper/prod/big-snapshots/ordermatch-big-<ts>.genesis.csv` (one row per
   holder address). That file is staged as
   `/data/ordermatch-genesis-carryover.csv` on every host and mounted read-only
   into the container as `BIGT_AI_GENESIS_L1_CARRYOVER_CSV`. The fresh genesis
   mints exactly those outputs, so the chain starts with the same ledger —
   **including later L1 transferees**, not just the original L0 depositors.

   Because the snapshot already contains the BIG minted from the L0 locks,
   the bridge must not mint them again. `reset` also writes
   `ordermatch-big-<ts>.peg-in-skip.txt` (every outpoint in the old `vault`
   table) and mounts it as
   `BRIDGE_PEG_IN_SKIP_OUTPOINTS_FILE`. Locks listed there are skipped; an
   outstanding lock that was never minted is not listed and still mints
   normally. A missing/unreadable skip list fails closed (no peg-in mints).

2. **Bridge re-mint (`ORDER_RESET_CARRYOVER=0`).** The older behaviour: the
   wiped store forgets every `vault` row, so `processPegInFromL0` re-mints each
   outstanding lock **to the L0 lock's original beneficiary**. This preserves
   depositors only; later transfers return to the depositor.

In both modes the old fixed peg-in is skipped (`ORDER_RESET_KEEP_BIG=0` forces
it). `init-setup` remains the explicit top-up.

## Snapshot and verification

`reset` is fail-closed about the ledger:

1. **Before** anything destructive it writes
   `helper/prod/big-snapshots/ordermatch-big-<ts>.csv` (address,sat + TOTAL),
   `.genesis.csv` (address,pubkey,value), `.peg-in-skip.txt`, and a `.sha256`
   for each. If the ledger cannot be read the reset aborts unless
   `ALLOW_SKIP_BIG_SNAPSHOT=true`.
2. The carry-over file and skip list are uploaded to every host **after the old
   containers stop** and verified by sha256. Overwriting them while a node is
   running would change the genesis it recomputes.
3. The new genesis is built from the identical file on every node. A node
   without it advertises a different genesis hash and every P2P handshake
   fails.
4. **After** `up`, reset waits up to `ORDER_RESET_VERIFY_SEC` (default 600 s)
   for the live total to reach the snapshot. With carry-over it additionally
   fails if any snapshot address is below its pre-reset balance (forcing
   per-address exactness); the default only warns and prints `big-report`.

Manual checks:

```bash
helper/prod/prod-order.sh big-snapshot      # read-only ledger + carry-over + skip list
helper/prod/prod-order.sh big-report [CSV]  # live total vs a snapshot
```

`ORDER_RESET_VERIFY_STRICT=true` makes reset fail when the ledger stays below
the snapshot.

## Limits

- **Transfers are preserved, but not the transfer history.** The fresh chain
  starts at genesis with the holder balances; it does not replay the old
  blocks. Orders, predictions and stake records are still lost and must be
  re-created.
- **Burned BIG stays burned.** A peg-out spends the L0 lock, so the lock is not
  in `getBalances` and its L1 BIG was already burned before the snapshot.
- **Carry-over is a genesis trust decision.** The operator asserts that the
  snapshot is the canonical ledger. Reset computes the per-address digest on
  every node and refuses to carry over unless all agree (node 0 is the source);
  `ALLOW_BIG_SNAPSHOT_DIVERGENCE=true` overrides and accepts node 0's ledger.
- **Unconfirmed BIG is not carried over.** The snapshot reads confirmed,
  unspent outputs. Let the chain confirm before resetting.
- **The carry-over replaces the bootstrap.** Do not also set
  `L1_BOOTSTRAP_PUBKEYS` for that reset; the script suppresses it. The
  snapshot must leave at least one validator with enough BIG to stake
  (`MIN_STAKE` is 32,000 BIG), or the chain cannot elect its first proposer.
- **The files must persist.** `/data/ordermatch-genesis-carryover.csv` and
  `/data/ordermatch-peg-in-skip.txt` are part of the chain's identity. A later
  `up`/`up-one` reuses them (or the live container env); deleting them makes a
  restart advertise a different genesis.
- **Recovering a failed reset.** Staging happens after the old containers stop
  and before the databases are dropped. If reset fails after staging, run
  `prod-order.sh up` (it reuses the staged files) rather than re-running
  `reset`: a re-run against already-emptied databases would snapshot 0 BIG and
  remove the carry-over inputs.

## Checklist

- [ ] All nodes healthy and on the same BIG total; note the snapshot path
      printed by `reset`.
- [ ] `prod-order.sh reset --yes` (default carry-over).
- [ ] Confirm the three files were staged and checksum-verified on every host.
- [ ] Stake the validators (`add-validator.sh register --chain order`).
- [ ] `prod-order.sh big-report` shows the live total and every address at or
      above the snapshot.
- [ ] Investigate any per-address drift before announcing the chain back.
