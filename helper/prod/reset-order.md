# ORDER chain reset — coordinated L0 + L1 light-client cut

`helper/prod/prod-order.sh reset --yes` drops the `ordermatch` databases and
brings the chain up on a fresh genesis. Because the decentralized bridge light
client is enabled from genesis, an ORDER reset must be part of a coordinated
L0+ORDER cut: the ORDER scripts refuse an L1-only reset, and they also refuse
a coordinated reset that carries over old BIG because re-cutting L0 removes
the matching vault collateral. Companion to `prod-order.sh`,
`resync-order-node.md` and the L0 runbook `l0-reset.md`.

## Coordinated L0 + ORDER cut (the supported path)

This is the supported procedure while the light-client bridge is enabled. It
is a fresh cut: no old BIG, tokens, orders or predictions are carried over.

### What the reset touches

- **L0 is not touched by this command, but it must be re-cut alongside ORDER.**
  `reset_db` drops only the `ordermatch` database on the shared postgres
  server. Under the light-client bridge, an L1-only reset is refused
  (`ORDER_RESET_WITH_L0=false`): carried-over locks could mint again and L0's
  stored `ordermatch` bootstrap would either reject every new anchor or fork
  branch replay. Run `prod.sh reset` with `L0_RESET_WITH_L1=true` in the same
  window and set `ORDER_RESET_WITH_L0=true` for this reset.
- **The ORDER script verifies that L0 really moved to a new genesis.** The
  old L0 genesis hash must come from `ORDER_PREVIOUS_L0_GENESIS=<old hash>` or
  from the live ORDER container's `BRIDGE_BOOTSTRAP_STATES`; it is never taken
  from the `BRIDGE_BOOTSTRAP_STATES` value being used as the new spec. The
  script reads L0's live bootstrap spec from `getBridgeBootstrapState`,
  refuses while its genesis hash equals the old one, and passes exactly that
  fresh `L0=0:<hash>:<validator set hex>` spec to every fresh ORDER node.
- **The ORDER ledger is replaced.** All L1 state (BIG UTXOs, orders,
  predictions, stake deposits) dies with the `DROP DATABASE`. The
  `bigtangle-*-ordermatch` Kafka topics are purged, so the old blocks cannot
  replay.
- **BIG is not carried over in a coordinated cut.** Re-cutting L0 destroys the
  old vault locks, so old BIG would have no L0 collateral to release against.
  A coordinated reset therefore requires `ORDER_RESET_KEEP_BIG=0` (fresh
  genesis; fund from the fresh L0 with `init-setup` or the normal peg-in flow).
  There is no override that preserves old BIG across a coordinated L0 re-cut.

### Coordinated sequence

```bash
# 1. Record the old L0 genesis hash and clear stale bootstrap specs. Leave the
#    live L0, ORDER and SOCIAL containers RUNNING: each reset script captures
#    the full per-node config (API key, vault/issuance keys, validator
#    key/keystore, DB password, notifier) from them before cmd_down. Do NOT run
#    `prod*.sh down` first; if containers are already gone, export every value
#    listed in l0-reset.md "Required configuration for the coordinated cut".
#    Do not keep any old BRIDGE_BOOTSTRAP_STATES exported (prod.sh reset
#    refuses it; L0 must start empty and receive the new L1 specs only after
#    the L1 cuts).
#    export ORDER_PREVIOUS_L0_GENESIS=<old L0 genesis hash from the backup>
#    export SOCIAL_PREVIOUS_L0_GENESIS=<old L0 genesis hash from the backup>
#    unset BRIDGE_BOOTSTRAP_STATES

# 2. Re-cut L0 and bring it up. L0 starts without L1 bootstrap specs.
L0_RESET_WITH_L1=true IMAGE_TAG=<tag> helper/prod/prod.sh reset --yes
#    Wait for L0 finality, run the genesis payout ceremony (l0-reset.md §6), and
#    replace each GENESIS_VALIDATORS seed with a real bond (l0-reset.md §3
#    step 3).

# 3. Re-cut ORDER on a fresh genesis. The script fetches L0's fresh bootstrap
#    spec itself and verifies it differs from ORDER_PREVIOUS_L0_GENESIS.
ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0 \
ORDER_PREVIOUS_L0_GENESIS=<old L0 genesis hash> \
IMAGE_TAG=<tag> helper/prod/prod-order.sh reset --yes

# 4. Re-cut SOCIAL in the same window (see l0-reset.md §3).

# 5. After every L1 chain is re-cut, read the new specs with
#    getBridgeBootstrapState and add L0's source-chain specs to every L0 node:
#    prod.sh up inherits GENESIS_VALIDATORS from the live container (or a
#    peer), so pass the same list explicitly when your shell/env holds a
#    different value, and unset an exported payout GENESIS_CSV because up
#    would install it as genesis (l0-reset.md §3 step 5).
env -u GENESIS_CSV IMAGE_TAG=<L0 tag> \
GENESIS_VALIDATORS='<L0 list used by the L0 reset>' \
BRIDGE_BOOTSTRAP_STATES='ordermatch=<ORDER spec>;SOCIAL=<SOCIAL spec>' \
  helper/prod/prod.sh up

# 6. Verify getBridgeState on every chain and run the bridge drill
#    (RemoteBridgeDrillIT with the C2 attack) before opening the bridge.
```

