# Fresh L0 + ORDER reset with consensus gates active from genesis

> **Superseded in part (2026-11-30):** the activation gates were **removed**
> rather than set to epoch 0. `L0ConsensusFixGate`, `TokenCreationFixGate` and
> every `L0_CONSENSUS_FIX_*` / `L1_TOKEN_CREATION_FIX_*` value below no longer
> exist; the fixes apply at every epoch. Sections §3/§3.1 remain useful as the
> decision record for the gate matrix (including the strict-finality topology
> caveat, which is now an accepted operational risk).

> **Superseded as an operating procedure (2026-12-30):** do **not** execute
> §2–§8 from this document. They predate the current reset tooling and the
> fixed 100B staking/bridge genesis rules, and following them would omit
> mandatory genesis inputs or reintroduce removed gates. Keep §0 and §3.1
> only as decision/history records. Current authoritative sources are:
>
> - `helper/prod/l0-reset.md` — L0 reset/upgrade runbook: `GENESIS_VALIDATORS`,
>   genesis payout/multisig, bridge vault/bootstrap preflight, `prod.sh reset`
>   and upgrade/rollback, readiness and verification gates.
> - `helper/prod/reset-order.md` — ORDER reset runbook, including the
>   `ORDER_RESET_KEEP_BIG` / `ORDER_RESET_CARRYOVER` safety guards and
>   carried-token handling.
> - `AGENTS.md` — consensus fixes are unconditional from genesis; there are no
>   activation epoch/height gates, no legacy-path fallback and no agent
>   production deployment.
> - `plan/staking-economics-100b.md` — fixed 100B BIG supply pre-minted at
>   genesis, no post-genesis mint, L1 chains receive BIG only by bridge peg,
>   staking/seat/churn parameters, and bridge committee/full-set root rules.
>   `plan/staking-bridge-committee-design.md` covers the bridge committee
>   design.
>
> Stale-section disposition:
>
> | Section | Status | Current source |
> |---|---|---|
> | §2 Scope | superseded; chain matrix and DB/Kafka/bridge wipe order changed | `helper/prod/l0-reset.md`, `helper/prod/reset-order.md` |
> | §3 Gate matrix / `L0_CONSENSUS_FIX_*` / `L1_TOKEN_CREATION_FIX_*` | removed; fixes are unconditional and no gate env values exist | `AGENTS.md` §"Consensus fixes are unconditional" |
> | §3.1 N2 strict-finality topology | historical accepted-risk decision record only; not an operating instruction | `helper/prod/l0-reset.md` |
> | §3.2 N3/N4 election validity | historical rationale; current rules live in consensus code/tests | `plan/consensus-state-snapshot-history-compaction.md` |
> | §4 ORDER carry-over | superseded; current defaults and fail-closed guards are in the ORDER script/runbook | `helper/prod/reset-order.md`, `helper/prod/prod-order.sh` |
> | §5 G4 inactivity leak stays off | stale gate decision; leak is unconditional from genesis | `AGENTS.md` |
> | §6 Tooling gap / manual reset | superseded; L0 reset is implemented through `prod.sh reset` and guarded by `l0-reset-test.sh` | `helper/prod/l0-reset.md`, `helper/prod/l0-reset-test.sh` |
> | §7 Procedure (manual steps) | unsafe/stale; do not use | `helper/prod/l0-reset.md`, `helper/prod/reset-order.md` |
> | §8 Verification snapshots | historical 2026-11-30 evidence only; current evidence is under `plan/verification/` | latest `plan/verification/2026-12-30-*` records |
>
> Missing from §2–§8 and mandatory on any current fresh genesis: fixed
> 100,000,000,000 BIG supply minted once in the L0 genesis coinbase (no
> additional minting; L1 BIG only via bridge peg), `GENESIS_VALIDATORS` on
> every PoS chain, and bridge vault/bootstrap identity plus preflight state
> (`plan/staking-economics-100b.md`, `helper/prod/l0-reset.md`).

Status: **superseded as an operating procedure; §0/§3.1 are decision
history.** This document was the decision record for
re-cutting L0 and the `ordermatch` ORDER chain from genesis so the gated
consensus fixes can ship **active at epoch 0** instead of behind default-off
epoch gates. `AGENTS.md` §"Activation policy" permits this.

## 0. Decisions of 2026-12-02 (D1–D7)

All seven were confirmed by the operator. This table is the authoritative
decision record; where a later section still describes the old gate matrix or
the old "deferred" state, this table wins.

| # | Decision | Decision | Code status |
|---|---|---|---|
| D1 | First validator set on every PoS chain | `GENESIS_VALIDATORS` is chain-neutral (`L0_GENESIS_VALIDATORS` stays an alias); a fresh PoS store with no seed and no stake refuses to start, on every network including `Test` | **implemented** — `GenesisValidators` (core), `GenesisValidatorSeeds` (servercore), `DatabaseFullBlockStoreBase.createNewStore`; `prod.sh`, `prod-order.sh`, `prod-social.sh`, prodsim compose pass it through; launchers never set the test-only opt-out |
| D2 | Validator list in the genesis hash | Yes: the digest of the list is a coinbase input datum, so two different lists are two different genesis hashes and the P2P handshake refuses the mismatch | **implemented** — `GenesisValidators.configuredDigest()` is committed by `UtilGeneseBlock.buildGenesis` when the list is non-empty (an unset list keeps the historical hash) |
| D3 | ORDER hardening from genesis | On from block 0 on the fresh ORDER chain | **implemented** — `OrderMatchL1Params.HARDENING_ACTIVATION_CHAINLENGTH = 0` |
| D4 | Strict finality vs host layout | Documented **accepted risk** for this cut: losing a host halts finality (L0 3/5, ORDER 2/5) without forking; revisit after the re-cut | **decided**; the drill on the real topology is still required before production genesis (see §3.1, §10) |
| D5 | ORDER carry-over | **Keep it on** (`ORDER_RESET_CARRYOVER=1`): the reset replays the pre-reset ORDER BIG ledger. Only sound while L0 is not also reset; the treasury owns that statement | **decided**; no code change (the default already implements it) |
| D6 | What "all chains" covers | Full reset tooling for L0, ORDER and SOCIAL; start-from-genesis harness only for PAYMENT and contract/EVM | **partial** — ORDER/SOCIAL reset exist; the L0 `prod.sh reset` and the combined harness are still open (§6, §10) |
| D7 | Node-local inputs in shared consensus rules | Fix them as part of the re-cut | **implemented** — justification wall clock and fail-open, the H10 ever-finalized cap/read failure, the fork-choice length-lead escape and the dead legacy branch are fixed; the leak seed comes from `finalityOnAncestry`; the PQ dual-suite height was removed (§10) |

