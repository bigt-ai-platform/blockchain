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
- **The fresh genesis mints the L1 bootstrap only** (`L1_BOOTSTRAP_PUBKEYS`,
  33,000 BIG each) — enough for the first validators to stake and propose.

## How existing BIG comes back

BIG on ORDER is backed by L0 vault locks. The bridge's
`processPegInFromL0` polls L0 `getBalances` for the vault address and mints
every **outstanding** ordermatch lock that the L1 store has not recorded yet.
A reset empties that store, so after the fresh chain can confirm blocks the
watcher re-mints every pre-reset lock **to its original beneficiary**.

That is why `reset` no longer creates the old fixed peg-in by default: the
locks already exist, and a second peg-in would double the L1 supply while
draining the L0 wallet. The fixed peg-in still runs when there is nothing to
restore (a first deploy) or when `ORDER_RESET_KEEP_BIG=0`.

## Snapshot and verification

`reset` is fail-closed about the ledger:

1. **Before** anything destructive it writes
   `helper/prod/big-snapshots/ordermatch-big-<ts>.csv` (address,sat + TOTAL)
   plus a `.sha256`. If the ledger cannot be read the reset aborts unless
   `ALLOW_SKIP_BIG_SNAPSHOT=true`.
2. It skips the new peg-in when the snapshot shows BIG and the bridge can sign
   the re-mint (bridge active + issuance key present).
3. **After** `up`, once a validator is active, it waits up to
   `ORDER_RESET_VERIFY_SEC` (default 600 s) for the live total to reach the
   snapshot, then prints per-address drift.

Manual checks:

```bash
helper/prod/prod-order.sh big-snapshot      # read-only ledger snapshot
helper/prod/prod-order.sh big-report [CSV]  # live total vs a snapshot
```

`ORDER_RESET_VERIFY_STRICT=true` makes reset fail when the total stays below
the snapshot; the default warns and prints the `big-report` command.

## Limits

- **Ownership reverts to the depositor.** A re-mint pays the L0 lock's
  beneficiary, not the address that held the BIG after L1 transfers. If BIG
  moved between holders before the reset, the original depositor is made whole
  and the transferee is not. Exact holder preservation needs a signed
  carry-over snapshot (not implemented).
- **Burned BIG stays burned.** A peg-out spends the L0 lock, so it is not
  re-minted; the corresponding L1 BIG was burned before the reset.
- **Stake/orders/predictions are not recovered** — only BIG balances.
- The genesis bootstrap is minted again on the fresh chain; it replaces (not
  duplicates) the bootstrap the old chain held.

## Checklist

- [ ] Reset from a healthy or explicitly accepted state; note the snapshot path
      printed by `reset`.
- [ ] `prod-order.sh status` healthy on every node.
- [ ] Stake the validators (`add-validator.sh register --chain order`).
- [ ] `prod-order.sh big-report` shows the live total at/above the snapshot.
- [ ] Investigate any per-address drift before announcing the chain back.
