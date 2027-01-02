# L0 Reset Runbook: fresh L0 genesis (coordinated L0 + L1 cut)

**This destroys the L0 chain.** `prod.sh reset --yes` drops every L0 database,
purges the L0 Kafka topics and starts a new genesis. There is no undo other
than restoring backups of every chain. Only the operator runs it (see
`AGENTS.md`).

L0, ORDER and SOCIAL must be re-cut in the same window (§2 explains why).
Related: [`reset-order.md`](reset-order.md) (ORDER), [`prod.md`](prod.md)
(deployment), [`golive-plan.md`](golive-plan.md).

| Phase | Action | Continue when |
|---|---|---|
| Prepare | Ceremony keys, new genesis hash, backups, saved node config, ORDER token snapshot (§5) | Keys proven, new hash differs from old, backups restore-verified |
| L0 cut | `prod.sh reset --yes` (§3 step 2) | All nodes healthy, finalized length growing |
| Fund | Payout ceremony (§6), then bond the seed validators (§3 step 3) | `verify` exits 0, real bonds confirmed |
| L1 cuts | `prod-order.sh reset`, `prod-social.sh reset` (§3 step 4) | Both chains finalizing |
| Bridge | Add the L1 specs to L0 (§3 step 5), run the drill | Checklist (§7) complete |

---

## 1. What `prod.sh reset --yes` does

**Checks made while the old chain is still running.** Any failure here stops
the reset before a container, database or topic is touched:

| Check | Refused when |
|---|---|
| Coordinated cut | `L0_RESET_WITH_L1` is not `true` |
| Bridge specs | `BRIDGE_BOOTSTRAP_STATES` is set. The old specs would be pinned into the new store, which would then refuse the real ones |
| Finality pin | `POS_WEAKSUBJECTIVITYCHECKPOINT` is set. It names a block of the old chain |
| Image | `IMAGE_TAG` is unset, or the registry pull fails on any host and no cached copy of the pinned tag exists. A failed pull that finds the cached tag continues with a WARN and may boot a stale tag |
| Genesis predictor | The local `layer0-server-*-exec.jar` version does not match `IMAGE_TAG` unless `L0_GENESIS_ALLOW_JAR_MISMATCH=true` is set deliberately. The unpacked predictor cache is keyed by the jar SHA-256, so replacing a jar refreshes the prediction |
| Genesis hash | The incoming image would create the same genesis hash as any readable live L0 database, or readable L0 databases disagree on the old height-0 hash. `L0_PREVIOUS_GENESIS_HASH` is malformed, conflicts with a readable database, or equals the predicted hash |
| Validator list | `GENESIS_VALIDATORS` is explicit (authoritative) or, when unset, every readable live node must report the same value. No readable value or a mismatch refuses before `cmd_down`. The old name `L0_GENESIS_VALIDATORS` still works |
| Stale genesis file | `GENESIS_CSV` is empty but a host still has `/data/l0-genesis.csv`, which would become the new genesis. Remove it on every host, or set `ALLOW_STALE_GENESIS=true` to keep it on purpose |
| Genesis agreement | With `GENESIS_CSV` empty, kept `/data/l0-genesis.csv` files are compared across hosts and a disagreement (including a file present on some hosts only) is refused. With `GENESIS_CSV` set, the local CSV must exist and match `GENESIS_EXPECTED_SHA256` when given; hosts are overwritten after `cmd_down` |
| Node config | A Mainnet API key, a validator key (L0: Mainnet with `POS_DUTY=true`; ORDER/SOCIAL: every network), the DB password or the bridge vault config is neither exported nor readable from the live container |
| Layout and settings | Mainnet has fewer than 3 nodes or 3 distinct hosts, or `UPGRADE_ORDER` or the notifier key settings are invalid |
| Kafka | The purge helper is missing, no broker answers, there is no elected controller leader, or fewer than a majority of controller voters are reachable |
| PostgreSQL | Any host's postgres container is stopped, or rejects `psql` as `DB_USERNAME` |

**Destructive steps, in order:**

1. Remove every `l0-server` container.
2. Copy `GENESIS_CSV` (if set) to `/data/l0-genesis.csv` on every host and
   verify its checksum.
3. `DROP DATABASE ... WITH (FORCE)` for each node's L0 database (`DB_NAME`, or
   the per-node `L0_DB_NAMES`). The postgres container and other databases on
   it are kept.
4. Delete and recreate `bigtangle-{blocks,transactions,attestations}-L0`. The
   mirror retains data for 3 days by default (`KAFKA_RETENTION_MS` default
   259200000 ms), so recent pre-reset blocks would otherwise replay on every
   node and never connect. `RUN_KAFKA=false` is refused unless
   `ALLOW_KAFKA_PURGE_SKIP=true` accepts that risk.
5. Run `up` with the pinned image and the duty-migration properties (§3b).
   Each node creates its database and genesis on first start.

**Result:** height 0, and all old balances, tokens, stakes, withdrawals, vault
rows and anchors are gone. With `GENESIS_CSV` empty (the default), the whole
supply belongs to the 2-of-3 ceremony multisig (`MainNetParams.genesisPub`)
until the payout (§6), except when `ALLOW_STALE_GENESIS=true` deliberately
keeps a staged `/data/l0-genesis.csv` as the new genesis.

---

## 2. Why L0 cannot be reset alone

Each chain verifies the other through a light client that starts from the other
chain's genesis:

- **L0 reset alone:** an L1 that keeps the old L0 bootstrap rejects every new
  L0 proof. Changing its bootstrap puts two different epoch-0 checkpoints in
  one branch history, and freshly synced nodes reach a different verdict.
- **L1 reset alone:** L0 still holds the old L1 bootstrap and lock records, so
  old locks could mint again and new anchors are rejected.

