# L0 Reset Runbook — keep L1 (social) running

`prod.sh reset --yes` wipes the L0 databases (fresh genesis) while the L1
`l1-social-server` pair on the same hosts **keeps its `social` databases and
keeps running**. No L1 wipe, no L1 redeploy, no consumer-group rotation.
`prod-social.sh reset --yes` is a separate, SOCIAL-only gesture — never run it
as part of an L0 reset.

Companion to `prod.md` (deployment) and `golive-plan.md`.

> Re-cutting **both** L0 and the ORDER chain from genesis — and shipping the
> consensus gates active at epoch 0 — is planned in
> `plan/fresh-reset-l0-order.md`. This runbook covers the L0-only reset that
> keeps L1 running.

---

## 1. What `prod.sh reset --yes` does (L0 only)

Per node (`prod.sh` `cmd_reset`):

- refuses to start unless `GENESIS_VALIDATORS` is set (or can be inherited
  from the running mesh). A fresh PoS chain cannot author its first beacon
  without the bootstrap list, and the list is part of the genesis hash. The
  old `L0_GENESIS_VALIDATORS` name is still accepted as an alias;
- refuses a stale staged `/data/l0-genesis.csv` when `GENESIS_CSV` is empty —
  that file would silently become the new genesis. Remove it on every host,
  or set `ALLOW_STALE_GENESIS=true` to keep it deliberately;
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
  committed offsets are untouched. Skip with `RUN_KAFKA=false`;
- runs `cmd_up`: fresh DB mints the code-default genesis (total supply to
  the ceremony 2-of-3 multisig, `MainNetParams.genesisPub` — `GENESIS_CSV`
  defaults to empty; set it explicitly for legacy prodsim-style per-address
  minting), nodes restart with the latest image. Wallets are funded
  afterwards — see §6.

Consequences on L0: new genesis, chain height back to ~0, all L0 validator
deposits gone — **re-staking on the fresh L0 is required**. The L0 Kafka topics
are deleted + recreated (see above), so their pre-reset log is gone; the SOCIAL
topics and every consumer group's SOCIAL offsets are untouched.

---

## 2. Why L1 survives an L0 reset (verified, not assumed)

The SOCIAL chain is self-contained; every L0 coupling degrades to a harmless
no-op against a fresh L0:

1. **No L0 block import.** A non-minting L1 skips L0 CROSSTANGLE blocks;
   bridge state arrives via watchers, never via block sync
   (`SyncBlockService.java:432-442`). Milestones, reward chain and finality
   are computed from SOCIAL data only. SOCIAL genesis is code-deterministic
   (no CSV), so the kept DB stays internally consistent.
2. **Readiness gate passes trivially.** Startup waits only while
   `local < target`, where target is the requester's (L0) finalized length
   (`AbstractScheduleInitService.java:52-77`). After a reset the L0 target is
   ~0, far below the kept SOCIAL height — an L1 restart goes ready
   immediately (bounded by `-Dbigtangle.readinessTimeoutMinutes`, default 3).
   While L0 is still down the probe returns -1 and the wait is skipped.
3. **No cross-chain state adoption.** `CasperService.adoptFinalizedAnchor:543-562`
   verifies any peer-advertised checkpoint against the node's **own**
   chain-derived epoch boundary — an L0 hash can never match a SOCIAL
   boundary, so adoption is refused. The cold-start path only fires when the
   node's own finality has stalled (`SlotTickService.java:166-183`).
4. **AnchorWatcher is monotonic on local state.** It tracks height from the
   local latest anchor and asks L0 only for anchors above it
   (`AnchorWatcherService.java:93-124`). A fresh L0 returns nothing — silent
   no-op, no forced reorg. Later anchors for the continuing L1 heights flow
   normally; the reorg path is additionally guarded by the
   finalized-descendant check.
5. **Bridge minting is idempotent across the reset.**
   `BridgeService.processPegInFromL0:595-694` polls L0 over HTTP (no Kafka
   offsets) with replay protection via VaultRecords keyed by
   `(chainId, blockHash, index)` in the L1 store. A fresh L0 produces new
   block hashes, so pre-reset records are inert and new locks mint exactly
   once. L0 downtime only logs warn-and-skip.
6. **Kafka is chain-scoped.** Topics resolve to `bigtangle-*-SOCIAL` vs
   `bigtangle-*-L0` (`KafkaConfiguration.java:31-35`), so L0's post-reset
   records never enter L1 topics and L1's committed offsets stay valid.

---

## 3. Procedure

L1 needs **zero commands**. Order matters — L0 first, then verify L1:

1. Leave L1 alone: no `prod-social.sh down`, no `social` DB wipe, no env
   changes. Let the containers keep running through the L0 outage (SOCIAL
   duties continue; PegIn/Anchor watchers log warn-and-skip).
2. Reset L0 (destructive — requires `--yes`):
   `helper/prod/prod.sh reset --yes`
3. Wait for `helper/prod/prod.sh status` healthy on **all** L0 nodes
   (container running, API + HTTPS up) with finality advancing.
4. Run the genesis payout ceremony (§6): `genesis-payout.sh preflight`,
   `payout`, `verify`. Nothing downstream works until wallets hold funds.
