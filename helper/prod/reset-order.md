# ORDER chain reset — what happens to BIG

`helper/prod/prod-order.sh reset --yes` drops the `ordermatch` databases and
brings the chain up on a fresh genesis. This note explains how BIG survives and
how to prove it. Companion to `prod-order.sh`, `resync-order-node.md` and the
L0 runbook `reset.md`.

## What the reset touches

- **L0 is untouched.** `reset_db` drops only the `ordermatch` database on the
  shared postgres server; the L0 database, its ledger and the vault locks stay.
  **This script now refuses to run while the light-client bridge is enabled**
  (2026-12-26 review): an L1-only reset lets carried-over locks mint again on
  the fresh chain and leaves L0's stored `ordermatch` bootstrap pointing at
  the old genesis, so L0 rejects every later anchor from the new chain (and a
  resyncing L0 node reaches a different verdict). Reset L0 and ORDER together
  and supply the new ORDER bootstrap to L0 as part of that fresh cut; only
  then set `ORDER_RESET_WITH_L0=true` to acknowledge the coordinated reset.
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

## All-UTXO and token-creation carry-over (`prod-order-reset.sh`)

`prod-order.sh reset` only carries BIG. `helper/prod/prod-order-reset.sh`
extends the reset to every non-BIG token and every confirmed unspent token
output while still delegating BIG to the genesis carry-over above.

```bash
# 1. Read-only snapshot + full preflight (keys, domains, fee funding) before
#    anything is destroyed. Equivalent to the start of `reset`.
helper/prod/prod-order-reset.sh snapshot

# 2. Destructive reset + post-reset staking + token recreation + verification.
ORDER_RESET_SIGNER_KEYS="/path/issuer.json:/path/root-domain.json" \
ORDER_RESET_FEE_KEY="/path/fee-wallet.json" \
IMAGE_TAG=<tag> \
helper/prod/prod-order-reset.sh reset --yes

# Resume/verify after a partial run (the snapshot directory is retained):
helper/prod/prod-order-reset.sh carryover --snapshot-dir <dir>
helper/prod/prod-order-reset.sh verify    --snapshot-dir <dir>
```

What it snapshots from node 0 **before** the drop (and compares across every
node, refusing divergence unless `ALLOW_TOKEN_SNAPSHOT_DIVERGENCE=true`):

- latest confirmed `tokens` row + raw block bytes per tokenid, so the new
  creation block preserves token metadata, key-values, domain, sign number,
  type/stop/decimals/classification;
- all historical token blockhash → tokenid rows for domain-parent remapping;
- `multisignaddress` rows for every confirmed token block;
- every confirmed, unspent non-BIG `outputs` row (tokenid, scriptBytes, amount).

After the reset the script:

1. waits for a confirmed BEACON (the chain must have an active validator),
   staking via `genesis5.sh order stake` when the topology matches
   `genesis5.env` (`ORDER_RESET_STAKE_AFTER=auto`);
2. recreates each token as an index-0 `BLOCKTYPE_TOKEN_CREATION` block, parent
   domain tokens first, with exactly the old UTXO scripts/amounts as tx0
   outputs. Each block is signed by the tokenid key plus a domain-authority key
   (root `permissionDomainname` key, or a preserved parent-domain multisign
   key) and pays one `ORDER_FEE_DEFAULT` BIG fee from `ORDER_RESET_FEE_KEY`;
3. waits for each token to confirm before creating its children, then compares
   the exact non-BIG UTXO multiset (tokenid, scriptBytes, amount) and tokenid
   set with the snapshot.

Key requirements:

- `ORDER_RESET_SIGNER_KEYS` must contain the issuer private key for every
  tokenid, one root-domain permission key for root-domain tokens (or a parent
  domain signer for sub-domains), and enough BIG to pay one fee per token
  (unless `ORDER_RESET_FEE_KEY` is set separately).