The scripts therefore refuse a reset without an explicit acknowledgement:
`L0_RESET_WITH_L1=true`, `ORDER_RESET_WITH_L0=true` and
`SOCIAL_RESET_WITH_L0=true`. The flags only record your confirmation. They do
not reset the other chains for you. Running old and new L1 generations side by
side is not implemented.

---

## 3. Procedure

**Use a separate shell for each chain, and prefer inline variables over
`export`.** All three scripts read the same names (`GENESIS_VALIDATORS`,
`IMAGE_TAG`, `DB_PASSWORD`, `BRIDGE_BOOTSTRAP_STATES`, vault and validator
keys). A value exported for L0 silently becomes the ORDER or SOCIAL value.

### Step 1: Prepare (nothing is destroyed yet)

**Go/no-go gates.** Failing any of these after the cut leaves a chain that
cannot be used, so do not start until all three pass:

- [ ] **You hold at least 2 of the 3 ceremony seeds**, and they match
      `MainNetParams.genesisPub` in the image. Earlier runbooks said to destroy
      them after a payout. Without them the entire new supply is unspendable.
      Build from the image's commit, then run (`GENESIS_KEYDIR` is wherever the
      `genesis-*.env` files are):

      ```bash
      GENESIS_KEYDIR=<dir> GENESIS_VALIDATORS='<list>' helper/prod/initprodtest.sh check
      ```

      It compares the hash with `EXPECTED_GENESIS` in `genesis-2of3.env`. If the
      validator list, vault scripts, anchor signers or genesis tag changed since
      that record was written, first update the record from the next gate.
      `prod.sh up` now inherits `GENESIS_VALIDATORS` from the live container (or
      a peer), so every subsequent start keeps the list unless you change it
      deliberately with `ALLOW_GENESIS_CHANGE=true`. All three reset commands
      run a mesh-wide preflight before `cmd_down`: when `GENESIS_VALIDATORS` is
      unset, every readable live node must agree; an explicit export is
      authoritative and is passed identically to every node.
- [ ] **The new genesis hash differs from the old one.** The genesis time is a
      constant, so the same inputs give the **same hash**. Old blocks and old
      signed payouts would then be valid on the new chain, and the ORDER and
      SOCIAL resets would refuse after L0 is already gone. Predict the new hash:

      ```bash
      GENESIS_VALIDATORS='<list>' helper/prod/genesis-hash.sh
      # a chain cut from a genesis CSV must pass that file too:
      GENESIS_VALIDATORS='<list>' L0_GENESIS_CSV=<csv> helper/prod/genesis-hash.sh
      # `GENESIS_KEYDIR=<dir> GENESIS_VALIDATORS='<list>' helper/prod/genesis-payout.sh genesis`
      # prints the same code-default hash after checking the ceremony keys.
      ```

      `prod.sh reset` runs the same comparison automatically and refuses
      before `cmd_down` if the hashes match. Build the incoming image's jar
      (`mvn -q package -DskipTests -am -pl layer0-server`) first; the reset
      fails closed if the predictor cannot run. The predictor unpacks the
      local `layer0-server-*-exec.jar` into a cache keyed by its SHA-256 (a
      replaced jar refreshes the classes). `genesis-hash.sh`,
      `genesis-payout.sh` and `initprodtest.sh check` refuse a jar version that
      does not match `IMAGE_TAG` unless `L0_GENESIS_ALLOW_JAR_MISMATCH=true`;
      the local jar is trusted to match the incoming image only through that
      guard. Stale `BIGT_AI_GENESIS_CSV`/`BIGTANGLE_GENESIS_CSV` aliases are
      ignored; `L0_GENESIS_CSV`/`GENESIS_CSV` are passed explicitly as
      `-Dbigtangle.genesis.csv`. With
      `ALLOW_STALE_GENESIS=true` the reset reads the kept `/data/l0-genesis.csv`
      into the prediction, because `start_one` will mount those bytes.

      The reset reads the old hash from every readable L0 database and
      requires agreement (a partial-reset retry with node 0's database already
      dropped still works while another node is readable). Images without
      `getBridgeBootstrapState` cannot report it over HTTP:

      ```bash
      docker exec <pg-container> psql -U root -d <db> -tAc \
        "SELECT encode(hash,'hex') FROM blocks WHERE height=0"
      ```

      Record it for step 4. If the two are equal, stop. `genesisTag()` in
      `NetworkParameters` must change first, which is a new image and needs its
      own approval. A chain cut from a genesis CSV has a different hash than
      the code-default prediction; pass `L0_GENESIS_CSV=<csv>` to
      `genesis-hash.sh` for that case.
      If no L0 database is readable anymore (for example every database was
      dropped but the run failed before any node created one), export the
      recorded old hash as `L0_PREVIOUS_GENESIS_HASH=<64-hex>` for the retry.
      The reset validates the value as 64 hex, refuses a malformed value,
      refuses an override equal to the predicted new hash, and refuses an
      override that conflicts with any readable database (including a new
      genesis created by a partial start).
- [ ] **Every L0 store outside `topology.env` has an owner and a plan.** The
      script resets only the nodes from `prod.sh nodes`. External validators
      (`addnode.sh`) must wipe and rejoin. Local observers need
      `prod-observer.sh reset --yes` after the cut.

Then prepare:

- [ ] Announce the window, and stop peg-ins, peg-outs and deposits.
- [ ] Check the target list with `prod.sh nodes`, `prod-order.sh nodes` and
      `prod-social.sh nodes`. Hosts and database names come from `topology.env`
      unless you override them.
- [ ] Leave all L0, ORDER and SOCIAL containers **running**. The scripts read
      node configuration from them. Do not run `prod*.sh down` first.
- [ ] Back up every L0, ORDER and SOCIAL database, copy the dumps off-host and
      test-restore them (`backup.sh verify`). For each database
      (the SSH user is `root`, or `ubuntu` on hk1001 and hk1004):

      ```bash
      ssh <user>@<host> "docker exec <pg-container> pg_dump -U root -Fc <db>" > <db>-<host>.dump
      ```