Consequences that change earlier text below:

- the old activation gates no longer exist (the superseded note above);
- strict finality and the inactivity leak are **unconditional** in code, so
  §3's "keep G1/G4 at -1" describes the removed gates, not the shipped rules;
- `L0_GENESIS_VALIDATORS` is an alias, not the primary name.

Related: `helper/prod/l0-reset.md` (L0 runbook), `helper/prod/reset-order.md`
(ORDER runbook), `plan/l0-consensus-review-2026-11-29.md` (gate matrix),
`plan/l0-consensus-redesign.md`.

Open decisions:

| Decision | State |
|---|---|
| Gate defaults in `prod.sh` / compose | **decided** — stay `-1` until the cut, pass `0` explicitly on the reset deploy (§3) |
| N1 height gate (`L0_CONSENSUS_FIX_ACTIVATION_HEIGHT`) | **decided** — add the missing pass-through, default `-1`; fresh chain sets `0` (§3) |
| N2 strict finality vs the 2-host layout | **decided** — G1 stays `-1` on the fresh cut too until no host holds >1/3 of stake (§3.1) |
| N3/N4 bootstrap/empty-snapshot election | **decided** — both are a function of the beacon's ancestry (not the local tip or `fsep`); ship active under G2/G5 on the fresh cut (§3.2) |
| L0 reset tooling (`prod.sh reset` gone) | **decided 2026-12-02** — restore `prod.sh reset --yes` (D6); implementation tracked in §6 |
| G4 inactivity leak (weight-only vs bonded value) | **decided** — keep `-1`; `bug.md` blocks prod enablement until a value-real leak exists (§5) |
| ORDER carry-over on/off | **decided 2026-12-02 (D5)** — keep `ORDER_RESET_CARRYOVER=1`; only sound while L0 is not reset |

## 1. Why a reset unlocks the gates

Every 2026-11-29 gate exists for one reason: replaying **pre-reset history**
must stay byte-identical, so the fix may not change how an already-stored chain
is validated. A fresh chain has no pre-reset history, so that constraint
disappears:

- gates can be `0` (active from genesis);
- the "verify legacy certificates at `A-1` replay identically" precondition for
  each gate is satisfied vacuously;
- no reconciliation step is needed before the epoch-0 switch.

What does **not** disappear: the fixes must still be correct from the genesis
block (fail-closed on the genesis-shaped inputs), and every node must run the
same image and the same gate values.

## 2. Scope

| Chain | Action | Notes |
|---|---|---|
| L0 (`layer0-server`) | fresh genesis, DB + Kafka topics wiped | code-default genesis to the ceremony 2-of-3 multisig, or `GENESIS_CSV` |
| ORDER (`ordermatch`) | fresh genesis via `prod-order.sh reset` | carry-over decision in §4 |
| social / payment / nft | untouched | per `l0-reset.md`; they survive an L0 reset |
| contract / evm | untouched, but they consume ORDER | re-check after ORDER is back |

L0 re-staking is mandatory after the reset (all deposits die with the DB).
ORDER validators need BIG again before the first election.

## 3. Gate matrix for the fresh chain

Set on **every** L0 node, same image, before `up`:

| Gate | Env | Value | Reason |
|---|---|---|---|
| A (election/fee) | `L0_CONSENSUS_FIX_ACTIVATION_EPOCH` | `0` | active from genesis on the fresh chain; still `0` on prod |
| B (state transitions C6/C1b/C5/C9) | `L0_CONSENSUS_FIX_STATE_TRANSITION_EPOCH` | `0` | active from genesis; still `0` on prod |
| C (fork choice L9/L10) | `L0_CONSENSUS_FIX_FORK_CHOICE_EPOCH` | `0` | active from genesis; still `0` on prod |
| slash ledger | `L0_CONSENSUS_FIX_SLASH_LEDGER_EPOCH` | unset | implied by gate B |
| **P1–P5 height** | `L0_CONSENSUS_FIX_ACTIVATION_HEIGHT` | `0` | **N1**: turns on the double-spend/validation fixes; forwarded by `prod.sh` and all four compose files. `ServiceVerifyReward` now also re-checks transaction signatures at confirm under this gate (a batch save skips the full check) |
| G1 strict finality | `L0_CONSENSUS_FIX_STRICT_FINALITY_EPOCH` | keep `-1` | **N2**: the 5-validator/2-host layout cannot survive a host loss at `>2/3`; enable after §3.1 |
| G2 election snapshot | `L0_CONSENSUS_FIX_ELECTION_SNAPSHOT_EPOCH` | `0` | set at cut; **N4** fallback now reads only deposits confirmed on the anchor's ancestry |
| G3 withdraw epoch | `L0_CONSENSUS_FIX_WITHDRAW_EPOCH_EPOCH` | `0` | set at cut; committed default stays `-1` |
| G4 inactivity leak | `L0_CONSENSUS_FIX_INACTIVITY_LEAK_EPOCH` | keep `-1` | weight-only leak; `bug.md` requires a value-real leak before prod enablement (§5) |
| G5 bootstrap window | `L0_CONSENSUS_FIX_BOOTSTRAP_WINDOW_EPOCH` | `0` | set at cut; **N3** now decides both the snapshot existence and the finalized epoch from the beacon's ancestry |
| ORDER P7 token creation | `L1_TOKEN_CREATION_FIX_ACTIVATION_HEIGHT` | `0` | ORDER-only; `prod-order.sh` forwards it. L0 now allows `TOKEN_CREATION` and `STABLECOIN_POLICY` from genesis (2026-12-27); the gate itself was later removed per the superseded note |
| Genesis validators | `L0_GENESIS_VALIDATORS` | every bootstrap `<pubkey>:<amountRaw>`, comma-separated | **finding 1/4**: a seedless fresh chain cannot author its first beacon, and the first beacon confirms the first STAKE blocks. Written as genesis stake rows (no STAKE block) by `createNewStore`; identical on every node. Malformed/duplicate entries fail fast, the seed digest is persisted and checked on startup, and a fresh G5 store with an empty list fails fast instead of stalling. Empty still disables the mechanism on a gate-off/running chain |

