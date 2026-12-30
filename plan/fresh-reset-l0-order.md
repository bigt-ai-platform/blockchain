# Historical decision record: fresh L0 + ORDER reset (superseded)

> **Superseded as an operating procedure (2026-12-30).** Do not execute any
> reset procedure from this document. It records the 2026-11-30/2026-12-02
> decisions that led to re-cutting L0 and the `ordermatch` ORDER chain, and it
> predates the current reset tooling and consensus rules. Several of its
> decisions were later reversed or removed; see the disposition in §0 and the
> current authoritative sources:
>
> - `helper/prod/l0-reset.md` — L0 reset/upgrade runbook (`prod.sh reset --yes`,
>   `GENESIS_VALIDATORS`, genesis payout/multisig, bridge vault/bootstrap
>   preflight, `BRIDGE_BOOTSTRAP_STATES`, readiness and verification gates).
> - `helper/prod/reset-order.md` — ORDER reset runbook, including the
>   coordinated fresh-cut requirements (`ORDER_RESET_WITH_L0=true`,
>   `ORDER_RESET_KEEP_BIG=0`) and the retirement of legacy carry-over/bridge
>   re-mint reset modes.
> - `AGENTS.md` — consensus fixes and the inactivity leak are unconditional
>   from genesis; all activation epoch/height gates and their configuration are
>   removed; no legacy-path fallback and no agent production deployment.
> - `plan/staking-economics-100b.md` — fixed 100,000,000,000 BIG supply
>   pre-minted at genesis, no post-genesis mint, L1 chains receive BIG only by
>   bridge peg, staking/seat/churn parameters, and bridge committee/full-set
>   root rules. `plan/staking-bridge-committee-design.md` covers the bridge
>   committee design.
>
> **Current mandatory inputs on any fresh genesis:** the fixed 100B BIG supply
> minted once in the L0 genesis coinbase (no additional minting; L1 BIG only via
> bridge peg), `GENESIS_VALIDATORS` on every PoS chain, `BRIDGE_BOOTSTRAP_STATES`
> and the bridge vault identity, and a coordinated L0+ORDER+SOCIAL reset
> (`prod.sh reset --yes`, `prod-order.sh reset`, `prod-social.sh reset` per the
> runbooks). ORDER carry-over is not supported: `ORDER_RESET_KEEP_BIG=0` is
> required for the coordinated fresh cut and `prod-order.sh reset` refuses the
> retired carry-over/re-mint modes.

Status: **historical decision record only; not an operating instruction.**
The 2026-11-30 activation-gate design (including the gate tables and the
manual L0 reset workaround in earlier revisions of this file) was removed or
replaced. The current decisions and procedures are the runbooks and `AGENTS.md`
linked above.

## 0. Decisions of 2026-12-02 (D1-D7) with current disposition

The table is a historical record of the 2026-12-02 decisions. Where a later
revision of this document described an obsolete gate matrix or the old
"deferred" state, this disposition reflects the current tree.

| # | Historical decision | Current disposition |
|---|---|---|
| D1 | First validator set on every PoS chain | Still current: `GENESIS_VALIDATORS` is chain-neutral (`L0_GENESIS_VALIDATORS` remains an alias); a fresh PoS store with no seed and no stake refuses to start on every network. `prod.sh`, `prod-order.sh` and `prod-social.sh` pass it through. |
| D2 | Validator list in the genesis hash | Still current: the digest of the configured list is committed by `UtilGeneseBlock.buildGenesis` when non-empty; two different lists are two different genesis hashes and the P2P handshake refuses the mismatch. |
| D3 | ORDER hardening from genesis | Still current: `OrderMatchL1Params.HARDENING_ACTIVATION_CHAINLENGTH = 0`. |
| D4 | Strict finality vs host layout | Historical accepted-risk note only. Strict finality is unconditional under current consensus (no activation gate); the topology/host-loss caveat and operational mitigation are documented in the current consensus and reset runbooks. |
| D5 | ORDER carry-over | **Superseded/reversed.** Legacy ORDER carry-over and bridge re-mint reset modes are retired. The supported coordinated reset requires `ORDER_RESET_KEEP_BIG=0` and funds ORDER from the fresh L0 through `init-setup`/peg-ins; `prod-order.sh reset` refuses carry-over. `ORDER_RESET_CARRYOVER` is a retired flag ignored by reset and must not be used to enable carry-over. See `helper/prod/reset-order.md`. |
| D6 | What "all chains" covers | Current: coordinated reset tooling exists for L0, ORDER and SOCIAL; the start-from-genesis harness covers PAYMENT and contract/EVM. L0 reset is implemented by `helper/prod/prod.sh reset --yes` and guarded by `helper/prod/l0-reset-test.sh`; follow `helper/prod/l0-reset.md` and `helper/prod/reset-order.md`. |
| D7 | Node-local inputs in shared consensus rules | Still current: node-local inputs are fixed as part of the redesign; the leak seed and finality come from chain ancestry, not local markers. Details are in the consensus review/implementation records under `plan/`. |