- [ ] Save each container's environment and keystore files. The scripts hold
      captured values **in memory only**, so a failure after the containers are
      removed loses anything you did not save. These files contain private
      keys: store them encrypted and delete them after the cut.

      ```bash
      umask 077
      ssh <user>@<host> "docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' <container>" > <container>.env
      ```

- [ ] Record L0's `GENESIS_VALIDATORS` value. It is part of the genesis hash
      and is needed again in step 5 and on every later L0 deploy.
- [ ] **Snapshot runtime and credentials are bound to the old chain.** Before
      the cut, disable snapshot runtime on every node (`snapshot.enabled=false`
      and `snapshot.localFloorAdvanceEnabled=false`) or record the exact
      operator-provided files/bind-addresses for later regeneration. After a
      fresh genesis, every old signed `ModuleSelectionManifest`, snapshot QC
      and `TrustAnchorCodec.TrustAnchor` names the old chain/genesis and must
      never be reused. Move the old host files aside and clear
      `snapshot.serving.manifestPath`, `snapshot.serving.qcPath`,
      `snapshot.serving.trustAnchorPath`,
      `snapshot.serving.trustAnchorBase64`,
      `snapshot.serving.manifestBase64` and `snapshot.serving.qcBase64` on
      every node; the dropped databases remove the old `snapfloor` and
      `snapshot_staging` rows, but do **not** remove these host-level files.
- [ ] If ORDER tokens must survive, take the token snapshot now (§5).
- [ ] Prepare the payout CSV (§6), and move any old `genesis-payout.progress` out
      of the key directory.
- [ ] Clear stale variables, including from any env file you source:
      `unset BRIDGE_BOOTSTRAP_STATES POS_WEAKSUBJECTIVITYCHECKPOINT GENESIS_CSV`

### Step 2: Reset L0

```bash
L0_RESET_WITH_L1=true IMAGE_TAG=<tag> helper/prod/prod.sh reset --yes
```

Continue only when `prod.sh status` is healthy on **all** nodes, every node
reports the same genesis, and the finalized length from `getChainNumber` keeps
growing. If blocks are produced but nothing finalizes, see §3b.

### Step 3: Fund and bond the validators

Run the payout ceremony (§6). It needs a finalized length of at least 100,
which is at least 20 minutes of chain time at 12-second slots, plus the
finality delay.

The `GENESIS_VALIDATORS` seeds run the chain from the first block without a
STAKE transaction, but **their stake is configuration, not bonded BIG**. After
the payout, replace each seed with a real bond:

- Give each seed address one UTXO of at least 32,000 BIG, plus a small separate
  UTXO for fees. `stakeDeposit` bonds the **entire** selected UTXO.
- Call `stakeDeposit` on that validator's **own** node. The first confirmed
  STAKE replaces the seed amount (it is not added), and the validator stays
  active:

  ```bash
  curl -X POST http://127.0.0.1:<port>/stakeDeposit \
    -H 'Content-Type: application/json' -H 'X-Api-Key: <API_KEY>' \
    -d '{"pubkey":"<SEED_PUBKEY>","amount":"32000000000"}'
  ```

- Do not use `add-validator.sh register` for a seed. It sees an active
  validator and exits with "nothing to do". Use it for **additional**
  validators.
- Bond one seed at a time, and check that finality advances before the next.

Never change or drop `GENESIS_VALIDATORS` afterwards, even when every seed has
a real bond. A node with a different list refuses to start.

### Step 4: Reset every L1 chain

Each script reads the new spec from L0, checks that the genesis hash differs
from the old one, and gives that spec to its fresh nodes.

```bash
# ORDER (see reset-order.md)
ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0 \
ORDER_PREVIOUS_L0_GENESIS=<old L0 hash> \
IMAGE_TAG=<tag> helper/prod/prod-order.sh reset --yes

# SOCIAL
SOCIAL_RESET_WITH_L0=true \
SOCIAL_PREVIOUS_L0_GENESIS=<old L0 hash> \
IMAGE_TAG=<tag> helper/prod/prod-social.sh reset --yes
```

- `ORDER_RESET_KEEP_BIG=0` must be explicit. The script default is `1`, which
  the reset refuses. `ORDER_RESET_CARRYOVER` is a retired flag ignored by
  reset; carry-over cannot be enabled on a fresh coordinated cut.
- By default the ORDER reset also pegs in BIG from `ORDER_INIT_WALLET`, so that
  wallet needs payout funds first. To do it separately, set
  `ORDER_INIT_PEGIN=0` and run `prod-order.sh init-setup` later.
- If L0 is not at `https://eu1.bigtangle.org`, set `BRIDGE_L0_URL`.
- L1 seed validators also start with configured stake only. Bond each one with
  `stakeDeposit` on its own node, as in step 3, using its
  `L1_BOOTSTRAP_PUBKEYS` output.
- **Off-chain app data is not carried across the SOCIAL cut.** The IDIF backend
  (`../idif-mobile-app/idif-backend`) owns the authoritative record store and
  publishes a subset to L1-SOCIAL: `social.group-create`, `social.ip-register`,
  `social.campaign*` and public `social.project` records verbatim, every other
  type as a `social.anchor` commitment envelope, anonymous pledges not at all
  (`idif-backend/src/anchor.ts`). The reset drops the `social` database and
  purges its Kafka topics, so the new chain holds none of it, and the new image
  derives group state only from confirmed blocks of the new chain: the
  `social_group_ops` log (R6a) starts empty, and the live image never wrote it.
  `anchorPending` republishes only rows with `chain_txid IS NULL`, so already
  anchored rows stay skipped; re-anchor deliberately by clearing
  `chain_txid`/`chain_anchored_at`/`chain_confirmed_at` on those rows in
  `idif_records` and letting the worker publish them. Order matters:
  `social.group-create` before a group's invites, because a
  `social.group-invite` for a group the empty projection does not know is
  vetoed at confirmation (`SocialGroupConfirmation.checkPreConfirm`), which
  costs the whole block.