`helper/fulltest/*.yml` is the staging mesh and defaults to these §3 gate values
on **every** node (`L0_CONSENSUS_FIX_ACTIVATION_HEIGHT=0`, G2/G3/G5 `0`,
G1/G4 `-1`), so a staging run from genesis exercises the shipping combination
without an operator override. `L0_GENESIS_VALIDATORS` has no safe default: the
operator must pass the real bootstrap pubkey(s) (`remote.sh` derives it from
`L0_VALIDATOR_PUBKEY`). `prodsim` and the committed `prod.sh` defaults stay `-1`
for the gates that were not already `0`, and `L0_GENESIS_VALIDATORS` stays
empty.

Chain-specific knobs (order money format, hardening chainlength) are already
`0` on ORDER and need no change.

### 3.1 N2 — strict finality and the deployed topology

The default prod mesh is eu1/eu4 on s1001 and eu2/eu3/eu5 on s2001
(`prod.sh:142-149`). With five equal validators, losing s1001 leaves 3 votes;
the strict rule (`voted * 3 > total * 2`) does **not** accept 3/5 (60 %), while
the legacy floor rule does. G1 therefore stays `-1` on this fresh cut as well:
turning it on would convert a host outage into a finality halt, and withdrawals
are bounded by finality. `StrictFinalityThresholdIT` documents the 3-of-5
outcome.

Revisit the decision only after one of:

- at least four hosting domains with no host holding >1/3 of stake (e.g. 8
  equal validators on 4 hosts, where losing one host leaves 6/8 = 75 %); or
- a deliberate accepted risk that a host outage halts finality.

The code gate stays available for a topology that can satisfy `>2/3` after a
single-host loss; the fresh cut does not flip the committed default.

### 3.2 N3/N4 — election validity is a parent-chain fact

Under G2/G5 the bootstrap window and the empty-snapshot fallback are derived
from the beacon's ancestry, not from this node's confirmed tip:

- **N3:** `bootstrapWindow` resolves the boundary beacon on the beacon's own
  reward ancestry and derives the snapshot from that boundary. With G2 active
  the reader **never** falls back to the shared `validators_<epoch>` row. The
  finalized epoch is derived from the **embedded attestations carried on that
  ancestry** (`CasperService.finalizedEpochOnAncestry`): each candidate epoch's
  boundary, its parent boundary, the ancestry-derived active set and the
  consecutive-epoch FFG link are all chain facts. Neither `randao/fsep` nor a
  local `casper/ckpt_<epoch>` row is read. Two nodes with different local
  finality markers, different shared `validators_<epoch>` rows, different
  `ckpt_` rows, or different confirmed tips therefore reach the same verdict.
  Gate-off keeps the legacy `fsep`/peer-hint path byte for byte.