Historical decisions that are **no longer current**:

- The 2026-11-30 activation-gate concept was removed rather than set to epoch 0.
  Consensus fixes apply at every epoch; there are no activation epoch/height
  gates, no gate environment variables to set, and no legacy-path fallback.
- The historical gate defaults/open-decision rows that proposed keeping
  strict finality or the inactivity leak off are superseded: both rules are
  unconditional from genesis under `AGENTS.md`.
- The historical manual L0 reset sequence (manual database/topic wipe without
  `prod.sh reset`) is unsafe and removed. Use `helper/prod/l0-reset.md` and
  `prod.sh reset --yes`.
- The historical ORDER carry-over default is retired. Do not enable ORDER
  carry-over; see `helper/prod/reset-order.md`.

## 1. Historical rationale for the re-cut

The 2026-11-29 review identified consensus fixes that could not safely change
already-stored chain validation in place. A fresh genesis has no pre-reset
history, so the fixes could be made unconditional from the genesis block
instead of behind activation gates. What did not disappear is the requirement
that every node run the same image and the same genesis inputs, and that each
rule be correct from genesis with no legacy fallback and no partial root.

## 2. Historical scope notes

The original scope notes (L0 fresh genesis; ORDER fresh genesis; SOCIAL/PAYMENT
handling; contract/EVM follow-up) were superseded by the current runbooks:
`helper/prod/l0-reset.md` defines the L0 reset scope and wipe order, and
`helper/prod/reset-order.md` defines the coordinated L0+ORDER+SOCIAL cut. The
fixed 100B staking/bridge genesis rules and bridge bootstrap preflight are
mandatory current inputs and were not part of the original note.

## 3. Historical gate matrix (removed)

The former gate matrix and all gate configuration values are obsolete and
removed from the tree. Do not set, pass or document consensus activation gate
variables. `AGENTS.md` §"Consensus fixes are unconditional" is authoritative:
every consensus fix is correct from the genesis block and every node must run
the same image.

## 3.1 Historical strict-finality topology note

The earlier topology note recorded an accepted risk that a host outage could
halt finality under a five-validator/two-host layout. That decision is
historical context only; strict finality is unconditional in current consensus
and the operational topology requirements live in the current runbooks.

## 3.2 Historical election-validity rationale

The earlier rationale for deriving bootstrap-window, empty-snapshot and
finality state from chain ancestry (rather than local markers or shared rows)
is retained in the consensus design/review records under `plan/` and in the
current tests. It is not an operating procedure.

## 4. Historical ORDER carry-over decision (superseded)

The 2026-11-30/2026-12-02 notes described elective ORDER carry-over as a
product/treasury decision and left it deferred. That decision is superseded:
legacy carry-over is retired because carried BIG has no L0 lock behind it on a
fresh L0. The coordinated fresh-cut procedure requires
`ORDER_RESET_KEEP_BIG=0`, stages no carry-over/skip/lock-list files and funds
ORDER from the fresh L0. See `helper/prod/reset-order.md`.

## 5. Historical inactivity-leak note (superseded)

The former note discussed keeping the inactivity leak disabled. The activation
gate no longer exists and the inactivity leak is unconditional from genesis
under `AGENTS.md`. Value-real leak accounting is documented in the current
consensus and staking design records; no obsolete gate value should be set.

## 6. Historical reset-tooling gap (closed)

The former note claimed L0 reset had to be performed manually because
`prod.sh reset` did not exist. That gap is closed: `helper/prod/prod.sh reset
--yes` is implemented and documented in `helper/prod/l0-reset.md`, with the
guarded test sequence in `helper/prod/l0-reset-test.sh`. Do not use the removed
manual database/topic wipe sequence; always follow the current runbooks.

## 7. Historical manual procedure (removed)

The old manual procedure section is deleted because it is unsafe and omits
mandatory genesis inputs. Current coordinated reset steps, preflight checks,
write/stop ordering, bridge bootstrap state, payout/validator handling and
verification gates are documented in `helper/prod/l0-reset.md` and
`helper/prod/reset-order.md`.

## 8. Verification history

The 2026-11-30 local verification results are historical evidence only. Current
verification evidence is recorded in `plan/verification/` (the latest
consensus-reset snapshot/floor review records and the full-tree verification
cards). No operating instructions are contained in this file.
