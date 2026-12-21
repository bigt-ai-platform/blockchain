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

## All-UTXO and token-creation carry-over (`prod-reset.sh --chain l1-order`)

`prod-order.sh reset` only carries BIG. `helper/prod/prod-reset.sh`
extends the reset to every non-BIG token and every confirmed unspent token
output while still delegating BIG to the genesis carry-over above. The script
defaults to `--chain l1-order`; pass `--chain l0` (or positional `l0`) for the
L0 settlement chain (see the L0 section below).

```bash
# 1. Read-only snapshot + full preflight (keys, domains, fee funding) before
#    anything is destroyed. Equivalent to the start of `reset`.
helper/prod/prod-reset.sh snapshot

# 2. Destructive reset + post-reset staking + token recreation + verification.
ORDER_RESET_SIGNER_KEYS="/path/issuer.json:/path/root-domain.json" \
ORDER_RESET_FEE_KEY="/path/fee-wallet.json" \
IMAGE_TAG=<tag> \
helper/prod/prod-reset.sh reset --yes

# Resume/verify after a partial run (the snapshot directory is retained):
helper/prod/prod-reset.sh carryover --snapshot-dir <dir>
helper/prod/prod-reset.sh verify    --snapshot-dir <dir>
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

## Local rehearsal of the production reset (`prod-reset.sh prod|test`)

`prod-reset.sh` also takes an input parameter selecting the data source
and runs the carry-over against **one local `l1-order-server`** built from the
local working tree, without touching production:

```bash
# Read PRODUCTION order snapshot READ-ONLY, copy the BIG ledger + token
# snapshot to this machine, boot one local l1-order node with that data as the
# fresh genesis carry-over, recreate all tokens locally, and verify locally.
helper/prod/prod-reset.sh prod

# Same thing with a local snapshot instead of talking to production (default).
# With no command at all the script runs this `test` form. With no
# --snapshot-dir it is an empty-chain smoke test; with an existing snapshot
# directory it replays that snapshot locally.
helper/prod/prod-reset.sh
helper/prod/prod-reset.sh test
helper/prod/prod-reset.sh test --snapshot-dir <snapshot-dir>

# Long form for scripts:
helper/prod/prod-reset.sh local-test --source prod
helper/prod/prod-reset.sh local-test --source test