- After every L1 validator has signed (§3b), remove the duty-migration
  properties explicitly on the next start:

  ```bash
  env -u ORDER_DUTY_MIGRATE_ARGS IMAGE_TAG=<tag> helper/prod/prod-order.sh up
  env -u SOCIAL_DUTY_MIGRATE_ARGS IMAGE_TAG=<tag> helper/prod/prod-social.sh up
  ```

### Step 5: Give L0 the new L1 specs

Read the spec from each fresh L1 chain with `getBridgeBootstrapState` (body
`{}`), then restart L0 with one entry per L1:

```bash
# GENESIS_VALIDATORS is inherited from the live container when omitted; set the
# same list explicitly if your shell/env holds a different value
env -u GENESIS_CSV -u L0_DUTY_MIGRATE_ARGS \
IMAGE_TAG=<same tag as step 2> \
GENESIS_VALIDATORS='<same list as step 2>' \
BRIDGE_BOOTSTRAP_STATES='ordermatch=<ORDER spec>;SOCIAL=<SOCIAL spec>' \
  helper/prod/prod.sh up
```

- **`GENESIS_VALIDATORS` is inherited from the live container** (or a peer)
  when not exported, and a different value than a peer is refused with
  `GENESIS_VALIDATORS differs from ...`. Keep the explicit
  `GENESIS_VALIDATORS='<same list as step 2>'` line above if your shell/env
  holds a different value; it stays part of the genesis hash.
- **`GENESIS_CSV` must not be the payout CSV.** `up` would install that file as
  the genesis distribution on every host. For a chain that was cut from a CSV,
  keep using that same genesis file.
- Before this step, confirm that every validator has signed (§3b). `up` starts
  nodes without the duty-migration properties.
- `up` restarts one node at a time. Nodes with different specs do not
  handshake, so expect finality to pause until all nodes are restarted. Do not
  stop halfway.

This first value is the initial pin. After it, only the recovery advance in §3a
may change it.

### Step 6: Verify and reopen

Complete the checklist in §7, including the automated unit gates, the opt-in
`RemoteBridgeDrillIT` drill and the explicitly labeled manual read-only checks,
before reopening the bridge.

Snapshot runtime remains **off** until new-chain serving credentials exist. If
snapshot serving is required, generate a new `ModuleSelectionManifest`, a new
snapshot QC over the new genesis/checkpoint, and a new trust anchor for the
new chain, then re-enable `snapshot.enabled` and (optionally)
`snapshot.localFloorAdvanceEnabled` one node at a time. Confirm the new
`snapshot.serving.*` values and files match the new genesis and that no old
`snapfloor/floor`, `snapfloor/membership`, `ancckpt/floor_*` or host credential
file survives.

When `snapshot.localFloorAdvanceEnabled=true`, a local floor advance is held
while a queued `postx/p_*` transition or `leak/pending_*` row names a block at
or below the finalized checkpoint. The node keeps the previous floor and logs
one `WARN` after the hold has lasted `snapshot.floorHoldWarnEpochs` finalized
epochs (default 8), including the reason and the epoch the hold began. This is
not a timeout: do not force or hand-write a floor. Recover by letting the
normal confirmation ticks drain the queue or retry the pending inactivity leak;
if the hold does not clear, inspect `postx/p_*` and `leak/pending_*` rows on that
node, resolve the stuck leak/deposit through the normal retry path, and let the
next epoch tick advance the floor. If snapshot serving is not needed, keep
both snapshot flags off.

### Required configuration for the coordinated cut (captured or exported)

Except for `IMAGE_TAG` and the acknowledgement and `*_PREVIOUS_L0_GENESIS`
values, which you pass yourself, each script reads unset values from the live
container. If a container is already gone, export everything listed, including
`DB_PASSWORD`.

| Script | Must be available (exported or in the live container) |
|---|---|
| `prod.sh reset` | `IMAGE_TAG`, `L0_RESET_WITH_L1=true`, `GENESIS_VALIDATORS`, `SERVER_APIKEY` (Mainnet), per-node validator key/keystore, bridge vault config (`BRIDGE_VAULT_PUBKEYS`+`BRIDGE_VAULT_M` or `BRIDGE_VAULT_PUBKEY`, or per-chain `BRIDGE_VAULTS_<CHAIN>_*` including the per-node `..._VAULTPRIKEYHEXLIST`/`OPERATOR_PRIKEYS`), `DB_PASSWORD`, optional notifier settings. `BRIDGE_BOOTSTRAP_STATES` and `POS_WEAKSUBJECTIVITYCHECKPOINT` must be **unset**. |
| `prod-order.sh reset` | `IMAGE_TAG`, `ORDER_RESET_WITH_L0=true`, `ORDER_RESET_KEEP_BIG=0`, `ORDER_PREVIOUS_L0_GENESIS`, `GENESIS_VALIDATORS`, `L1_BOOTSTRAP_PUBKEYS` (unless `ALLOW_NO_L1_BOOTSTRAP=true`), `SERVER_APIKEY` (Mainnet), per-node validator key/keystore, `BRIDGE_VAULT_PUBKEYS`+`BRIDGE_VAULT_M` or `BRIDGE_VAULT_PUBKEY`, `BRIDGE_ISSUANCE_PUBKEY`/`BRIDGE_ISSUANCE_PRIKEY` (set together), `BRIDGE_TRUSTED_L0_SOURCE`, `DB_PASSWORD`, optional notifier settings. |
| `prod-social.sh reset` | `IMAGE_TAG` (required, no default), `SOCIAL_RESET_WITH_L0=true`, `SOCIAL_PREVIOUS_L0_GENESIS`, `GENESIS_VALIDATORS`, `L1_BOOTSTRAP_PUBKEYS`, `SERVER_APIKEY` (Mainnet; refused before `cmd_down` if missing), per-node validator key/keystore, `BRIDGE_VAULT_PUBKEYS`+`BRIDGE_VAULT_M` or `BRIDGE_VAULT_PUBKEY`, `BRIDGE_ISSUANCE_PUBKEY`/`BRIDGE_ISSUANCE_PRIKEY` (set together), `BRIDGE_TRUSTED_L0_SOURCE`, `DB_PASSWORD` (captured from the live env or legacy `--db.password` argument; refused if unreadable and not exported), optional notifier settings. |

