# ORDER chain reset — coordinated L0 + L1 light-client cut

`helper/prod/prod-order.sh reset --yes` drops the `ordermatch` databases and
brings the chain up on a fresh genesis. Because the decentralized bridge light
client is enabled from genesis, an ORDER reset must be part of a coordinated
L0+ORDER cut: the ORDER scripts refuse an L1-only reset, and they also refuse
a coordinated reset that carries over old BIG because re-cutting L0 removes
the matching vault collateral. Companion to `prod-order.sh`,
`resync-order-node.md` and the L0 runbook `reset.md`.

## What the reset touches

- **L0 is not touched by this command, but it must be re-cut alongside ORDER.**
  `reset_db` drops only the `ordermatch` database on the shared postgres
  server. Under the light-client bridge, an L1-only reset is refused
  (`ORDER_RESET_WITH_L0=false`): carried-over locks could mint again and L0's
  stored `ordermatch` bootstrap would either reject every new anchor or fork
  branch replay. Run `prod.sh reset` with `L0_RESET_WITH_L1=true` in the same
  window and set `ORDER_RESET_WITH_L0=true` for this reset. The ORDER script
  verifies that L0 really serves a different genesis before proceeding; the
  flag alone is not accepted.
- **The ORDER ledger is replaced.** All L1 state (BIG UTXOs, orders,
  predictions, stake deposits) dies with the `DROP DATABASE`. The
  `bigtangle-*-ordermatch` Kafka topics are purged, so the old blocks cannot
  replay.
- **BIG is not carried over in a coordinated cut.** Re-cutting L0 destroys the
  old vault locks, so old BIG would have no L0 collateral to release against.
  A coordinated reset therefore requires `ORDER_RESET_KEEP_BIG=0` (fresh
  genesis; fund from the fresh L0 with `init-setup` or the normal peg-in flow).

## Preservation modes (legacy L1-only ledger carry-over)

The two BIG preservation modes below are only valid when L0's vault collateral
and lock records are kept (an L1-only reset). With the light-client bridge
enabled those resets are refused: `ORDER_RESET_WITH_L0=false` fails, and
`ORDER_RESET_WITH_L0=true` requires `ORDER_RESET_KEEP_BIG=0` unless
`ORDER_L0_COLLATERAL_PRESERVED=true` explicitly confirms the L0 vault and lock
records were preserved outside the L0 re-cut.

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
   table) and mounts it as `BRIDGE_PEG_IN_SKIP_OUTPOINTS_FILE`. Locks listed
   there are skipped; an outstanding lock that was never minted is not listed
   and still mints normally. A missing/unreadable skip list fails closed (no
   peg-in mints).

   The skip list is producer-side only. Consensus enforcement is the
   **genesis-committed lock list** (`ordermatch-big-<ts>.bridge-locks.csv`,
   mounted as `BIGT_AI_GENESIS_L1_BRIDGE_LOCKS`): one row per old lock with
   `outpoint,amount,token,status` where `status` is `carried` (the BIG value is
   in the genesis carry-over) or `consumed` (already burned/released). L1
   rejects any mint of a listed lock, allows exactly one burn of a `carried`
   lock for its exact amount/token, and rejects a burn of a `consumed` lock.
   The file's canonical digest is part of the ORDER genesis hash, so changing
   one row changes the genesis.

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
   `.genesis.csv` (address,pubkey,value), `.peg-in-skip.txt`,
   `.bridge-locks.csv`, and a `.sha256` for each. If the ledger cannot be read
   the reset aborts unless `ALLOW_SKIP_BIG_SNAPSHOT=true`.
2. The carry-over file, skip list and bridge lock list are uploaded to every
   host **after the old containers stop** and verified by sha256. Overwriting
   them while a node is running would change the genesis it recomputes.
3. The new genesis is built from the identical file on every node. A node
   without it advertises a different genesis hash and every P2P handshake
   fails.
4. **After** `up`, reset waits up to `ORDER_RESET_VERIFY_SEC` (default 600 s)
   for the live total to reach the snapshot. With carry-over it additionally
   fails if any snapshot address is below its pre-reset balance (forcing
   per-address exactness); the default only warns and prints `big-report`.

Manual checks:

```bash
helper/prod/prod-order.sh big-snapshot      # read-only ledger + carry-over + skip list + lock list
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
- **The files must persist.** `/data/ordermatch-genesis-carryover.csv`,
  `/data/ordermatch-peg-in-skip.txt` and `/data/ordermatch-bridge-locks.csv`
  are part of the chain's identity. A later `up`/`up-one` reuses them (or the
  live container env); deleting them makes a restart advertise a different
  genesis or drop consensus replay protection.
- **Recovering a failed reset.** Staging happens after the old containers stop
  and before the databases are dropped. If reset fails after staging, run
  `prod-order.sh up` (it reuses the staged files) rather than re-running
  `reset`: a re-run against already-emptied databases would snapshot 0 BIG and
  remove the carry-over inputs.

## All-UTXO and token-creation carry-over (`prod-order-reset.sh`)

`prod-order.sh reset` only carries BIG. `helper/prod/prod-order-reset.sh`
extends the reset to every non-BIG token and every confirmed unspent token
output while still delegating BIG to the genesis carry-over above.

**Not usable for a coordinated L0+ORDER cut while the light-client bridge is
enabled.** This script always forces `ORDER_RESET_CARRYOVER=1` (BIG genesis
carry-over), and `ORDER_RESET_WITH_L0=true` re-cuts L0 and removes the matching
vault collateral, so the carried BIG would be unredeemable. The script refuses
that combination unless `ORDER_L0_COLLATERAL_PRESERVED=true` confirms the L0
vault and lock records really were preserved. For a coordinated fresh cut use
the procedure in `reset.md` (`prod.sh reset` with `L0_RESET_WITH_L1=true`, then
`prod-order.sh reset` with `ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0`),
and re-create/re-peg tokens from the fresh L0 as needed.

```bash
# Legacy L1-only ledger-carryover path (refused while the light-client bridge
# is enabled; kept for the legacy/disabled-bridge procedure).
helper/prod/prod-order-reset.sh snapshot

ORDER_RESET_SIGNER_KEYS="/path/issuer.json:/path/root-domain.json" \
ORDER_RESET_FEE_KEY="/path/fee-wallet.json" \
IMAGE_TAG=<tag> \
helper/prod/prod-order-reset.sh reset --yes
```

For the coordinated light-client cut, the equivalent sequence is:

```bash
# 1. Re-cut L0 and bring it up (coordinated acknowledgement required).
L0_RESET_WITH_L1=true helper/prod/prod.sh reset --yes

# 2. Re-cut ORDER on a fresh genesis; no old BIG carry-over.
ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0 \
IMAGE_TAG=<tag> helper/prod/prod-order.sh reset --yes

# 3. (optional) Resume/verify token recreation on the legacy snapshot path.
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

- [ ] All nodes healthy; coordinate L0 and ORDER in one window. Re-cut L0
      first: `L0_RESET_WITH_L1=true helper/prod/prod.sh reset --yes`, then run
      the genesis payout ceremony and stake the fresh L0 validators.
- [ ] Re-cut ORDER on a fresh genesis, explicitly acknowledging the coordinated
      cut and refusing old BIG carry-over:
      `ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0
      helper/prod/prod-order.sh reset --yes` (the script verifies that L0
      really serves a new genesis). Old BIG is not carried over because there
      is no old L0 vault collateral; fund the fresh chain from the fresh L0
      with `init-setup` or peg-ins.
- [ ] Confirm the carry-over/skip/lock-list files were staged and
      checksum-verified on every host if any legacy L1-only reset was used
      (the lock list is part of the genesis hash and consensus replay guard).
- [ ] Bridge light client (2026-12-24 review): the fresh ORDER genesis enables
      the light client (`OrderMatchL1Params`), so every node needs L0's
      bootstrap spec, identical everywhere:
      `BRIDGE_BOOTSTRAP_STATES=L0=0:<L0 genesis hash>:<L0 validator set hex>`
      (the spec is `getBridgeBootstrapState` on L0, `{"text": "0:<hash>:<set>"}`),
      and L0 needs the ORDER generation:
      `ordermatch=0:<ORDER genesis hash>:<ORDER validator set hex>`. The
      coordinated cut starts both stores empty, so there is no old generation
      to keep. Never change a configured bootstrap on a running L0: startup
      refuses it with `bridge bootstrap preflight FAILED` (the check compares
      the configured spec with the stored current state, full branch snapshot
      or bootstrap marker). Side-by-side old/new generations for replay are
      not implemented and remain an approval-gated L0 change; L1-only resets
      stay refused. Bootstrap states are handshake
      facts, not part of the genesis hash, so they can be added after the cut;
      without them the bridge fails closed and a mismatch between nodes breaks
      the handshake. ORDER also needs `anchor.l0Url`/`anchor.l0Urls` pointing
      at the fresh L0.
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
