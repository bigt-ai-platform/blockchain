# L0 Reset Runbook — fresh L0 genesis (coordinated L0 + L1 light-client cut)

This is the L0 procedure (`prod.sh reset --yes`). ORDER has its own runbook in
[`reset-order.md`](reset-order.md); SOCIAL has its own reset command. The
three resets are separate operations but must run in the same window because
the bridge light client is genesis-fixed on every chain.

The decentralized bridge light client is **genesis-fixed** on L0 and every L1
chain (`Layer0Params`, `OrderMatchL1Params`, `SocialL1Params`). Each L1 chain
stores L0's bootstrap state in its branch snapshots and uses it to verify L0
finality/inclusion proofs; L0 does the same for each source L1 chain per
generation. Re-cutting L0 alone therefore **breaks the bridge**: keeping the
old L0 bootstrap rejects every new L0 proof, and changing it creates two
conflicting epoch-0 checkpoints in the same branch history (and a freshly
synced node reaches a different verdict).

`prod.sh reset` now refuses a standalone L0 re-cut unless
`L0_RESET_WITH_L1=true` is set to confirm that L0 **and every L1 chain**
(ORDER and SOCIAL) are re-cut together in the same window. `prod-social.sh
reset` and `prod-order.sh reset` likewise refuse an L1-only reset unless it is
part of a coordinated L0+L1 cut. Do not keep L1 running across an L0 re-cut.

Companion to `prod.md` (deployment), `reset-order.md`, and `golive-plan.md`.

---

## 1. What `prod.sh reset --yes` does (with L0_RESET_WITH_L1=true)

Per node (`prod.sh` `cmd_reset`):

- refuses to start unless `L0_RESET_WITH_L1=true` confirms the coordinated cut
  (the failure is before any container, database or Kafka topic is touched);
- requires an explicit `IMAGE_TAG` (there is no live-container fallback) and
  pulls it on every host before `cmd_down`; a pull failure leaves the old
  chain intact;
- refuses a non-empty `BRIDGE_BOOTSTRAP_STATES` before any destructive step:
  a fresh L0 store must start with no L1 bootstrap specs, then receive the new
  specs after the L1 chains are re-cut. A stale exported value would otherwise
  be pinned into the new store and refuse the real post-cut specs;
- captures and validates every node's live configuration (`SERVER_APIKEY`,
  `DB_PASSWORD`, vault custody keys including per-chain `BRIDGE_VAULTS_*` and
  per-node operator private keys, validator key/keystore, notifier) **before**
  `cmd_down` removes the containers. It refuses the reset before dropping
  anything when a Mainnet API key, a `POS_DUTY` validator key or any bridge
  vault configuration is missing. The old chain's weak-subjectivity checkpoint
  is never carried into the fresh genesis: an exported
  `POS_WEAKSUBJECTIVITYCHECKPOINT` is refused (an unknown pin would install an
  old block as finalized, or block startup at epoch 0);
- validates `UPGRADE_ORDER`, notifier key settings (`NOTIFY_HMAC_KEY_FILE`,
  `NOTIFY_REQUIRE_SIGNATURE`), the Kafka purge helper (or the explicit
  `RUN_KAFKA=false ALLOW_KAFKA_PURGE_SKIP=true` opt-out) and the local
  `GENESIS_CSV` path and `GENESIS_EXPECTED_SHA256` before `cmd_down`;