`ALLOW_*` variables skip a safety check. Do not use them for a production cut
unless the risk is explicitly accepted.

### Do not

- Drop another chain's database or postgres container by hand. ORDER and SOCIAL
  share one postgres server on each host (`l0-pg` on s2001, `social-pg` on
  s1001 and hk1004). L0 uses `l0eu-pg`. Use each chain's own reset script.
- Restart an old L1 chain against the new L0.
- Mix images. All nodes of a chain must run the same tag, or the mesh forks.

### If the reset fails midway

| Failed at | State | Action |
|---|---|---|
| Any check in §1 | Old chain intact | Fix the cause and run the reset again |
| After the containers were removed | Some databases may be dropped | Export the saved configuration, including `DB_PASSWORD`, and run the same L0 reset again. Dropping a missing database and purging again are safe while another node still has the old database. If no L0 database is readable (all drops succeeded but the run failed before any node created one), also export `L0_PREVIOUS_GENESIS_HASH=<old hash from step 1>`; the reset refuses a malformed hash, a hash conflicting with a readable database, or an override equal to the predicted genesis. If a node already created the new genesis, the readable new hash conflicts with the old override and the reset refuses; restore the backup or complete the cut with `up` instead |
| While starting nodes, before any payout | New chain partly up | If a node already created the new genesis, do not retry `reset` (the readable new hash matches the prediction or conflicts with the old override): fix the node and continue with `up` or `up-one`, exporting `GENESIS_VALIDATORS` and `L0_DUTY_MIGRATE_ARGS` (§3b) because only `reset` sets the latter. If no node created a database yet, fix the node and run the same reset again |
| After the payout started | The new chain holds value | **Do not reset again.** Repair the single node, or resume the payout (§6) |

Going back to the old chains means restoring **every** L0, ORDER and SOCIAL
database from the same window and redeploying the old images. That path has no
script and no tested procedure here. Restored validators may also have lost
their latest signing records and could sign conflicting votes, so plan it
before starting any validator.

---

## 3a. Bridge light client after the re-cut

- The light client is part of each chain's genesis (`bridgeLightClientEnabled`).
  A store written by a `SlotDataCodec` v4 node is refused, so v4 chains cannot
  be upgraded in place. The current version is 5.
- Specs are set through `BRIDGE_BOOTSTRAP_STATES` (or
  `-Dbridge.bootstrapStates`), in the format
  `chainId=epoch:checkpointHashHex:validatorSetHex`, separated by `;`:
  - on L0, one entry per L1: `ordermatch=0:<hash>:<set>;SOCIAL=0:<hash>:<set>`;
  - on each L1: `L0=0:<L0 genesis hash>:<L0 validator set hex>`.
- Specs are not part of the genesis hash, so L0 can receive them after the cut.
  They **are** part of the P2P handshake digest, so every node of a chain needs
  the identical string. A node without a spec cannot mint or anchor.
- On `up`, all three scripts reuse the value from the live container, then from
  a peer, when it is not exported. After `down`, export it yourself.

**Startup guard.** A node stops with `bridge bootstrap preflight FAILED` when
its configured spec differs from the one its store was built with, or when a
source chain already in the store has no configured spec. The error names the
chain. The guard compares only the node's own configuration and database. It
cannot see what other nodes use.

### Vault custody

- Give each L0 node the public vault configuration plus **one** vault private
  key: `BRIDGE_VAULT_OPERATOR_PRIKEYS` (CSV in `L0_HOSTS` order) and
  `BRIDGE_VAULT_OPERATOR_URLS`. A production node holding `>= vaultM` matching
  keys refuses to start. Do not set `bridge.allowColocatedVaultKeys=true`.
- For separate vaults per L1, use `BRIDGE_VAULTS_<CHAIN>_VAULTPUBKEYHEXLIST`,
  `..._VAULTM`, `..._VAULTOPERATORURLS` and `..._OPERATOR_PRIKEYS` (one key per
  L0 host). Single-key forms are `..._VAULTPUBKEYHEX` and `..._VAULTPRIKEYHEX`.
  A chain without its own entry uses the global vault.
- Vault scripts must be distinct per chain. Duplicate or malformed scripts stop
  startup.

### Recovery bootstrap advance

This is **not part of a reset**. Use it when a running light client is older
than the validator withdrawal delay and can no longer verify new proofs. It
needs no re-cut.

1. On the SOURCE chain, read a recent finalized checkpoint spec with
   `getBridgeBootstrapState` and body `{"latestFinalized":true}` (or
   `{"epoch":N}` for a specific finalized epoch). The format stays
   `epoch:checkpointHashHex:validatorSetHex`.