The fresh ORDER/SOCIAL nodes already received the fresh L0 spec from their
reset command; verify that value matches `getBridgeBootstrapState` on L0 and is
identical on every node. Adding the fresh L0 source-chain specs on L0's first
restart is the initial bootstrap pin. After that, never change an already
pinned bootstrap to a different genesis or older epoch: startup refuses it with
`bridge bootstrap preflight FAILED` (the check compares the configured spec
with the stored bootstrap marker, stored current state, history/journal rows or
any full branch snapshot). A light client older than the withdrawal delay may
advance to a strictly newer finalized recovery spec
(`getBridgeBootstrapState` with `{"latestFinalized":true}`) set identically on
every node; see `helper/prod/l0-reset.md` "Recovery bootstrap advance". The
advancing store keeps its pre-recovery bootstrap for historical replay. Fresh
nodes (and, so the handshake digest matches, every node) must be given **every
retained checkpoint, oldest first**: read the existing complete list with
`getBridgeBootstrapState` and body `{"sourceChainId":"L0","retained":true}`
on a destination node, append the new checkpoint segment oldest first (for
example `0:<genesis>:<set>|5:<checkpoint>:<set>|10:<checkpoint>:<set>`), and
configure that exact pipe-separated value as `L0=...` identically on every
node. Do not drop an intermediate checkpoint (for example `0|10` after two
advances) because a proof accepted under the earlier recovery starting at epoch
5 needs that trusted start, and nodes with different strings break the
handshake. A missing or partly
configured bootstrap on a store that already holds light-client state for a
source chain is refused the same way, and a restart without the variable
exported inherits it from the live container. Full per-L1-generation
side-by-side replay is not implemented and remains an approval-gated L0
change; L1-only resets stay refused. Bootstrap states are handshake facts,
not part of the genesis hash, so they can be added after the cut; without them
the bridge fails closed and a mismatch between nodes breaks the handshake.
ORDER also needs `anchor.l0Url`/`anchor.l0Urls` pointing at the fresh L0.

### Fresh-chain duty migration

A fresh ORDER seed has `activatedEpoch=0 <= chainEpoch`, so
`ValidatorDutyService` refuses its first vote and the chain never finalizes
until it holds a duty guard row. `prod-order.sh reset --yes` passes
`-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0` to every
node for the first start. If starting a freshly cut chain manually, export
`ORDER_DUTY_MIGRATE_ARGS="-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0"`
(pair it with `BRIDGE_BOOTSTRAP_STATES=L0=0:<L0 hash>:<L0 set>`). Remove both
properties once each seed has logged its first migration WARN and holds a
guard row; never leave floor 0 configured on an established chain.

## Legacy preservation modes (retired — cannot run on any chain)

The legacy BIG carry-over, bridge re-mint and all-UTXO/token carry-over reset
modes are retired and cannot run on any current chain. Every produced L1 chain
sets `bridgeLightClientEnabled=true` from genesis (`OrderMatchL1Params` and
`OrderMatchL1TestParams`; the light-client rules are genesis-fixed), so the old
L0 vault collateral cannot be preserved across an ORDER re-cut and its genesis
lock list cannot be built. Both reset scripts refuse these combinations:

- `prod-order.sh reset` refuses `ORDER_RESET_KEEP_BIG=1` unconditionally; a
  coordinated cut requires `ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0`.
  `ORDER_RESET_CARRYOVER` is a retired flag ignored by reset (it defaults to
  `1`; do not rely on it to enable or refuse carry-over).