- with Kafka enabled, also runs the helper's read-only broker and controller
  quorum check (`prod-kafka.sh check`) with the same environment as the purge
  before `cmd_down`: an unreachable broker, bad SSH access, a renamed broker
  container, no elected controller leader or fewer than a majority of the
  metadata-quorum voters reachable on their controller listeners refuses the
  reset while every node and database is still intact, instead of surfacing
  only after `cmd_down` and the database drops (one broker alone can still
  answer `kafka-topics --list` from cached metadata while the controllers
  cannot commit the purge's topic delete/recreate);
- verifies on every host that its postgres container is running and accepts
  `psql` as `DB_USERNAME` before `cmd_down`, so a stopped, renamed or
  unreachable server on a later host never aborts after the nodes are removed
  or earlier databases are dropped (all three reset scripts do this). The
  SOCIAL preflight uses a read-only container lookup: it never starts a
  stopped pinned container and never auto-creates a missing one, so a stopped
  or missing server is refused rather than silently replaced;
- refuses to start unless `GENESIS_VALIDATORS` is set (or can be inherited
  from the running mesh). A fresh PoS chain cannot author its first beacon
  without the bootstrap list, and the list is part of the genesis hash. The
  old `L0_GENESIS_VALIDATORS` name is still accepted as an alias;
- refuses a stale staged `/data/l0-genesis.csv` when `GENESIS_CSV` is empty —
  that file would silently become the new genesis. Remove it on every host,
  or set `ALLOW_STALE_GENESIS=true` to keep it deliberately. A configured
  `GENESIS_CSV` is copied to `/data/l0-genesis.csv` on every host only after
  `cmd_down` and its checksum verified there, so a failed preflight or image
  pull leaves the live mounted CSV unchanged. When `GENESIS_CSV` is empty
  (including with `ALLOW_STALE_GENESIS=true`), the kept CSV is compared
  read-only across every host before `cmd_down`; a divergent layout refuses
  the reset while the old chain still serves;
- stops + removes the `l0-server` container;
- `DROP DATABASE ... WITH (FORCE)` for each node's L0 database
  (`DB_NAME`, or the per-node `L0_DB_NAMES`). The dedicated postgres container
  and its data directory are kept; the empty database is recreated on the
  next start, so `createNewStore` runs and mints the fresh genesis;
- **purges the L0 Kafka topics** (`bigtangle-{blocks,transactions,attestations}-L0`)
  via `kafka/prod-kafka.sh purge` — delete + recreate, dropping all retained
  data. The mirror keeps data forever (`retention.ms=-1`), so without this the
  pre-reset blocks replay on every node and can never connect (endless
  `chain-connect deferral` / `Beacon isDirectlyMissing` churn). Only
  `SERVER_CHAIN` topics are touched, so the co-located SOCIAL log and its
  committed offsets are untouched. Skip only with the explicit opt-out
  `RUN_KAFKA=false ALLOW_KAFKA_PURGE_SKIP=true` (without it the reset refuses,
  because stale pre-reset blocks would replay forever);
- runs `cmd_up`: fresh DB mints the code-default genesis (total supply to
  the ceremony 2-of-3 multisig, `MainNetParams.genesisPub` — `GENESIS_CSV`
  defaults to empty; set it explicitly for legacy prodsim-style per-address
  minting), nodes restart with the pinned image. Wallets are funded
  afterwards — see §6.

Consequences on L0: new genesis, chain height back to ~0, old balances,
anchors, vault rows, withdrawals and validator deposits are gone. The fresh
L0 bootstrap validator set comes from `GENESIS_VALIDATORS`, written as
genesis stake rows when `createNewStore` runs; those seeds can author the
first beacon without a separate manual re-stake. Any additional or replacement
validators must be staked normally after the fresh chain reaches finality. The
L0 Kafka topics are deleted + recreated (see above), so their pre-reset log is
gone. The companion ORDER/SOCIAL resets drop their databases and purge their
own topics as part of the same coordinated cut.

---

## 2. Why an L0-only reset is refused now

The older claim that "L1 survives an L0 reset" is false under the light-client
bridge. The L1 chain's own consensus state lives in its database, but its view
of L0 is a **chain-derived light client**:

- `L1CrosstangleHandler` and `BridgeLightClientStore` verify every L0 mint,
  update and self-anchor against L1's branch snapshots, which were seeded from
  the L0 bootstrap supplied at L1 genesis. Keeping the old bootstrap rejects
  every proof from the fresh L0; changing the bootstrap makes branch replay see
  two different epoch-0 checkpoints and produces conflicting-verdict forks.
- An L1 reset that keeps L0 has the mirror problem: L0's per-source-chain
  bootstrap and lock records must remain consistent with the L1 ledger that is
  being re-cut. The C1 genesis-committed lock list and the startup bootstrap
  guard keep that consistent, but scripts still require the
  coordinated acknowledgement (`ORDER_RESET_WITH_L0=true`,
  `SOCIAL_RESET_WITH_L0=true`, `L0_RESET_WITH_L1=true`) and a full bootstrap
  update on every node.

---

## 3. Procedure

L0 and every L1 chain are re-cut in one coordinated window. Order matters:

1. Back up every L0/ORDER/SOCIAL database and record the current bootstrap
   specs (`getBridgeBootstrapState` on each chain) before destroying anything.
   Record each L1 chain's old L0 genesis hash for the reset guard
   (`ORDER_PREVIOUS_L0_GENESIS`, `SOCIAL_PREVIOUS_L0_GENESIS`), then clear the
   old exported value with `unset BRIDGE_BOOTSTRAP_STATES` (also remove it from
   any env file you source). **Leave the running L0, ORDER and SOCIAL
   containers in place** so each reset script can capture the full per-node
   configuration from its live container before it calls `cmd_down`; do NOT run
   `prod*.sh down` first (after `down` there is nothing to capture). If the
   containers are already gone, export every required value listed below.
2. Reset L0 (destructive — requires `--yes` and the coordinated
   acknowledgement, and refuses a set `BRIDGE_BOOTSTRAP_STATES`):
   `L0_RESET_WITH_L1=true IMAGE_TAG=<tag> helper/prod/prod.sh reset --yes`.
   L0 starts with no L1 bootstrap specs. Wait for `prod.sh status` healthy on
   **all** L0 nodes with finality advancing, then run the genesis payout
   ceremony (§6). The bootstrap validator set is seeded from
   `GENESIS_VALIDATORS`; verify its duties and finality, then stake any
   additional validators after the fresh chain is finalizing.
3. Reset each L1 chain in the same window. Each script reads the fresh L0
   bootstrap spec directly from L0, verifies its genesis hash differs from the
   recorded old one, and passes **exactly** that spec to the fresh L1 nodes:
   - ORDER: `ORDER_RESET_WITH_L0=true ORDER_RESET_KEEP_BIG=0
     ORDER_PREVIOUS_L0_GENESIS=<old L0 hash>
     IMAGE_TAG=<tag> helper/prod/prod-order.sh reset --yes` (a coordinated
     reset must not carry over or re-mint old BIG; there is no old L0 vault
     collateral left — use `init-setup` against the fresh L0 after the fresh
     L0 validators are finalizing and funded by the payout).
   - SOCIAL: `SOCIAL_RESET_WITH_L0=true
     SOCIAL_PREVIOUS_L0_GENESIS=<old L0 hash>
     IMAGE_TAG=<tag> helper/prod/prod-social.sh reset --yes`.
     `IMAGE_TAG` is required (there is no baked-in default); the script pulls
     it on every host before `cmd_down` and reuses that pulled image in
     `start_one`. A registry outage after the drop can only fall back to the
     cached pinned tag when that tag is already present on the host. A
     non-default DB password is recovered
     from the live container's `DB_PASSWORD` env or its legacy
     `--db.password=...` argument and passed to the fresh node as
     `-e DB_PASSWORD`; if a live container cannot be read and no explicit
     `DB_PASSWORD` was exported, the reset refuses before `cmd_down`.
4. Only after every L1 chain is re-cut, read the new bootstrap specs with
   `getBridgeBootstrapState` on each chain and add L0's source-chain specs to
   **every** L0 node:
   `BRIDGE_BOOTSTRAP_STATES='ordermatch=<ORDER spec>;SOCIAL=<SOCIAL spec>'`
   (include every other L1). Start/restart L0 with that value. The fresh ORDER
   and SOCIAL nodes already received `L0=0:<L0 genesis hash>:<L0 validator set
   hex>` from their reset; verify it matches `getBridgeBootstrapState` on L0
   and has the same value on every node. Adding these specs on the fresh L0's
   first restart is the initial bootstrap pin. After that, never change an
   already pinned bootstrap to another genesis or older epoch: startup refuses
   it with `bridge bootstrap preflight FAILED` (see §3a).
5. Verify `getBridgeState` on every chain and run the bridge drill
   (`RemoteBridgeDrillIT`) before opening the bridge. The bridge carries BIG
   only; L0-hosted stablecoins must not be routed through it.

### Required configuration for the coordinated cut (captured or exported)

Each reset script reads anything left unset from the live container before
`cmd_down`, then validates it before stopping containers or dropping databases.
If a container is already gone, export the values yourself. A missing bridge
vault configuration is a hard refusal in all three scripts.

| Script | Must be available (exported or in the live container) |
|---|---|
| `prod.sh reset` | `IMAGE_TAG`, `L0_RESET_WITH_L1=true`, `GENESIS_VALIDATORS`, `SERVER_APIKEY` (Mainnet), per-node validator key/keystore, bridge vault config (`BRIDGE_VAULT_PUBKEYS`+`BRIDGE_VAULT_M` or `BRIDGE_VAULT_PUBKEY`, or per-chain `BRIDGE_VAULTS_<CHAIN>_*` including the per-node `..._VAULTPRIKEYHEXLIST`/`OPERATOR_PRIKEYS`), `DB_PASSWORD`, optional notifier settings. `BRIDGE_BOOTSTRAP_STATES` and `POS_WEAKSUBJECTIVITYCHECKPOINT` must be **unset**. |
| `prod-order.sh reset` | `IMAGE_TAG`, `ORDER_RESET_WITH_L0=true`, `ORDER_RESET_KEEP_BIG=0`, `ORDER_PREVIOUS_L0_GENESIS`, `GENESIS_VALIDATORS`, `L1_BOOTSTRAP_PUBKEYS` (unless `ALLOW_NO_L1_BOOTSTRAP=true`), `SERVER_APIKEY` (Mainnet), per-node validator key/keystore, `BRIDGE_VAULT_PUBKEYS`+`BRIDGE_VAULT_M` or `BRIDGE_VAULT_PUBKEY`, `BRIDGE_ISSUANCE_PUBKEY`/`BRIDGE_ISSUANCE_PRIKEY` (set together), `BRIDGE_TRUSTED_L0_SOURCE`, `DB_PASSWORD`, optional notifier settings. |
| `prod-social.sh reset` | `IMAGE_TAG` (required, no default), `SOCIAL_RESET_WITH_L0=true`, `SOCIAL_PREVIOUS_L0_GENESIS`, `GENESIS_VALIDATORS`, `L1_BOOTSTRAP_PUBKEYS`, `SERVER_APIKEY` (Mainnet; refused before `cmd_down` if missing), per-node validator key/keystore, `BRIDGE_VAULT_PUBKEYS`+`BRIDGE_VAULT_M` or `BRIDGE_VAULT_PUBKEY`, `BRIDGE_ISSUANCE_PUBKEY`/`BRIDGE_ISSUANCE_PRIKEY` (set together), `BRIDGE_TRUSTED_L0_SOURCE`, `DB_PASSWORD` (captured from the live env or legacy `--db.password` argument; refused if unreadable and not exported), optional notifier settings. |

Export `BRIDGE_BOOTSTRAP_STATES` only with the **new** bootstrap specs after
each chain is re-cut (§3 step 4); never carry the old value through a reset.
`IMAGE_TAG` has no live-container fallback: export it explicitly for every
reset command. `ALLOW_*` variables are emergency/test opt-outs; do not use
them for a production L0 cut unless the risk is explicitly accepted.

Do NOT do any of the following:

- do NOT drop/recreate another chain's database without its own explicit reset
  (`prod-social.sh reset` / `prod-order.sh reset` with the coordinated
  acknowledgement) — on s2001 `social` shares `l0-pg` with L0;
- do NOT restart a kept L1 chain with an old `BRIDGE_BOOTSTRAP_STATES` after
  re-cutting L0; every node must receive the new spec;
- do NOT mix images: the light-client consensus rules are from genesis and a
  mixed mesh forks.

---

## 3a. Bridge light client after the re-cut (2026-12-24 review)

Both chains run the decentralized bridge light client, which is **genesis-fixed**
(`bridgeLightClientEnabled` is part of the genesis digest of `Layer0Params` and
`OrderMatchL1Params`). Two consequences for this reset:

1. **Every node must run the image with `SlotDataCodec` v5.** A store written by
   a version-4 node is refused by the replay preflight
   (`ConsensusHistoryPreflight`), so L0 and every L1 chain are re-cut from
   genesis; a v4 chain cannot be upgraded in place.
2. **Every node needs the source chain's bootstrap spec**, supplied identically
   to every node of the chain through `BRIDGE_BOOTSTRAP_STATES` (or
   `-Dbridge.bootstrapStates`), format
   `chainId=epoch:checkpointHashHex:validatorSetHex;...`:
   - on L0: one `chainId=<L1 chain id>` entry per source L1 chain, e.g.
     `ordermatch=0:<L1 genesis hash>:<L1 validator set hex>` (separate multiple
     L1 chains with `;`);
   - on L1: `L0=0:<L0 genesis hash>:<L0 validator set hex>`.

   The spec is what `getBridgeBootstrapState` returns (`{"text": "0:<hash>:<set>"}`)
   on the SOURCE chain (or `BridgeProofService.buildBootstrapSpec`). Bootstrap
   states are deliberately NOT part of the genesis hash (only the P2P consensus
   digest commits them), so they can be added after the cut - but a node without
   its spec fails closed (no mint, no anchor), and nodes with different specs do
   not handshake.

Startup bootstrap guard (2026-12-26 review): every node refuses to start when
- the configured bootstrap for a source chain differs from the bootstrap its
  store was built from,
- the store holds light-client state for a source chain that has no configured
  bootstrap (missing or partly configured `BRIDGE_BOOTSTRAP_STATES`), or
- a stored source chain is dropped from the configured bootstrap map.

Recovery bootstrap advance (2026-12-27 review): a light client older than the
validator withdrawal delay cannot verify new proofs from its old checkpoint. To
recover without re-cutting either chain:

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

The node checks only its own configured value against the persisted state; it
cannot see the live container and does not check whether a live container had
a value. The reset/restart scripts inherit `BRIDGE_BOOTSTRAP_STATES` from the
live container (then a peer) when the operator does not export it, which keeps
a rolling restart consistent; if the container was already removed with
`down`, export the spec explicitly. Resets never inherit the old value: L0
refuses a stale exported value and starts empty, while ORDER/SOCIAL fetch the
fresh L0 spec directly.

`BridgeLightClientStore.assertStoredBootstrapMatches` is called by every
`BeforeStartup`/`OrderMatchBeforeStartup` after the replay preflight. The
check reads the persisted bootstrap marker, the stored current state, or any
stored history/journal/branch-snapshot key; the error names the affected
source chain and says to add the missing spec or reset L0 and L1 together.
`prod.sh`, `prod-order.sh` and `prod-social.sh` inherit
`BRIDGE_BOOTSTRAP_STATES` from the live container (then a peer) when the
operator does not export it, so a secretless restart keeps the value; resets do
not inherit the old value. All three reset scripts capture the rest of the
per-node configuration from the live container before `cmd_down` (§3), and
refuse to proceed when the bridge vault configuration is missing.
Keeping old and new source-L1 generations side by side for
historical-anchor replay is **not implemented**; it is an approval-gated L0
consensus change, and L1-only resets remain refused. A standalone L0 or L1
reset is refused by the scripts; the coordinated cut sets
`L0_RESET_WITH_L1=true`, `ORDER_RESET_WITH_L0=true` or
`SOCIAL_RESET_WITH_L0=true` only after acknowledging that every chain is being
re-cut together.
Verify `getBridgeState` on both chains, then run the bridge drill (local
harness: `RemoteBridgeDrillIT`, see
`plan/verification/2026-12-25-bridge-review/README.md`) before opening the
bridge to users. The fresh genesis enforces the Phase 2 rules from block 0:
every node must run the identical image, the genesis vault script map must
hold one distinct script per chain (duplicates/malformed scripts fail
startup), plain vault spends are rejected, and light-client votes require a
bridge sidecar. Use the checklist in that README for the preflight and
negative checks. For C4 vault custody, give each L0 operator node the public
vault configuration plus ONE vault private key
(`BRIDGE_VAULT_OPERATOR_PRIKEYS` is a per-host CSV parallel to `L0_HOSTS`),
and pass `BRIDGE_VAULT_OPERATOR_URLS` with the L0 operator API bases. A
production node holding `>= vaultM` matching keys now refuses to start; do not
set `bridge.allowColocatedVaultKeys=true` in production. When one L0 mesh
releases for several destination chains, configure custody per chain with
`BRIDGE_VAULTS_<CHAIN>_VAULTPUBKEYHEXLIST`, `..._VAULTM`,
`..._VAULTOPERATORURLS` and the per-host CSV
`BRIDGE_VAULTS_<CHAIN>_OPERATOR_PRIKEYS` (one key per L0 host, in `L0_HOSTS`
order; also the single-key `..._VAULTPUBKEYHEX` / `..._VAULTPRIKEYHEX` and
explicit `..._VAULTPRIKEYHEXLIST` forms). `prod.sh` forwards these per-chain
settings to every L0 container and preserves the live values on restart; an
absent chain entry inherits the global vault configuration.

The sixth-pass (2026-12-25) rules are also genesis-fixed and require the same
image on every node: the bridge recent-start window is measured from the
branch's latest light-client state (not the proof's own target), standalone
light-client updates are validated by the same verifier confirmation uses,
the shared active-validator set is capped at 64 with a deterministic activation
queue, unreadable bridge sidecar data defers instead of being skipped, and
vault release submissions are serialized per vault. F5 (bridge sidecar
slashing) is design-only and not part of this cut.