- Token identity is preserved (same tokenid, same multisign/domain authority),
  but token creation transaction hashes/blocks differ on the fresh chain; a
  token with current supply 0 is recreated with amount 0 and a zero-value
  placeholder output.
- Orders, predictions, stake records, contract/EVM state, stablecoin policies
  and security actions are **not** carried over by this script; back those up
  separately before using it. Unconfirmed UTXOs are not carried over.

## Checklist

- [ ] All nodes healthy and on the same BIG total; note the snapshot path
      printed by `reset`.
- [ ] `prod-order.sh reset --yes` (default carry-over).
- [ ] Confirm the three files were staged and checksum-verified on every host.
- [ ] Bridge light client (2026-12-24 review): the fresh ORDER genesis enables
      the light client (`OrderMatchL1Params`), so every node needs L0's
      bootstrap spec, identical everywhere:
      `BRIDGE_BOOTSTRAP_STATES=L0=0:<L0 genesis hash>:<L0 validator set hex>`
      (the spec is `getBridgeBootstrapState` on L0, `{"text": "0:<hash>:<set>"}`),
      and L0 needs `ordermatch=0:<ORDER genesis hash>:<ORDER set>` **only as
      part of a fresh L0 cut**. Never change L0's stored `ordermatch` bootstrap
      on a running L0 that has accepted anchors: `loadSnapshotStates` then puts
      two different epoch-0 checkpoints in front of the same history, so L0
      rejects later anchors and a node syncing from scratch disagrees with a
      long-running one. Bootstrap states are handshake facts, not part of the
      genesis hash, so they can be added after the cut; without them the bridge
      fails closed and a mismatch between nodes breaks the handshake. ORDER
      also needs `anchor.l0Url`/`anchor.l0Urls` pointing at the fresh L0.
- [ ] Every node must run the `SlotDataCodec` v5 image: a version-4 store is
      refused by the replay preflight, so the ORDER chain is re-cut from genesis
      rather than upgraded.
- [ ] Stake the validators (`add-validator.sh register --chain order`).
- [ ] `prod-order.sh big-report` shows the live total and every address at or
      above the snapshot.
- [ ] Run the bridge drill (lock, mint, burn, anchor, release) before opening
      the bridge: see `plan/verification/2026-12-25-bridge-review/README.md`.
      Every node must run the identical image; the fresh genesis fixes one
      distinct vault script per chain (duplicate/malformed scripts fail
      startup), rejects vault spends outside a valid `VaultReleaseInfo`, and
      counts only votes with a valid bridge sidecar on light-client chains.
      The same fresh image also enforces the sixth-pass rules from block 0:
      the recent-start window is relative to the branch's latest light-client
      state, standalone updates use the confirmation verifier, the active
      validator set is capped at 64 with a deterministic queue, unreadable
      sidecar data defers, and vault release submissions are serialized per
      vault.
      For C4 custody, each L0 operator gets one vault private key
      (`BRIDGE_VAULT_OPERATOR_PRIKEYS`, per-host CSV) and the L0 operator API
      bases in `BRIDGE_VAULT_OPERATOR_URLS`; a node holding the full threshold
      key list refuses startup (never set `bridge.allowColocatedVaultKeys=true`
      in production). Run the README's preflight and negative checks before
      opening traffic.
- [ ] Investigate any per-address drift before announcing the chain back.


---

## Fresh-chain duty migration

A fresh ORDER seed has `activatedEpoch=0 <= chainEpoch`, so
`ValidatorDutyService` refuses its first vote and the chain never finalizes
until it holds a duty guard row. `prod-order.sh reset --yes` now passes
`-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0` to every
node for the first start. If starting a freshly cut chain manually, export
`ORDER_DUTY_MIGRATE_ARGS="-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0"`
(pair it with `BRIDGE_BOOTSTRAP_STATES=L0=0:<L0 hash>:<L0 set>`). Remove both
properties once each seed has logged its first migration WARN and holds a
guard row; never leave floor 0 configured on an established chain.