- **N4:** the empty-snapshot fallback (`SlotService.selectionValidators` and
  `ServiceBaseCheck.validatorsForEpoch`) reads
  `getActiveStakeDepositsOnAncestry`. The candidate query is **unfiltered** —
  the old query applied the node-local `activated_epoch`, `slashed` and
  `exiting` columns to the whole table. Activation is re-derived from the STAKE
  block's own parent position when the block is on the walk; slashing and exit
  are read from position ledgers (`posslash`, `posexit`) written from the
  SLASHING/EXIT blocks, so "slashed/exited as of the anchor" is a chain fact.
  A deposit is included only when its STAKE block was confirmed on the anchor's
  branch (walked ancestry, or the `stakeconf` ledger position at or below the
  anchor's reward position) or the record is a genesis seed. A seed that has
  already submitted its first real STAKE keeps its genesis membership and seed
  amount on any anchor that does not descend from that STAKE's confirming
  beacon (pre-confirmation or a sibling branch): membership is configuration,
  not the row's current block hash. It never reads
  `blocks.confirmed` and never falls back to unconfirmed deposits. The same
  helper is used by the snapshot writer, so a node that confirmed fewer
  siblings cannot freeze a smaller set for the same boundary.
- At a truly empty genesis stake set the first beacon has no elected proposer.
  The reset therefore configures `L0_GENESIS_VALIDATORS`: `createNewStore`
  writes those identities as genesis stake rows (no STAKE block) on the fresh
  database, and under G5 the bootstrap branch authenticates the first beacons
  against the ancestry-derived set, falling back to those genesis seeds only
  when it is empty. It never authenticates against this node's live/unconfirmed
  deposit table. Every node accepts the same authentic beacon.
- **Bounded ancestry read:** `getActiveStakeDepositsOnAncestry` stops after
  `MAX_ANCESTRY_WALK` reward steps. A candidate the walk did not reach is
  included **only** when the `stakeconf` ledger proves it was confirmed at or
  below the anchor's reward position; a DAG-height "settled by depth" guess is
  gone (finding 3), because it counted orphaned/rejected STAKE blocks that no
  beacon ever confirmed. The ledger also lets a mature chain resolve old,
  confirmed deposits in O(1) without walking to genesis.

`BootstrapWindowPredicateTest` (different `fsep` + different shared rows +
**different `ckpt_` rows**, same beacon verdict from embedded votes),
`ElectionAnchorChainEpochTest` (empty snapshot at different tips, and empty-set
authentication against ancestry rather than the local deposit table), and
`AnchorStakeReadDbTest` (two real PostgreSQL stores with different confirmation
progress) pin these properties. `GenesisGateMatrixIT` exercises the shipping §3
combination from an empty stake table with an explicit genesis-seeded bootstrap
validator.

**Defaults stay `-1` until the cut (decided).** The committed defaults in
`prod.sh` and the prodsim/fulltest compose files are unchanged by this plan.
The reset deploy passes the §3 values explicitly on every host; flipping the
committed defaults is a separate follow-up after the fresh chain is live, so a
rolling `prod.sh up` can never activate a gate mid-chain.

Nothing else in the gate matrix changes: K8 (far-future target domain) is
already unconditional; K9 was fixed in the 2026-12-01 pass; K10 slashing is now
implemented as a fresh-genesis rule (`plan/consensus-review-2026-12-02.md`,
F11) and is one more reason the chain must be re-cut rather than upgraded in
place. H11's missing-reveal penalty stays an accepted risk.

## 4. ORDER carry-over decision

`prod-order.sh reset` defaults to `ORDER_RESET_CARRYOVER=1`: it snapshots the
pre-reset BIG ledger and replays it into the new ORDER genesis, and skips the
L0 locks already represented by that ledger.

For a **combined** reset this is the key decision, because the L0 ledger is
wiped too:

- **Carry-over ON** — every ORDER holder keeps its exact balance, but that BIG
  has no L0 lock behind it on the fresh L0. Peg-outs then pay out of whatever
  the fresh L0 genesis supply allocated; the script's skip list references
  pre-reset L0 outpoints that no longer exist. Decide who funds peg-outs and
  record it.
- **Carry-over OFF** (`ORDER_RESET_CARRYOVER=0`) — ORDER starts empty and BIG
  arrives only through fresh L0 peg-ins (validators first, via `init-setup`).
  Cleaner accounting, but every ORDER holder loses the pre-reset balance.

This is a product/treasury decision, not an engineering default. **Decision:
deferred** — record the answer here before running the reset.

## 5. G4 (inactivity leak) stays off

`bug.md` (K3/K7 residual) records that under G4 the leak reduces only the
recorded `stake_deposits.amount` — consensus weight, selection and rewards —
while the bonded UTXO stays withdrawable. A leaked validator therefore still
exits with its original bond, and `bug.md` states a value-real leak (burn the
bonded outputs and mint the reduced value, reorg-aware) is **required before G4
is enabled in production**.

Decision: the reset ships with G4 `-1`. A fresh chain removes the rollback
objection (no applied-leak state to unwind), but not the value-real requirement.
The reset does not depend on G4; activate it in a later epoch once the
value-real leak exists.

## 6. Tooling gap to close first

`helper/prod/l0-reset.md` and `prod.md` still document `prod.sh reset --yes`, but
`prod.sh` no longer has a `reset` subcommand (only `up|status|logs|down|up-one|
key|nodes`). The L0 reset is therefore **manual today**:

1. tag and pin the image on every host (`IMAGE_TAG`, `prod.sh up` verifies it);
2. `prod.sh down` (containers removed, postgres/data kept);
3. wipe the L0 database — dedicated postgres: remove the `l0eu-pg` container and
   `/data/l0eu-pg`; pinned postgres: `DROP DATABASE ${DB_NAME}` (per node:
   `layer0`, `layer0eu3`, …);
4. purge the L0 topics: `prod-kafka.sh purge` with `KAFKA_CHAINS=L0`
   (fail-closed; SOCIAL/ORDER topics untouched);
5. bring the mesh up with the §3 gate values in the environment.

Decide whether to restore a `prod.sh reset` subcommand (wrapping steps 2–5,
including the topic purge) or to extend `l0-reset.md` with the manual sequence.
Either way the docs and the script must agree before the cut.

**Decision: deferred — to be planned separately.** Until then, the manual
sequence above is the only supported path, and `l0-reset.md` / `prod.md` must not
be followed for `prod.sh reset` (the command does not exist).

## 7. Procedure

1. Freeze merges; tag the image; record its digest.
2. Verify every host runs the same image and the same gate values (§3).
3. L0: §6 steps 2–5 **with `L0_GENESIS_VALIDATORS` set** (the bootstrap rows
   must exist before the first start, or no beacon can be produced). A seed may
   submit its first real STAKE in any epoch: it keeps activation epoch 0, so a
   seed-only mesh never loses its last proposer. If that STAKE is reorged out,
   the seed row is restored. Then re-stake the remaining validators and run the
   genesis payout (`helper/prod/genesis-payout.sh`) if the ceremony multisig is
   funded later.
4. ORDER: `prod-order.sh reset --yes` with the §4 decision, then re-stake the
   ORDER validators.
5. Restart dependent L1 services (contract/EVM) and confirm they reconnect.
6. Run the checks in §8.

## 8. Verification

- [ ] Every node advertises the same genesis hash (L0 and ORDER) and the same
      chain height after the first slot.
- [ ] The gate values are visible in the running containers
      (`docker inspect` env) — not just in the operator's shell.
- [ ] Epoch 0 already shows the gated behaviour: the P1–P5 height gate is
      active (including the confirm-time signature check), chain-domain election
      snapshot rows are written, per-epoch withdrawal markers appear, and the
      ancestry-derived bootstrap/fallback rule is in use. G1 strict finality is
      intentionally off (§3.1), so finality uses the legacy threshold until the
      topology changes.
- [ ] `helper/testall.sh` is green on the cut image.
- [ ] `prod.sh status` healthy on every node; `prod-order.sh big-report`
      matches the §4 decision.
- [ ] A round-trip anchor (L1 → L0) and a fresh peg-in (L0 → ORDER) complete.

### 8.1 Local verification (2026-11-30, this tree)

Executed on a local PostgreSQL:

| Check | Result |
|---|---|
| `mvn -q -DskipTests package` | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 419 tests, 0 failures, 0 errors |
| `PoSTest, SyncForkTest, StrictFinalityThresholdIT, LateInclusionFinalityIT, ElectionSnapshotActivationIT, ConfirmedReferenceConflictIT, GenesisGateMatrixIT` | 78 tests, 0 failures, 0 errors |
| `BootstrapWindowPredicateTest` (N3: **different `ckpt_` rows** + different `fsep`/shared rows, same verdict from embedded votes) | pass |
| `ElectionAnchorChainEpochTest` (N4: empty snapshot at different tips; empty-set authentication from ancestry, not the local deposit table) | pass |
| `AnchorStakeReadDbTest` (N4: two real stores, different confirmation progress) | pass |
| `ConfirmedReferenceConflictIT` (N1: garbage signature **and unsigned input** are not confirmed from genesis) | pass |
| `GenesisGateMatrixIT` (shipping §3, 5 validators, finality 3, every slot, two batch shapes) | pass |
| `mvn -B verify` (all modules, final tree) | BUILD SUCCESS |
| `helper/check-layer-deps.sh` | OK |
| `bash -n helper/prod/prod.sh`, `bash -n helper/prod/prod-order.sh`, compose YAML parse | OK |

`mvn -B verify` passed on both the first implementation and the final tree.
The 4–5 node `helper/fulltest` mesh is still the staging gate; this
environment has no Docker daemon, so the restart and forced-reorg drills were
not run. The compose files default to the §3 values, so the next staging run
exercises the shipping combination.

### 8.2 Latest-review close-out (2026-11-30, second pass)

The review of the first implementation raised items 1–7. Status:

1. **N3 (finality from local `ckpt_` rows)** — fixed. Finality is now
   `CasperService.finalizedEpochOnAncestry`: embedded attestations on the
   beacon's ancestry, ancestry-derived boundaries and active set, consecutive
   FFG link. No `ckpt_`/`fsep`. The gate-on snapshot reader also no longer
   falls back to the shared `validators_<epoch>` row.
2. **N4 (empty-set authentication read the local table)** — fixed. Bootstrap
   authentication uses the stored ancestry anchor's active set; only when that
   is empty does it use genesis-seeded deposits (`blockHash == null`).
   It never calls `getActiveStakeDeposits`'s unconfirmed fallback or the
   unfiltered `getAllStakeDeposits` set.
3. **Unbounded ancestry walk** — bounded. `MAX_ANCESTRY_WALK` caps the walk;
   the later depth shortcut it introduced is replaced in §8.3 item 3.
4. **Empty `scriptSig` bypass** — fixed. An empty/missing input script is now
   invalid in the confirm-time signature re-check; `ConfirmedReferenceConflictIT`
   covers the unsigned case.
5. **`GenesisGateMatrixIT` realism** — partially improved: it starts with an
   empty stake table, seeds the single genesis validator explicitly, applies
   real STAKE blocks through `PosTransitionService.applyConfirmed`, and drives
   proposer/verifier agreement over every slot. It still constructs the beacon
   chain directly (no gossip queue) and finalizes with `finalizeCheckpoint`; the
   real 4–5 node restart/reorg drill remains the staging gate below.
6. **Evidence tests failed before the fix** — the N3 test now uses different
   `ckpt_` rows and the N4 test gives the two nodes different local deposit
   tables, so both fail against the previous node-local implementation.
7. **Staging drill not run** — still open: no Docker daemon in this environment.
   This is the only unmet acceptance item.

### 8.3 Third pass (2026-11-30, latest review findings 1–6)

| # | Finding | Change |
|---|---|---|
| 1 | No production genesis-validator mechanism; only the test helper created a block-less stake row, so a seedless fresh chain rejects every first beacon | New `GenesisValidatorSeeds` (`l0.genesis.validators` / `L0_GENESIS_VALIDATORS`). `createNewStore` writes the configured identities as genesis stake rows on a brand-new DB only; empty disables it. `prod.sh` forwards it, all four compose files expose it, `remote.sh` seeds the staging validator. The staking API after genesis is now a top-up. `beaconAuthenticUnderLocalDeposit` also passes the beacon (it passed `null`, so the defer path could only see genesis seeds). `GenesisValidatorSeedsTest` covers parsing; `GenesisGateMatrixIT` uses the production seeder and asserts the production predicate accepts the first beacon. |
| 2 | `getActiveStakeDepositsOnAncestry` still filtered on node-local `activated_epoch`/`slashed`/`exiting` and only saw applied rows | Candidate query is unfiltered; activation is re-derived from the STAKE block's parent position; slashing is read from the existing `posslash` position ledger; a new `posexit` ledger records the EXIT position (cleared on revert). The ancestry set is now a function of block positions, not local flags. |
| 3 | Depth-based "settled" shortcut counted deposits never confirmed; DAG height compared with a reward-chain bound | Removed `isSettledBelowAnchor`. Added a `stakeconf` confirmation ledger (confirming beacon reward chainlength) written by the confirm vehicle; a candidate outside the bounded walk is included only when that position is at or below the anchor's position. Old confirmed deposits resolve O(1), so the walk is skipped for them. |
| 4 | `GenesisGateMatrixIT` wrote confirmation/finality and used `TEST_PROPOSER` | Uses the production genesis seed and the production bootstrap predicate; no `updateBlockEvaluationConfirmed`, no `TEST_PROPOSER`, no test-only stake row. Two nodes at different tips are covered by `AnchorStakeReadDbTest` and `ElectionAnchorChainEpochTest`. The matrix test still constructs the beacon chain directly and calls `finalizeCheckpoint` (the production finality primitive) rather than a gossip/attestation receive loop; the real mesh drill remains the staging gate. |
| 5 | No evidence the new tests failed before the fixes | The new unit test (`GenesisValidatorSeedsTest`) is additive. The DB-backed N2/N3/N4 tests could not be run in the environment used for that pass (no PostgreSQL, no Docker daemon), so red-before-green was not claimed there. **Superseded by §8.5 and §8.6:** this host has a reachable PostgreSQL, and the latest-review test was run red before the fix and green after it. |
| 6 | Staging drill not run | Not run: no Docker daemon. The compose files now carry the full §3 matrix on **every** node (nodes 1/2 previously had no gate values, which would fork the mesh), plus `L0_GENESIS_VALIDATORS`. |

Residuals recorded honestly:

- The ancestry reader still starts from `stake_deposits` rows, so a node that
  holds the anchor but has not applied a STAKE block at all cannot include that
  validator. The local *filters* are gone (activation is re-derived on-branch,
  slash/exit come from position ledgers), which is what made two nodes with the
  same applied blocks but different confirmation progress disagree. Deriving
  records directly from the referenced STAKE blocks was prototyped and
  rejected: the bounded walk's early-stop made the derived set depend on which
  row-backed candidates were already found, which would have introduced a new
  divergence.
- A configured genesis seed is replaced by the validator's first real STAKE
  block (the seed amount is configuration, not bonded value). This is now safe
  in every epoch: the replacement keeps activation epoch 0 (latest review
  finding 1), and a reorg of that STAKE restores the seed row from the
  `genseed` marker. See §8.4.

Verification run in this environment:

| Check | Result |
|---|---|
| `mvn -q -DskipTests package` (all modules) | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 422 tests, 0 failures, 0 errors |
| `PoSTest, SyncForkTest, StrictFinalityThresholdIT, LateInclusionFinalityIT, ElectionSnapshotActivationIT, ConfirmedReferenceConflictIT, GenesisGateMatrixIT` | 79 tests, 0 failures, 0 errors |
| `GenesisGateMatrixIT#aSeedlessGenesisBeaconIsRejected` | pass (the production predicate rejects the first beacon with no seed) |
| `mvn -B verify` (all modules, final tree) | BUILD SUCCESS |
| `helper/check-layer-deps.sh` | OK |
| `bash -n helper/prod/prod.sh`, `bash -n helper/fulltest/remote.sh` | OK |
| YAML parse of all four compose files | OK |

The 4–5 node `helper/fulltest` mesh drill (finality advancing, finality
surviving a restart, forced reorg converging) is **not run**: this environment
has no Docker daemon. It remains the staging gate before the cut; the compose
files now carry the full §3 matrix and `L0_GENESIS_VALIDATORS` on every node, so
the next staging run exercises the shipping combination.

### 8.4 Fourth pass (2026-11-30, latest review findings 1–6)

| # | Finding | Change |
|---|---|---|
| 1 | A seed's first STAKE in epoch ≥1 removed it from the election for `MAX_SEED_LOOKAHEAD+1` epochs; a seed-only mesh could halt permanently, and a reorg did not restore the seed | `StakeService.applyStakeBlock` records a `genseed` marker keyed by the replacing STAKE block and keeps activation epoch 0, both in the bond-set path and the legacy path. `activationEpochOfStakeBlock` returns 0 for a marked block. `revertStakeBond(s)` restores the configured seed row (amount, marker tx hash, activation 0) when the replacing STAKE is reorged out. `GenesisGateMatrixIT#aSeedRestakedAfterEpochZeroKeepsProposingAndRestoresOnReorg` covers the epoch-1 re-stake, proposer existence, and restore. |
| 2 | `helper/fulltest/*.yml` default G5/G2/G3 to `0` but `L0_GENESIS_VALIDATORS` to empty, and `run-tests.sh`/`benchmark.sh` never set it, so the staging mesh would stop at genesis | A fresh store now **fails fast** when the bootstrap window is active, the seed list is empty, and the store has no stake rows (clear configuration error instead of a stuck chain). `run-tests.sh` and `benchmark.sh` fail before starting Docker when the list is empty. The app guard preserves gate-off/running-chain behaviour: it only runs while creating a fresh store with G5 configured. |
| 3 | `stakeconf`, `posslash` and `posexit` stored one position per key/block from this node's main chain, so a beacon on a competing fork could count events that happened only on the local chain; weights also came from the node-local aggregate | Confirmation ledgers are now branch-keyed: `stakeconf` by `<stakeBlock>:<confirmingBeacon>`, slash/exit by `<pubkey>:<confirmingBeacon>`. `stakeConfirmedOnAncestry`, `isSlashedOnAncestry` and `isExitedOnAncestry` accept a record only when its confirming beacon is an ancestor of the anchor (confirmed-chain chainlength fast path, then `CasperService.descendsFrom`), and `getActiveStakeDepositsOnAncestry` weights a validator by the bond rows confirmed on that anchor. Unconfirm deletes only the branch records written by the unconfirmed beacon. `AnchorStakeReadDbTest#branchLedgersDoNotLeakOntoTheAnchor` proves a sibling-only slash does not remove the anchor's validator while it still excludes it on its own branch. |
| 4 | The genesis validator set was only node configuration; malformed entries were skipped silently and a different/empty value accepted the same genesis | `GenesisValidatorSeeds.parse` now rejects malformed, duplicate, non-positive and unparseable entries. The seed-set digest is persisted in `pos_state` when the store is created and checked on every `create()`; a different or empty configured set fails startup. The digest is also logged so operators can compare it across nodes before the cut. This is a configuration-consistency check, not a consensus commitment of the seeds into the genesis block; the fresh cut still requires the same list on every node. |
| 5 | No evidence the new tests failed before their fix; `GenesisGateMatrixIT` advanced finality with a bare `finalizeCheckpoint`; no seed-replacement test | The new red-before-green properties are explicit: `branchLedgersDoNotLeakOntoTheAnchor` fails against the previous single-position ledger (the sibling slash removes the validator on the anchor), `aSeedReStaked...` fails against the previous activation derivation (the election set becomes empty), and `aSeedless...StoreFailsFast` fails when the guard is absent. `GenesisGateMatrixIT` now drives `SlotService.processEpoch` (the production epoch step) instead of calling `finalizeCheckpoint` directly, and covers real STAKE confirmation plus the seed re-stake/reorg. The real gossip/restart/forced-reorg drill remains the staging item below. |
| 6 | The 4–5 node `helper/fulltest` staging drill was not run | Still not run: this environment has no Docker daemon. Findings 1 and 2 are exactly what would have made the first staging attempt fail, so the drill is now plausible; it remains the only unmet acceptance item. |

Residuals recorded honestly:

- The genesis seed set is still configuration. Its digest is persisted and
  checked, and malformed/different sets fail startup, but the set is not part of
  the genesis block hash. Every node must be configured identically before the
  cut; an observer that never configures it cannot participate in bootstrap.
- The correlation-penalty window still reads the legacy per-validator slash
  position. Election validity and EXIT eligibility use the branch-keyed
  ledgers; the penalty is a value calculation at apply time under gate B and is
  not part of the N3/N4 beacon-validity predicate.
- `MAX_ANCESTRY_WALK` still bounds how far a ledger-free read can walk. A
  branch-keyed confirmation resolves old deposits in O(1), so the bound is only
  reached on a store that predates the ledgers.

Verification run in this environment (PostgreSQL present, no Docker daemon):

| Check | Result |
|---|---|
| `mvn -q -DskipTests package` | pass |
| `mvn -B -pl bigt-ai-servercore -am test` | 424 tests, 0 failures, 0 errors |
| `PoSTest, SyncForkTest, StrictFinalityThresholdIT, LateInclusionFinalityIT, ElectionSnapshotActivationIT, ConfirmedReferenceConflictIT, GenesisGateMatrixIT` | 80 tests, 0 failures, 0 errors |
| `AnchorStakeReadDbTest` (N3/N4 + branch-ledger sibling test) | 4 tests, 0 failures, 0 errors |
| `helper/check-layer-deps.sh` | see §8.5 |
| `bash -n helper/prod/prod.sh`, `bash -n helper/prod/prod-order.sh`, `bash -n helper/fulltest/run-tests.sh`, `bash -n helper/fulltest/benchmark.sh`, YAML parse of the four compose files | see §8.5 |

### 8.5 Verification evidence, recorded honestly

`mvn -B verify` was run on the final tree and passed (all 13 modules,
`BUILD SUCCESS`, 2026-11-30). That includes `AnchorRoundTripTest` and
`DirectExchangeTest`, so the two failures noted in the previous evidence are
not reproducible on this host. The DB-backed tests use the local PostgreSQL
instance; earlier claims that they could not run were incorrect for this host
and are superseded by this section. The Docker staging drill is genuinely
unavailable here (no Docker daemon).

```text
mvn -B verify                                         BUILD SUCCESS (2026-11-30)
mvn -B -pl bigt-ai-servercore -am test                424 tests, 0 failures
Named layer0 consensus/IT set                          80 tests, 0 failures
AnchorStakeReadDbTest                                  4 tests, 0 failures
helper/check-layer-deps.sh                             OK
bash -n prod.sh / prod-order.sh / run-tests.sh / benchmark.sh   OK
YAML parse of the four compose files                   OK
```

The 4–5 node `helper/fulltest` mesh drill (finality advancing, finality
surviving a restart, forced reorg converging) is still the one open acceptance
item; it requires Docker, which is unavailable here. The compose files carry
the full §3 matrix, and the seedless fail-fast plus the `remote.sh` seed
derivation mean the next staging attempt fails loudly at configuration rather
than silently at genesis.

### 8.6 Fifth pass (2026-11-30, latest review findings 1–3)

| # | Finding | Change |
|---|---|---|
| 1 | A genesis seed that re-staked disappeared from the election on any anchor that did not descend from the beacon confirming that STAKE (anchor before confirmation, or a sibling branch), so two nodes could disagree about the same beacon | `getActiveStakeDepositsOnAncestry` now checks the row block **and its bond blocks** against the anchor branch. When none is confirmed there and the pubkey is a configured genesis seed, it includes the validator at its configured seed amount (activation is the seed's epoch 0) instead of dropping it. `GenesisValidatorSeeds.configuredSeed` exposes membership from the same configuration whose digest is checked at startup; the `genseed` marker is a deterministic fallback. `ServiceBaseCheck.genesisSeedDeposits` also includes a re-staked configured seed at its seed amount for the empty-set bootstrap path. The confirmed branch still uses the real bond. |
| 2 | The verification notes contradicted each other: one row said the DB tests could not run while later sections said they passed | The old row in §8.3 is marked **superseded** by §8.5/§8.6. This pass ran the DB tests on a reachable local PostgreSQL and records the exact results below. |
| 3 | The 4–5 node staging drill has still not been run | Still open. This host has no Docker daemon (`/var/run/docker.sock` absent), and a rootless daemon cannot start because `newuidmap` is missing, so the mesh cannot be started here. The fixed seed-identity path is what the forced-reorg drill needs; it remains the one unmet acceptance item. |

Tests added for finding 1:

- `AnchorStakeReadDbTest#aReStakedSeedKeepsItsGenesisIdentityOffTheConfirmationBranch`
  uses two real stores. Store X has applied the re-stake (row points at the
  STAKE block), store Y has not (row is the block-less seed). It judges an
  anchor **before** the confirmation and a **sibling** branch: both stores must
  return one validator at the configured seed amount, and the confirming branch
  must return the real bond amount.
- `GenesisGateMatrixIT#aSeedRestakedAfterEpochZeroKeepsProposingAndRestoresOnReorg`
  now also judges a pre-confirmation anchor and a sibling branch, and asserts
  the confirming branch keeps the real STAKE identity.
- `GenesisGateMatrixIT#aSeedRestakeThatNeverConfirmsFallsBackToTheSeed` covers
  the second loss path: the per-epoch stale/unconfirmed reconciliation used to
  `releaseStakeDeposit` the replacement row. It now restores the configured
  seed instead, so a seed-only mesh keeps a proposer even when the replacement
  STAKE never confirms.

Red-before-green (finding 1):

```text
# the store fallback temporarily reverted to the previous "drop the row" path
AnchorStakeReadDbTest#aReStakedSeedKeepsItsGenesisIdentityOffTheConfirmationBranch
  FAILED: the re-staked seed must remain a validator when the anchor does not
  contain its STAKE ==> expected: <1> but was: <0>

# after restoring the fix
AnchorStakeReadDbTest                          Tests run: 5, Failures: 0, Errors: 0
GenesisGateMatrixIT                            Tests run: 4, Failures: 0, Errors: 0
```

Verification run in this environment (PostgreSQL reachable at `localhost:5432`,
no Docker daemon):

| Check | Result |
|---|---|
| `mvn -q -DskipTests package` | BUILD SUCCESS |
| `mvn -B -pl bigt-ai-servercore -am test` | 426 tests, 0 failures, 0 errors |
| `PoSTest, SyncForkTest, StrictFinalityThresholdIT, LateInclusionFinalityIT, ElectionSnapshotActivationIT, ConfirmedReferenceConflictIT, GenesisGateMatrixIT` | 81 tests, 0 failures, 0 errors |
| `AnchorStakeReadDbTest` (N3/N4/branch ledgers + finding 1) | 5 tests, 0 failures, 0 errors |
| `BootstrapWindowPredicateTest`, `ElectionAnchorChainEpochTest`, `GenesisValidatorSeedsTest` | 12 tests, 0 failures, 0 errors |
| `mvn -B verify` (clean reactor, `-Dsurefire.rerunFailingTestsCount=2`) | BUILD SUCCESS, all 13 modules; one timing flake per full run, all passed on rerun |
| `helper/check-layer-deps.sh` | OK |
| `bash -n helper/prod/prod.sh`, `bash -n helper/prod/prod-order.sh`, `bash -n helper/fulltest/run-tests.sh`, `bash -n helper/fulltest/benchmark.sh`, YAML parse of the four compose files | OK |

The full suite has pre-existing timing flakes. A plain `mvn -B clean verify`
passed earlier in this pass; later runs hit
`SyncForkTest#branchLocalJustifiedCheckpointDoesNotPinTheShorterNode`
(`beacon 5 must be created`), `BridgeServiceTest` ("service is not ready") or
`ParallelBranchReconcileTest#lowerHashSameChainlengthSiblingIsRefused`; each
passed when rerun or in the isolated named set. The recorded full run above
used `-Dsurefire.rerunFailingTestsCount=2` and was green. No production
consensus code is involved.

Residual after finding 1: a node that has not received the re-stake block at
all still resolves the anchor from the seed row, which is now the same answer
off the confirmation branch; on a branch that contains the confirmation it
needs the STAKE block body to compute the real bond. That is the existing
row-backed-candidate residual in §8.3, not a local-flag divergence.

## 9. Rollback

There is no rollback after a genesis change: the old chain state is gone unless
the pre-reset DB and Kafka data were backed up. Treat the cut as one-way and
keep the pre-reset snapshots only for forensics, not for restart — replaying
them against the new image would advertise a different genesis.

## 10. Implementation status of the 2026-12-02 plan

Landed in this cut (code + tests):

- **D1** chain-neutral `GENESIS_VALIDATORS` (legacy `L0_GENESIS_VALIDATORS` alias),
  fail-fast on a fresh store with no seed and no stake on every network, and
  the launcher pass-through (`prod.sh`, `prod-order.sh`, `prod-social.sh`,
  prodsim compose, `genesis5.sh` per-chain lists).
- **D2** the validator-list digest is a genesis coinbase datum, so two lists are
  two genesis hashes. Covered by `GenesisValidatorGenesisHashTest`.
- **D3** ORDER hardening from block 0 (`OrderMatchL1ParamsTest`).
- **D7, partial**: justification no longer reads the wall clock and fails closed
  on ancestry errors; the H10 ever-finalized walk reports whether it covered the
  ancestry and the bootstrap window stays closed when it did not; the
  fork-choice length lead may only decide a pass in which the current branch
  holds no majority; the leak seed is the ancestry's finalized epoch (no
  `ckpt_`/`fsep` read in that path); `StakeService.stateTransitionActiveEpoch`
  and its dead fallback branch are gone.
- **D5** the ORDER default stays `ORDER_RESET_CARRYOVER=1`; `genesis5.sh`
  exports the per-chain list and `prod.sh reset --yes` exists.
- **Fulltest harness** (`helper/fulltest`): three committed validator
  identities (`validator-{0,1,2}.env`) and the shared bootstrap list
  (`validators.env`) load through `env_file`; the node PostgreSQL publishes
  55432 instead of colliding with a host 5432; the host suite runs in its own
  `layer0_selftest` database with the node list stripped from the JVM; a trap
  tears the mesh down on failure. `testall.sh` now completes end to end.

Still open (do not claim these are done):

1. ~~PQ dual-suite height (D7).~~ **Done (2026-12-02): removed.** It was
   deleted rather than promoted to a network parameter:
   `net.bigtai.pq.dualActivationHeight`, `PQConstants.dualActivationHeightFromProperty()`,
   `PQScriptUtils.slhDsaRequiredForTx()` and the `NetworkParameters`
   suite-activation map are gone. The policy is fixed: ML-DSA-87 mandatory;
   SLH-DSA verified when present, never required. `PQSignaturePolicyTest`
   pins it, including a guard that setting the removed property has no effect.
2. ~~ORDER genesis integration test.~~ **Done.** `OrderGenesisBootstrapDbTest`
   runs two real PostgreSQL stores through the production seeder, verifies the
   first beacon signed by the seed, confirms the STAKE through
   `PosTransitionService.applyConfirmed`, asserts the boundary snapshot and
   derives finality >= 1 from the embedded votes on both stores. It also pins
   the seedless-startup refusal and the two-lists/two-hashes property.
3. **`helper/prodsim/genesis-all.sh`** (Phase 7) and the real-host drill (D4,
   acceptance item 10).
4. **Phase 4 red/green coverage.** The H10 cap/read-failure and leak-seed
   changes have dedicated tests; the justification (no wall clock, fail closed)
   and fork-choice (length lead under the majority rule) changes are covered by
   the existing suites but do not yet have a purpose-built "red without the fix"
   test. Add those before claiming Phase 4 complete.
5. **Phase 5 disabled-test sweep.** `ConsensusPhase0HarnessIT` C2 is rewritten
   for the ancestry seed and enabled; C3 stays `@Disabled` with a written
   reason (the harness never finalizes, so the bootstrap path legitimately
   remains the authentication path). `TokenL1Test` is a Spring-context test
   whose only observed failures were the concurrent-run peer-port collision
   (`BindException`); it passes in the serial full verify. Only C3 remains
   disabled in servercore/layer0/order, with its reason.

### Verification of this cut (2026-12-02)

- `mvn -DskipTests package` — SUCCESS (all modules).
- `mvn -B clean verify` — SUCCESS on all ten modules (core, servercore, bridge,
  evm, layer0-server, l1-order-server, l1-contract-server, l1-payment-server,
  l1-social-server). servercore 506 tests (baseline 494); ORDER 189 tests;
  core 476 tests; layer0 Spring ITs green (one pre-existing
  `BridgeServiceTest` readiness flake passed on rerun).
- `bash helper/check-layer-deps.sh` — OK; no `net.bigtai.l1.*` import in
  servercore/layer0 main.
- PQ dual-suite height removal: `PQSignaturePolicyTest` (6 tests) green,
  including the guard that setting the removed property changes nothing.
- `OrderGenesisBootstrapDbTest` — green (two real stores: seed → first beacon →
  STAKE confirmed → snapshot → finalized >= 1; seedless start refused; two
  lists → two genesis hashes).
- `bash -n` on every changed script — OK.
- `helper/testall.sh` — green end to end: layer guard, core, servercore 506
  tests, then the Docker L0 network suite (3 nodes + 3 postgres + Kafka) on the
  committed validator identities.
- Still open: the prodsim combined harness and the real-host drill (D4/D6),
  and a purpose-built red/green test for the justification and fork-choice
  changes. These are the only items from the plan that are not executed here.