**3. Duty-migration properties are mandatory on a fresh cut.** A genesis
validator seed has `activatedEpoch=0 <= chainEpoch`, so `ValidatorDutyService`
refuses its first vote (`Refusing to sign: missing duty history on a live chain
for an active validator requires explicit migration`) and the fresh chain
produces blocks but never justifies or finalizes an epoch
(`votedStake=0/<total>` in the `CasperService` justification diagnostics).
Every node of the fresh chain must start with
`-Dpos.duty.migrateLegacy=true -Dpos.duty.migrateLegacyFloorEpoch=0`
(L0: `L0_JAVA_OPTS`, ORDER: `JAVA_OPTS`, SOCIAL: the same variable its script
forwards). `prod.sh`/`prod-order.sh`/`prod-social.sh reset` inject the matching
`*_DUTY_MIGRATE_ARGS` automatically and the local harness already passes both
(`helper/fulltest/remote.sh`). A manual first start must set them explicitly;
without them the cut looks healthy and never finalizes. Remove the properties
once each seed has logged its first migration WARN and holds a duty guard row.

---

## 4. Coordinated cut accounting (no old L0 vault collateral)

Every chain is re-cut from genesis in a coordinated cut, so old L0 vault
collateral and old L1 wrapped balances are both gone. Fresh L0 can now host
stablecoin token creation and policy blocks (`BLOCKTYPE_TOKEN_CREATION` and
`BLOCKTYPE_STABLECOIN_POLICY` are in `Layer0Params`), but old L0 token and
stablecoin state is not carried by genesis and the bridge remains BIG-only.
`prod-order.sh reset`
therefore refuses `ORDER_RESET_KEEP_BIG=1` / `ORDER_RESET_CARRYOVER=1` under
`ORDER_RESET_WITH_L0=true`: carrying over old BIG (or re-minting old locks)
would create wrapped BIG with no matching L0 lock to burn against, which could
never be released. The coordinated procedure uses `ORDER_RESET_KEEP_BIG=0`,
waits for the fresh L0 genesis-validator set and payout, then funds the fresh
L1 chain from fresh L0 funds through `prod-order.sh init-setup` (or the normal
peg-in flow).