5. Verify L1 with `helper/prod/prod-social.sh status` (containers still
   running, API + HTTPS up) and check `logs`: watchers resume once L0 is
   back. If `bridge.requireFinality` is on, minting additionally waits for
   fresh-L0 finality on its own.
6. Re-stake the L0 validators on the fresh L0 (fresh genesis = no deposits),
   fund the bridge vault, then peg-in L1.
7. Settle the stranded wrapped supply, see §4.

Do NOT do any of the following:

- do NOT drop/recreate the `social` databases (on s2001 it shares `l0-pg`
  with L0 — a container wipe there would be doubly wrong);
- do NOT rotate `SOCIAL_CONSUMERIDSUFFIX` (abandons valid offsets; replays
  the whole SOCIAL log for nothing);
- do NOT leave L1 nodes stopped for longer than the SOCIAL Kafka topic
  retention — their only block sources are the SOCIAL topics and the L0
  requester, which cannot serve SOCIAL history.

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

Order of work after the cut: cut L0 and ORDER together, read L0's spec, start
ORDER with `BRIDGE_BOOTSTRAP_STATES=L0=0:<L0 hash>:<L0 set>`, read ORDER's
spec, then start L0 with
`BRIDGE_BOOTSTRAP_STATES=ordermatch=0:<ORDER hash>:<ORDER set>`. Never change
L0's stored `ordermatch` bootstrap on a running L0 that has accepted anchors:
the old epoch-0 checkpoint remains in its snapshots, so the chain rejects
later anchors and a freshly syncing node reaches a different verdict. An
L1-only reset is refused by the ORDER/SOCIAL reset scripts for the same
reason (2026-12-26 review); the coordinated cut sets `ORDER_RESET_WITH_L0=true`
or `SOCIAL_RESET_WITH_L0=true` only after acknowledging that both chains are
being re-cut together.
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

## 4. Known loss: pre-reset pegged-in funds cannot return to L0

**Peg-out runs on L0 against the L0 store** (`PegOutRetryService` — "the L0
peg-out operator", `L0AnchorHandler.java:158-162`,
`DispatcherController` `processPegOut`). `processPegOut`
(`BridgeService.java:367-503`) needs, in order: the confirmed anchor carrying
the burn, `findVault(chainId, burn.getVaultRef())`, and the still-locked
backstop (`BridgeService.java:442-448`). After an L0 reset all three fail —
vault unknown, 0 locked, old peg-in outpoint unspendable — so a burn of
**pre-reset** wrapped tokens is retried forever and never releases.

Direction asymmetry:

- L0→L1 after reset: works automatically (new locks → new mints).
- L1→L0 of pre-reset mints: impossible. Those balances persist on the kept
  chain but are stranded (burnable, unreleasable).
- L1→L0 of post-reset mints: works normally once anchors flow again.

Migration for stranded holders (amounts recoverable, accounting link new):

1. holder burns old-wrapped on SOCIAL;
2. operator (or holder) locks equivalent fresh L0 funds to the vault —
   if the same `GENESIS_CSV` re-minted the operator wallet, re-lock the same
   sums;
3. the watcher auto-mints new wrapped 1:1 to the beneficiary.

Re-importing old vault/anchor records into the fresh L0 does NOT work: the
release input references old-chain blocks that don't exist there
(`BridgeService.java:453-476`).

---

## 6. Genesis payout ceremony (fresh L0 has no funded wallets)

A key-mode reset mints the whole supply to the ceremony 2-of-3 multisig —
no validator, operator, vault or user wallet holds a sat until the payout
runs. Order: reset → payout → stake/vault/peg-in. Tool:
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
      value (confirmed BIG). Only then stake validators, fund the vault,
      peg-in L1. (`initprodtest.sh e2e --yes` runs preflight→payout→verify
      as one logged strict pass.)
- [ ] Destroy the genesis seeds after a green verify (any leftover change
      was already swept into later batches — the final batch carries none).
      Until destruction, the 2 seed files in use control the remaining supply.

Do NOT rotate `SOCIAL_CONSUMERIDSUFFIX`, do NOT wipe `social` DBs (see §3),
and do NOT run payout against a chain whose genesis you have not verified —
`preflight` exists so a wrong-chain payout is impossible, not unlikely.

---

## 5. Post-reset verification checklist

- [ ] `prod.sh status`: all L0 nodes running, API + HTTPS up.
- [ ] L0 finality advancing (`getChainNumber` finalized length growing past 0).
- [ ] Genesis ceremony (§6) complete: preflight clean, payout complete,
      verify exit 0, seeds destroyed.
- [ ] `prod-social.sh status`: both L1 nodes still running, API + HTTPS up,
      no restart loop.
- [ ] L1 logs: `Peg-in polling failed` / `Anchor watcher failed` warnings
      stop after L0 is back; no `duplicate kafka consumerIdSuffix` errors.
- [ ] L0 validators re-staked; L0 duties attesting.
- [ ] Test peg-in on fresh L0 (small lock → wrapped mint on L1) before
      announcing the bridge back.
- [ ] Stranded-supply decision recorded: accept (test funds) or migrate
      per §4 with amounts reconciled against pre-reset vault records.