2. Build the complete spec list before restarting. On an existing destination
   node, read the currently retained list with `getBridgeBootstrapState` and
   body `{"sourceChainId":"L0","retained":true}` (use the source chain id
   for that destination; on L0 use the source L1 chain id). The response is
   the pipe-separated list `0:<genesisHash>:<oldSetHex>|N:<checkpointHash>:
   <set>` oldest first, for example `0|5` after one advance. Append the new
   checkpoint segment from step 1, oldest first, to get `0|5|10`. Set that
   exact complete list as the source chain's entry in `BRIDGE_BOOTSTRAP_STATES`
   on **every** node of the destination chain (existing and fresh),
   identically, and restart them together. If a node was already advanced with
   a single new segment, read its full retained list afterwards and switch
   every node to that identical full value before adding any fresh node;
   bootstrap states are part of the handshake digest, so a fresh node given
   `0|5|10` will not handshake with an existing node configured only `10`.
   The startup preflight accepts the advance only when the configured active
   (highest) epoch is strictly newer than the persisted bootstrap marker, no
   persisted proven state is ahead of that epoch, and no checkpoint at that
   epoch conflicts with the stored current/history/branch-snapshot state. It
   then pins the new marker and the node verifies proofs starting at the
   recovery checkpoint (a proof still must finalize a later epoch).
   - An existing store **retains its pre-recovery bootstrap** (the original
     epoch-0 spec is kept in the store next to the new marker), so branch
     replay keeps the historical ancestry and previously confirmed anchors,
     their delayed `VaultReleaseInfo` releases, and historical issuance blocks
     continue to validate.
   - A **fresh node** joining after the advance has no stored history, so it
     needs **every retained checkpoint, oldest first**. Always list every
     retained checkpoint, never drop an intermediate one (`0|5|10`, not
     `0|10` after two advances): a proof accepted under the earlier recovery
     starting at epoch 5 needs that trusted start. Single-spec values remain
     accepted for an existing store (its marker/history keeps the earlier
     checkpoints), but the full retained list is what a newly synced node
     needs.
3. Never downgrade the spec or give nodes different recovery specs: a
   same-epoch change, a move behind **any** proven state (even when the
   history also contains a checkpoint matching the configured epoch), or an
   older epoch after an advance is refused with `bridge bootstrap preflight
   FAILED`. Downgrading a running store still requires a coordinated L0+L1
   fresh-genesis reset.

---

## 3b. Duty-migration properties on a fresh chain

A seed validator is active from epoch 0 but has no signing history, so its node
refuses the first vote: `Refusing to sign: missing duty history on a live chain
for an active validator requires explicit migration`. The chain then **looks
healthy but never finalizes** (`votedStake=0/<total>` in the `CasperService`
logs).

The three `reset` commands add these properties automatically:

```bash
-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0
```

For a manual first start, export them as `L0_DUTY_MIGRATE_ARGS`,
`ORDER_DUTY_MIGRATE_ARGS` or `SOCIAL_DUTY_MIGRATE_ARGS`.

They must not stay on an established chain. The next `up` without the variable
removes them; drop the variable explicitly so an exported value cannot leak
back in:

```bash
env -u L0_DUTY_MIGRATE_ARGS IMAGE_TAG=<tag> helper/prod/prod.sh up
env -u ORDER_DUTY_MIGRATE_ARGS IMAGE_TAG=<tag> helper/prod/prod-order.sh up
env -u SOCIAL_DUTY_MIGRATE_ARGS IMAGE_TAG=<tag> helper/prod/prod-social.sh up
```

Step 5 does this for L0. First confirm on each node that its validator has
signed:

```bash
docker logs <container> 2>&1 | grep 'Migrating missing duty history'
```

---

## 4. Coordinated cut accounting

Old L0 vault collateral and old L1 wrapped balances both disappear.

- Nothing can be carried over. `prod-order.sh reset` refuses
  `ORDER_RESET_KEEP_BIG=1`, because that wrapped BIG would have no L0 lock
  behind it and could never be released. `ORDER_RESET_CARRYOVER` is a retired
  flag ignored by reset.
- Old wrapped BIG cannot be pegged out. `processPegOut` needs the old vault
  row, lock and anchor, which no longer exist.
- Fund the new L1 chains from the new L0, through `prod-order.sh init-setup` or
  a normal peg-in.
- Decide **before** the cut how existing holders are made whole, normally
  through the payout CSV, and settle it before reopening the bridge.

---

## 5. Token and stablecoin state after the cut

Genesis mints only BIG. Tokens, stablecoin policies and their balances must be
created again as normal blocks on the chain that hosts them.

### L0 tokens and stablecoins

L0 accepts `BLOCKTYPE_TOKEN_CREATION` and `BLOCKTYPE_STABLECOIN_POLICY`. There
is no L0 snapshot or carryover tool: record what you need before the cut, then
recreate it after the payout, once a fee wallet is funded. Stablecoins cannot
cross the bridge. L0 and L1 both reject them in `CROSSTANGLE` blocks.

### ORDER tokens

`prod-order-reset.sh` can snapshot and recreate the current non-BIG tokens:

1. Before destroying the old ORDER chain, take a peer-checked snapshot from
   the old ORDER nodes:

   ```bash
   ORDER_RESET_SNAPSHOT_DIR=<root> helper/prod/prod-order-reset.sh snapshot
   ```

   `ORDER_RESET_SNAPSHOT_DIR` is a root; the snapshot command creates a new
   timestamped directory `<root>/<UTC timestamp>` and prints its exact path.
   `--snapshot-dir` on the later `carryover`/`verify` commands expects that
   exact snapshot directory, not the root.

   It records the latest confirmed token creation metadata, multisign sets,
   all token block references needed for domain parents, and the exact
   confirmed unspent non-BIG outputs (`tokens.tsv`, `token_blocks.tsv`,
   `multisignaddress.tsv`, `token_utxos.tsv`). The snapshot must be retained
   outside the databases that the reset drops.

2. Run the coordinated L0+ORDER+SOCIAL cut, verify the fresh ORDER genesis
   validators are attesting, and make sure the fresh ORDER chain has a
   confirmed beacon and a fee wallet with enough fresh BIG for the current v1
   fee schedule. Do not carry old BIG across the cut.

3. Recreate the tokens on the fresh ORDER chain with the issuer tokenid keys,
   domain authority keys and fee key:

   ```bash
   ORDER_RESET_SIGNER_KEYS='<wallet-or-keystore specs>' \
   ORDER_RESET_FEE_KEY='<fee key spec>' \
     helper/prod/prod-order-reset.sh carryover --snapshot-dir <root>/<UTC timestamp>
   ```

   The tool submits one fresh index-0 `TOKEN_CREATION` block per token,
   parents before children, with the exact unspent output scripts and amounts,
   then verifies that the confirmed token id set and non-BIG UTXO multiset
   match the snapshot.