- `prod-order-reset.sh reset` (including `--dry-run`) exits non-zero before any
  snapshot, preflight, container, database or topic work with the retirement
  message. Its `snapshot` / `carryover` / `verify` helpers remain read-only or
  historical tooling; they are not a reset procedure.

There is no disabled-bridge production chain this image can serve, so no
carry-over reset is supported. Do not attempt one; use the coordinated fresh
cut above and fund the new chain with `init-setup` or fresh peg-ins.

### Read-only BIG diagnostics

`prod-order.sh big-snapshot` writes the ledger/carry-over/skip/lock artifacts
for inspection and `prod-order.sh big-report [CSV]` compares the live BIG total
with a snapshot. A coordinated fresh cut carries nothing over: the fresh chain
starts at 0 BIG and is funded from the fresh L0.

## Coordinated-cut checklist

- [ ] Confirm every host's postgres container is running and accepts `psql`
      as `DB_USERNAME` before starting: all three reset scripts preflight this
      on every host before `cmd_down`, and refuse without stopping containers
      or dropping any database. The preflight is read-only (it never starts or
      creates a postgres container).
- [ ] Confirm the Kafka mirror has a reachable broker and a healthy controller
      quorum before starting: with `RUN_KAFKA=true`, all three reset scripts
      run the purge helper's read-only `check` with the same environment as
      the purge before `cmd_down`. An unreachable broker, bad SSH access, no
      elected controller leader or fewer than a majority of the
      metadata-quorum voters reachable on their controller listeners refuses
      the reset before any container is stopped or any database is dropped
      (a surviving broker can still list topics from cached metadata without
      a controller majority, but the purge needs that majority to delete and
      recreate the topics).
- [ ] Record the old L0 genesis hash (`ORDER_PREVIOUS_L0_GENESIS`) and
      `unset BRIDGE_BOOTSTRAP_STATES`. Leave the live L0, ORDER and SOCIAL
      containers running so each reset script can capture the full per-node
      configuration before it stops them; if they are already gone, export the
      values listed in `l0-reset.md` "Required configuration for the coordinated
      cut". Every script refuses a missing bridge vault configuration before
      any destructive step.
- [ ] Set `GENESIS_VALIDATORS` explicitly or leave it unset so all three reset
      scripts can inherit it from the live mesh. Before `cmd_down` each script
      checks every readable live node: they must agree, and a divergent or
      empty mesh refuses. An explicit export is authoritative and is passed
      identically to every node.
- [ ] Re-cut L0 first: `L0_RESET_WITH_L1=true IMAGE_TAG=<tag>
      helper/prod/prod.sh reset --yes` (refuses a set
      `BRIDGE_BOOTSTRAP_STATES`), then run the genesis payout ceremony and
      replace each `GENESIS_VALIDATORS` seed with a real bond (`l0-reset.md`
      §3 step 3).
- [ ] Re-cut ORDER on a fresh genesis, explicitly acknowledging the coordinated
      cut and refusing old BIG carry-over:
      `ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0
      ORDER_PREVIOUS_L0_GENESIS=<old L0 hash> IMAGE_TAG=<tag>
      helper/prod/prod-order.sh reset --yes` (the script reads L0's live spec
      itself and verifies L0 really serves a new genesis). Old BIG is not
      carried over because there is no old L0 vault collateral; fund the fresh
      chain from the fresh L0 with `init-setup` or peg-ins. The script pulls
      the pinned image and validates quorum/Kafka before `cmd_down`; the fresh
      nodes reuse that per-host pull. A failed pull only continues when the
      cached copy of the pinned tag is present (WARN, may be stale); it fails
      before `cmd_down` when neither the pull nor a cached tag exists.
- [ ] Re-cut SOCIAL in the same window with
      `SOCIAL_RESET_WITH_L0=true SOCIAL_PREVIOUS_L0_GENESIS=<old L0 hash>`
      `IMAGE_TAG=<tag> helper/prod/prod-social.sh reset --yes` (the tag is
      required and pulled before `cmd_down`; the fresh SOCIAL nodes reuse that
      pulled image. A failed pull only continues when the cached copy of the
      pinned tag is present (WARN, may be stale) and fails before `cmd_down`
      when neither the pull nor a cached tag exists. Missing API key, validator
      key, bridge vault config or GENESIS_VALIDATORS agreement is refused
      before any destructive step).