There is no bridge path for pre-reset wrapped balances to return to the fresh
L0: `processPegOut` requires the old vault row, the old lock outpoint and the
confirmed old anchor, none of which exist after an L0 re-cut. Holders must be
made whole off-chain by the operator's chosen migration (fresh L0 funding and
fresh peg-in) before the bridge is reopened.

---

## 5. Token and stablecoin state after the cut

Neither genesis path carries token creation blocks or token UTXOs: the L0
`GENESIS_CSV` path and ORDER bootstrap mint only BIG, and the reset tooling
does not replay token state. Token creation blocks, stablecoin policies and
their UTXOs are **not** genesis init state; they must be created as normal
post-genesis blocks on whichever chain hosts them.

### L0 token and stablecoin state

Fresh L0 allows `BLOCKTYPE_TOKEN_CREATION` and
`BLOCKTYPE_STABLECOIN_POLICY`, so stablecoins can be issued and governed on
L0 after the cut. There is no L0 token snapshot/carryover helper: recreate any
required L0 token, stablecoin metadata and policy explicitly as normal
post-genesis blocks after genesis payout and fee funding. Stablecoin value is
rejected in `CROSSTANGLE` on both L0 and L1, so the BIG bridge cannot be used
for stablecoins.

### ORDER token state

For ORDER, the existing snapshot helper can preserve the current non-BIG token
state:

1. Before destroying the old ORDER chain, take a peer-checked snapshot from
   the old ORDER nodes:

   ```bash
   ORDER_RESET_SNAPSHOT_DIR=<dir> helper/prod/prod-order-reset.sh snapshot
   ```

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
     helper/prod/prod-order-reset.sh carryover --snapshot-dir <dir>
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

A key-mode reset mints the whole supply to the ceremony 2-of-3 multisig —
no validator, operator, vault or user wallet holds a sat until the payout
runs. Order: reset → payout → vault/peg-in (and any additional validators
staked after finality). Tool:
`helper/prod/genesis-payout.sh` (drives
`helper/prod/validators/GenesisPayoutTool.java`); verifier:
`helper/prod/initprodtest.sh check` (offline, run before every ceremony). Keys:
`/home/jcui/validators/genesis-{0,1,2}.env` (seeds, chmod 600, never commit),
public record `genesis-2of3.env` (pubkeys + `EXPECTED_GENESIS`).

- [ ] `initprodtest.sh check` green (12/12) — keys, genesis record,
      dry-run crypto proof, guards. Do not start the ceremony red.
- [ ] Build from the deployed commit first (`mvn -q package -DskipTests`):
      the tool recomputes genesis locally, so its jar must match the
      deployed image — a stale jar fails safe (preflight aborts on hash
      mismatch, bad spends never confirm) but wastes the ceremony window.