Caveats:

- `prod-order-reset.sh reset` is still retired. Only `snapshot`, `carryover`
  and `verify` are usable; the new coordinated reset still uses
  `prod-order.sh reset --yes` with `ORDER_RESET_WITH_L0=true` and
  `ORDER_RESET_KEEP_BIG=0`.
- Recreating a token is not a genesis carry-over and does not preserve old BIG
  or old bridge locks. The fee wallet must be funded from the fresh L0.
- The snapshot carries the current token metadata and unspent outputs, not
  every historical token creation block and not stablecoin policy blocks or
  security-action history. If any token depends on `BLOCKTYPE_STABLECOIN_POLICY`,
  snapshot and reapply those policies explicitly before reopening transfers
  (on L0 or ORDER, whichever hosts the token after the cut).
- A token block must fit the maximum block size; a token with too many UTXOs
  cannot be recreated in one block and needs a different migration plan.
- The tool requires the issuer tokenid key plus a domain authority key for
  each token. Without those keys, token recreation cannot run; plan the
  off-chain holder migration before resetting.

---

## 6. Genesis payout ceremony (fresh L0 has no funded wallets)

With an empty `GENESIS_CSV`, the whole supply sits in the 2-of-3 ceremony
multisig until this payout runs. A chain cut from a genesis CSV skips this
section.

- Tool: `helper/prod/genesis-payout.sh`. Target node: `L0_URL` (default
  `https://eu1.bigtangle.org`).
- Offline verifier: `helper/prod/initprodtest.sh check`.
- Keys: `genesis-{0,1,2}.env` (seeds, chmod 600, never commit) and the public
  record `genesis-2of3.env`. The scripts default to `/home/jcui/validators`.
  `prod.md` §11 lists `/home/jcui/keys/validators`. Set `GENESIS_KEYDIR` to the
  directory that really holds them.
- Pass `GENESIS_VALIDATORS='<L0 list>'` to every call. It is part of the genesis
  hash, and without it `preflight` aborts with "wrong chain".

> **`GENESIS_CSV` has two meanings.** For `genesis-payout.sh` it is the payout
> list. For `prod.sh` it is the genesis distribution. If the payout value is
> still exported, the next `prod.sh up` or `reset` installs it as genesis. Pass
> it inline only.

- [ ] `initprodtest.sh check` exits 0 and prints `PASS=12 FAIL=0` when every
      optional check runs (keys, genesis record, dry-run crypto proof, guards);
      the script's final summary is authoritative if an optional check is
      skipped. Do not start the ceremony red.
- [ ] Build from the deployed commit first (`mvn -q package -DskipTests`):
      the tool recomputes genesis locally, so its jar must match the
      deployed image - a stale jar fails safe (preflight aborts on hash
      mismatch, bad spends never confirm) but wastes the ceremony window.
      The tool checks the local jar version against `IMAGE_TAG` when that is
      exported (refuse unless `L0_GENESIS_ALLOW_JAR_MISMATCH=true`) and
      refreshes its unpacked cache when the jar SHA-256 changes.
- [ ] `genesis-payout.sh genesis` - offline record. Compare
      `EXPECTED_GENESIS` with `genesis-2of3.env` and with the node's block
      (fetch `<L0>/getBlockByHash`). Mismatch = wrong build or wrong
      `genesisPub` order - stop.
- [ ] Prepare the distribution CSV and pass it inline to each
      `genesis-payout.sh` call (`GENESIS_CSV=<file> genesis-payout.sh ...`). The
      default is the prodsim file, which is not the prod distribution. Do not
      `export` it (see the warning above). Include every seed validator's bond
      (§3 step 3) and the ORDER init-setup funding wallet. Addresses listed in `GenesisOutputExclude.csv`
      (default: next to the CSV) are skipped from pay, sum, batches and verify.
      Hard rule, enforced by preflight:
      **CSV sum + batch fees must fit `BigtaiCoinTotal`** (1e17 sat).
      The prodsim snapshot sums above it and can never be paid from this
      genesis - trim the prod CSV first.
- [ ] `genesis-payout.sh preflight` - read-only gates, all must pass:
      node genesis hash/script/value match, sum+fees fit, L0 finality at/above
      the coinbase-maturity gate (`MATURITY_DEPTH`, default 100 =
      `spendableCoinbaseDepth` - this also proves chain liveness before any
      funds move), already-funded report.
- [ ] `genesis-payout.sh payout` - pays in batches (`BATCH_ROWS`, default
      200/tx), each waiting for its block before the next is built; every
      batch txHash is printed - **keep the console log** (it is the recovery
      record alongside the progress file). Interrupt = safe stall: resume by
      re-running (progress file), by `resume <batchTxHash>` → `CHANGE_OUTPOINT`,
      or explicit `CHANGE_OUTPOINT=block:tx:index:value`. An invalid tx never
      confirms; funds stay put.
- [ ] `genesis-payout.sh verify` - exit 0 iff every CSV row holds >= its
      value (confirmed BIG). Only then bond the validators (§3 step 3) and
      continue with the L1 cuts. (`initprodtest.sh e2e --yes`
      runs preflight→payout→verify as one logged strict pass; pass
      `GENESIS_VALIDATORS='<L0 list>'` in its environment, e.g.
      `GENESIS_VALIDATORS='<L0 list>' initprodtest.sh e2e --yes`, because the
      inline value is not forwarded to the nested payout calls otherwise.)
- [ ] **Check for leftover supply before touching the seeds.** If the CSV sum
      plus fees is below the total, the last batch returns the rest to the
      ceremony multisig (`CHANGE_SAT` in `preflight`, `REMAINING_SAT` after
      `payout`). Destroying the seeds then burns it permanently. Either add a
      treasury row so that `CHANGE_SAT=0`, or keep the seeds.