- [ ] After all L1 cuts, read the new specs with `getBridgeBootstrapState` and
      add L0's source-chain specs on every L0 node:
      `BRIDGE_BOOTSTRAP_STATES='ordermatch=<ORDER spec>;SOCIAL=<SOCIAL spec>'`
      `helper/prod/prod.sh up`. Verify ORDER/SOCIAL carry the fresh
      `L0=0:<L0 genesis hash>:<L0 validator set hex>` spec on every node. The
      startup guard refuses a changed bootstrap, a missing bootstrap for stored
      state, or a dropped source chain; restarts inherit the live value.
      Side-by-side old/new generations are not implemented (approval-gated L0
      change); L1-only resets stay refused.
- [ ] Every node must run the `SlotDataCodec` v5 image: a version-4 store is
      refused by the replay preflight, so the ORDER chain is re-cut from genesis
      rather than upgraded.
- [ ] Stake the validators (`add-validator.sh register --chain order`).
- [ ] Fund the fresh chain (`init-setup` or fresh peg-ins). Do **not** require
      `big-report` to match an old snapshot: a coordinated fresh cut starts at
      0 BIG and carries nothing over.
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
- [ ] Legacy carry-over is retired: no carry-over/skip/lock-list staging is
      expected in a fresh coordinated cut. `big-report` is diagnostic only.

## State snapshots on L1 order (verified 2027-01-02)

A coordinated cut re-cuts ORDER from genesis, so the reset does **not** import a
state snapshot today: `snapshot.enabled` defaults to `false`, `prod-order.sh`
passes no `snapshot.*` flag, and no order node has ever written a `snapfloor`
`pos_state` row. The rest of this section is what changes if the cut is meant to
use one (plan `plan/consensus-state-snapshot-history-compaction.md` §16.36,
§16.37).

### Enabling the runtime (only if the cut serves or imports a snapshot)

- [ ] Enable on every node identically: `--snapshot.enabled=true`.
- [ ] Supply the operator artifacts out of band: the trust anchor
      (`snapshot.serving.trustAnchorPath=<trust anchor file>`), the signed
      module-selection manifest and the snapshot QC
      (`snapshot.serving.*`, see `SnapshotRuntimeSettings.Serving`). The module
      authority private key never goes into node configuration.
- [ ] Keep `--snapshot.localFloorAdvanceEnabled=false` until the chain is
      live and the anchor is pinned; the disable-before-cut / re-enable-one-node
      at a time sequence is in `helper/prod/l0-reset.md`.
- [ ] The snapshot runtime opens the import store through
      `L1SharedSnapshotRuntimeStoreProvider` (one store over the shared order
      database) at `ApplicationReadyEvent`; it needs `snapshot_staging` and
      `snapshot_apply_state`, which `PostgreSQLFullBlockStore.ensureSnapshotTables()`
      creates on the first start of the new image.

### Restarting a node that joined from a snapshot

An imported order store is pruned by construction: every imported `blocks` row
has a blanked body. `ConsensusHistoryPreflight.assertReplayCompatible`, called
from `OrderMatchBeforeStartup` (`@PostConstruct`, i.e. before the snapshot
runtime's `ApplicationReadyEvent`), refuses to start on pruned/blanked history
until one of these is set:

- [ ] `--bigtai.preflight.archiveReport=<path>` with an archive preflight report
      covering the blocks below the prune floor (generated from an archive
      node), or
- [ ] `--bigtai.preflight.pruneDowngrade=true`, the explicit operator-approved
      reduced audit, recorded in the change ticket.

Without one of them the node stops on its first restart after a successful
import. This is the intended fail-closed behaviour (R10), not a defect.

### Bridge light client after a reset or an import

`bridge_light_client` / `bridge_certificate` are Node-local caches over the L0
chain, not chain state: no state snapshot carries them. The startup guard
(`BridgeLightClientStore.assertStoredBootstrapMatches`) refuses to start when
stored light-client state conflicts with `BRIDGE_BOOTSTRAP_STATES`, so:

- [ ] A node that keeps its database across the L0 cut must be re-cut or have
      its `bridge_light_client` rows cleared, then be given the fresh
      `L0=0:<L0 genesis hash>:<L0 validator set hex>` spec on every node (see the
      bootstrap section above).
- [ ] A node that joins from a state snapshot keeps its own light-client rows:
      the post-import Node-local reset (`SnapshotNodeLocalReset`, registered as
      the `reset-node-local-state` hook) clears `bridge_light_client`,
      `bridge_certificate` and the gossip caches, and the light client re-syncs
      from L0. Give it the same `BRIDGE_BOOTSTRAP_STATES` spec as every other
      node.