- [ ] `genesis-payout.sh genesis` — offline record. Compare
      `EXPECTED_GENESIS` with `genesis-2of3.env` and with the node's block
      (fetch `<L0>/getBlockByHash`). Mismatch = wrong build or wrong
      `genesisPub` order — stop.
- [ ] Stage the distribution CSV (`GENESIS_CSV`, default the prodsim file —
      for prod pass the new file). Addresses listed in `GenesisOutputExclude.csv`
      (default: next to the CSV) are skipped from pay, sum, batches and verify.
      Hard rule, enforced by preflight:
      **CSV sum + batch fees must fit `Bigt-aiCoinTotal`** (1e17 sat).
      The prodsim snapshot sums above it and can never be paid from this
      genesis — trim the prod CSV first.
- [ ] `genesis-payout.sh preflight` — read-only gates, all must pass:
      node genesis hash/script/value match, sum+fees fit, L0 finality at/above
      the coinbase-maturity gate (`MATURITY_DEPTH`, default 100 =
      `spendableCoinbaseDepth` — this also proves chain liveness before any
      funds move), already-funded report.
- [ ] `genesis-payout.sh payout` — pays in batches (`BATCH_ROWS`, default
      200/tx), each waiting for its block before the next is built; every
      batch txHash is printed — **keep the console log** (it is the recovery
      record alongside the progress file). Interrupt = safe stall: resume by
      re-running (progress file), by `resume <batchTxHash>` → `CHANGE_OUTPOINT`,
      or explicit `CHANGE_OUTPOINT=block:tx:index:value`. An invalid tx never
      confirms; funds stay put.