# Stop the local node and drop the local test database (snapshots are kept):
helper/prod/prod-reset.sh local-test-down
```

What `local-test` does:

1. `SOURCE=prod` uses the same read-only snapshot code as `snapshot` (token
   metadata, exact non-BIG UTXOs, old genesis) plus the confirmed BIG ledger
   and L0 vault skip list from production node 0. Production is never written.
   `SOURCE=test` uses `--snapshot-dir DIR` when given, otherwise creates an
   empty snapshot for a chain/reset smoke test.
2. Starts a dedicated local Postgres (`order-reset-local-pg`, port
   `ORDER_RESET_LOCAL_PG_PORT`, default 55433) and recreates a fresh local
   `ordermatch_reset_local` database.
3. Writes `local-genesis-carryover.csv` (the prod BIG ledger addresses, plus a
   local-only validator/fee funding row) and starts **one** `l1-order-server`
   from the newest `l1-order-server/target/*-exec.jar` (or
   `ORDER_RESET_LOCAL_JAR`; `ORDER_RESET_BUILD=1` rebuilds it with Maven).
   The local node is a single genesis-bootstrap validator using
   `helper/test/wallet/l1-validator.json` (`GENESIS_VALIDATORS` +
   `POS_VALIDATOR_KEY`), with Kafka disabled.
4. Waits for the local BEACON, reads the new local genesis hash, and runs the
   same `OrderTokenCarryoverTool` preflight/carryover/verify flow used by the
   real reset against `http://127.0.0.1:${ORDER_RESET_LOCAL_PORT}`. The local
   validator wallet is the default fee wallet (`ORDER_RESET_FEE_KEY`); token
   issuer/domain keys still come from `ORDER_RESET_SIGNER_KEYS` (the committed
   root-domain test key is appended automatically when present).
5. Prints the local API URL, database, snapshot directory, node log and
   `local-test.env`. The node is kept running for inspection by default
   (`ORDER_RESET_LOCAL_KEEP=0` stops it at the end). `local-test-down` stops
   it and drops the local database; set `ORDER_RESET_LOCAL_REMOVE_PG=1` to also
   remove the local Postgres container.

What "prod data to local" means here: the exact carry-over inputs the real
production reset uses (confirmed BIG ledger + all token creations and non-BIG
UTXOs), not a copy of the production chain history/database. That is enough to
exercise the new `l1-order` build, the fresh genesis carry-over, token
recreation and exact UTXO verification on one local node. The local genesis
adds one synthetic local validator/fee output
(`ORDER_RESET_LOCAL_FUND_SAT`, default 100000000000 sat) so the local chain
has a funded fee wallet; this output exists only on the local test chain.

Local ports/container/database can be overridden with
`ORDER_RESET_LOCAL_PORT` (18086), `ORDER_RESET_LOCAL_GOSSIP_PORT` (19295),
`ORDER_RESET_LOCAL_PEER_UDP` (31517), `ORDER_RESET_LOCAL_PEER_TCP` (31518),
`ORDER_RESET_LOCAL_PG_CONTAINER`, `ORDER_RESET_LOCAL_PG_PORT`,
`ORDER_RESET_LOCAL_DB`, and `ORDER_RESET_LOCAL_XMX` (2g).

## L0 chain (`prod-reset.sh --chain l0`)

`--chain l0` (or `helper/prod/prod-reset.sh l0 ...`) applies the same
snapshot/reset/verify/local-test commands to the L0 settlement chain. L0 only
carries BIG (it does not issue tokens), so the carry-over is the exact
confirmed unspent BIG ledger written as a `GENESIS_CSV`:

- `snapshot` reads the confirmed, unspent BIG ledger from node 0, compares the
  ledger bytes across every L0 node (refusing divergence unless
  `ALLOW_BIG_SNAPSHOT_DIVERGENCE=true`), records the old genesis hash, and
  writes `big-ledger.tsv` plus `l0-genesis-carryover.csv`
  (`address,pubkey,value`). Non-BIG token state or unaddressable BIG rows are
  refused (set `ALLOW_CARRYOVER_UNSAFE=true` for the latter).
- `reset --yes` snapshots first, then calls
  `GENESIS_CSV=<snapshot>/l0-genesis-carryover.csv helper/prod/prod.sh reset --yes`.
  `prod.sh` stages that identical CSV on every L0 host, drops the L0
  databases, purges the L0 Kafka topics, and starts the fresh chain from the
  carried-over ledger. `GENESIS_VALIDATORS` is inherited from the running
  mesh exactly as in `prod.sh reset`.
- After the reset the script waits for a confirmed BEACON and verifies that
  every snapshot address is present on the fresh chain with at least its old
  balance (`verify` re-runs it; `carryover` on L0 is just this verification —
  there is no token recreation). L0 validators still need to stake on the
  fresh chain (`add-validator.sh register --chain l0 ...`).
- `local-test [prod|test]` snapshots the L0 ledger (or reuses a local snapshot)
  and starts **one local `layer0-server`** from
  `layer0-server/target/*-exec.jar` with `-Dbigtangle.genesis.csv` pointing at
  the local carry-over CSV (prod BIG addresses plus the local-only validator
  funding row). The default local validator wallet is
  `helper/test/wallet/l0-validator.json`, the default local port is 18082 and
  the default local database is `layer0_reset_local`. The first `l0 prod` run
  carries the whole L0 ledger (currently ~17k addresses), so allow a few
  minutes for genesis/beacon startup.

## Pre-reset database backup (`prod-reset.sh backup`)

Every production `reset --yes` (both `--chain l1-order` and `--chain l0`)
starts with a verified logical database backup, before the ledger snapshot or
any destructive command:

1. `pg_dump -Fc` of every node's database (run inside its postgres container)
   to `/data/db-backups/prod-reset-<chain>-<ts>/` on that host (mode 600);
2. `pg_restore -l` on each dump to prove the archive parses, plus sha256;
3. write `helper/prod/db-backups/<chain>-<ts>/manifest.tsv` (node, host, db,
   bytes, sha256, files, status), copied into the reset snapshot as
   `db-backup-manifest.tsv`;
4. optionally download the dumps locally with
   `ORDER_RESET_DB_BACKUP_DOWNLOAD=1` and compare local/remote sha256.

If any node's backup fails, the reset aborts before touching the live chain.
`helper/prod/prod-reset.sh --chain l0 backup` (or `l1-order backup`) runs the
same backup read-only without resetting. Host dumps are kept by default
(`ORDER_RESET_DB_BACKUP_KEEP_REMOTE=0` removes them only when
`ORDER_RESET_DB_BACKUP_DOWNLOAD=1`). `ALLOW_SKIP_DB_BACKUP=true` is the
explicit unsafe escape hatch.

## Checklist

- [ ] All nodes healthy and on the same BIG total; note the snapshot path
      printed by `reset`.
- [ ] `prod-order.sh reset --yes` (default carry-over).
- [ ] Confirm the three files were staged and checksum-verified on every host.
- [ ] Stake the validators (`add-validator.sh register --chain order`).
- [ ] `prod-order.sh big-report` shows the live total and every address at or
      above the snapshot.
- [ ] Investigate any per-address drift before announcing the chain back.