- [ ] Destroy the seeds only when nothing remains in the multisig **and** the
      next cut will use a new `genesisPub`. A later reset with the same
      `genesisPub` needs these same seeds.

Never run the payout against a chain whose genesis you have not verified.

---

## 7. Post-reset verification checklist

**L0**
- [ ] `prod.sh status`: every node running, API, readiness, chain and HTTPS up.
- [ ] Every node reports the same genesis hash, and it is not the old one.
- [ ] Finalized length (`getChainNumber`) keeps growing.
- [ ] Snapshot runtime is either disabled (`snapshot.enabled=false`,
      `snapshot.localFloorAdvanceEnabled=false`) or re-enabled only with new
      `snapshot.serving.*` manifest/QC/trust-anchor artifacts regenerated for
      the new genesis; no old credential file or old `snapfloor`/`floor_*`
      state is reused. Verify the effective config and that snapshot serving
      readiness reports healthy only after the new floor is committed.
- [ ] Payout complete: `verify` exits 0, and leftover supply is accounted for
      before any seed is destroyed (§6).
- [ ] Every seed validator has a real confirmed bond and is attesting.
- [ ] Duty-migration properties are gone from every L0 container (§3b).
- [ ] External validators and observers are on the new genesis.
- [ ] Required L0 tokens and policies are recreated (§5).

**L1**
- [ ] `prod-order.sh status` and `prod-social.sh status`: every node up on the
      new genesis, finalizing, no restart loop.
- [ ] No continuing `Peg-in polling failed` or `Anchor watcher failed`
      warnings, and no `duplicate kafka consumerIdSuffix` error.
- [ ] Every L1 seed validator has a real confirmed bond.
- [ ] Duty-migration properties are gone from every L1 container (§3b).
- [ ] Required ORDER tokens are recreated and verified (§5).
- [ ] If the app is expected to show on-chain social state, the IDIF records
      were re-anchored after the cut (Step 4) and `social_groups` /
      `social_group_members` on SOCIAL match the backend's groups.

**Bridge — common checks**
- [ ] `BRIDGE_BOOTSTRAP_STATES` is identical on all nodes of each chain, and
      each value matches `getBridgeBootstrapState` on its source chain.
- [ ] `getBridgeState` works for each source chain: `ordermatch` and `SOCIAL`
      on L0, `L0` on each L1.

**Bridge — automated unit gates** (run before the drill/reopen)
- [ ] Plain vault-script spend outside a valid `VaultReleaseInfo` is rejected:
      `VaultSpendPolicyEnforcementTest#vaultSpendOutsideTheAuthorizedShapeIsRejected`,
      `BridgeVaultSpendPolicyTest#aVaultSpendInATransferBlockIsRejected`,
      `BridgeVaultSpendPolicyTest#aCrosstangleVaultSpendWithoutReleaseInfoIsRejected`.
- [ ] Cross-chain vault peg-in/output is rejected:
      `BridgeVaultSpendPolicyTest#aPegInNamingAnotherChainsVaultIsRejected`,
      `BridgeVaultSpendPolicyTest#aReleaseNamingAnotherChainsVaultScriptIsRejected`.
- [ ] More than 64 validators is rejected:
      `BridgeValidatorLimitTest#anOverLimitValidatorSetCannotBeEncodedOrSnapshotted`,
      `BridgeValidatorLimitTest#aServerOverTheLimitIsRecognizedAsUnsupportedQuorum`,
      `BridgeValidatorLimitTest#everyLayerSharesTheSameValidatorMaximum`.
- [ ] A vote without a valid bridge sidecar cannot count toward finality:
      `CasperBridgeSidecarFinalityTest#missingInvalidOrUnverifiableSidecarCannotCountForFinality`.
- [ ] A withheld operator key cannot release, and one node cannot reach the
      threshold: `VaultReleaseCustodyTest#threeOfThreeWithAWithheldKeyCannotRelease`,
      `VaultReleaseCustodyTest#oneNodeAloneCannotReachThreshold`.
- [ ] A node started with the full threshold key list refuses startup:
      `VaultReleaseCustodyTest#startupGuardRefusesThresholdKeysOnOneNodeUnlessDevOptOut`.

  Representative commands:

  ```bash
  mvn -pl bigt-ai-bridge test -Dtest='BridgeVaultSpendPolicyTest,BridgeValidatorLimitTest,VaultReleaseCustodyTest'
  mvn -pl bigt-ai-servercore test -Dtest='CasperBridgeSidecarFinalityTest,VaultSpendPolicyEnforcementTest'
  ```

**Bridge — opt-in deployed drill**
- [ ] `RemoteBridgeDrillIT` passes its positive legs (lock, mint, burn, anchor,
      release with the L1 pause) and the C2 hostile-anchor leg, as described
      in `plan/verification/2026-12-25-bridge-review/README.md`. It leaves the
      README §5 read-only list to the unit gates above and the manual checks
      below.

**Bridge — manual read-only checks on the drill stack**
- [ ] **Manual:** a plain L0 transfer spending a vault output is rejected.
- [ ] **Manual:** a peg-in output paying a different chain's vault script is
      rejected.
- [ ] **Manual:** a certificate or activation snapshot with more than 64
      validators is rejected.
- [ ] **Manual:** a vote without a valid bridge sidecar on a light-client chain
      does not count toward finality.
- [ ] **Manual:** stop one operator holding a required key; the burn does not
      release. Resume the operator and confirm the release completes from
      independent partial signatures.
- [ ] **Manual:** a node started with the full threshold key list refuses
      startup instead of signing alone.
- [ ] **Manual:** a small real peg-in (L0 lock to L1 mint) succeeds.

**Close-out**
- [ ] Holder migration is settled (§4) and the bridge is announced as open.
- [ ] New genesis hash, `GENESIS_VALIDATORS`, image tag and bridge specs are
      recorded for the next deploy.
- [ ] The saved environment files from step 1 are deleted or stored encrypted.