- [ ] `genesis-payout.sh verify` — exit 0 iff every CSV row holds >= its
      value (confirmed BIG). Only then fund the vault and peg-in L1; stake
      any additional validators after finality. (`initprodtest.sh e2e --yes`
      runs preflight→payout→verify as one logged strict pass.)
- [ ] Destroy the genesis seeds after a green verify (any leftover change
      was already swept into later batches — the final batch carries none).
      Until destruction, the 2 seed files in use control the remaining supply.

Do NOT rotate `SOCIAL_CONSUMERIDSUFFIX`, do NOT wipe `social` DBs (see §3),
and do NOT run payout against a chain whose genesis you have not verified —
`preflight` exists so a wrong-chain payout is impossible, not unlikely.

---

## 7. Post-reset verification checklist

- [ ] `prod.sh status`: all L0 nodes running, API + HTTPS up.
- [ ] L0 finality advancing (`getChainNumber` finalized length growing past 0).
- [ ] Genesis ceremony (§6) complete: preflight clean, payout complete,
      verify exit 0, seeds destroyed.
- [ ] L0 genesis validators from `GENESIS_VALIDATORS` are attesting; any
      additional validators are staked after finality.
- [ ] Any required L0 tokens/stablecoins and policies recreated as normal
      post-genesis blocks (§5); none were expected from genesis.
- [ ] `prod-order.sh status` and `prod-social.sh status`: all L1 nodes running
      on the new coordinated genesis, API + HTTPS up, no restart loop.
- [ ] L1 logs: `Peg-in polling failed` / `Anchor watcher failed` warnings
      stop after L0 is back; no `duplicate kafka consumerIdSuffix` errors.
- [ ] `getBridgeState` matches on L0 and every L1 chain; bridge drill passed.
- [ ] Test peg-in on fresh L0 (small lock → wrapped mint on L1) before
      announcing the bridge back.
- [ ] Coordinated-cut accounting recorded: old L1 balances were not carried
      over (no old L0 collateral exists); holder migration was settled
      off-chain per §4 before reopening the bridge.
