# Review: fresh-reset-l0-order.md

Date: 2026-12-27. Reviewed against `fa9c251d2`. Method: code and runbook
reading only, no tests or production scripts run. The plan itself was not
edited.

**Verdict: keep as a historical decision record, but do not execute or use it
as the reset procedure.** It predates the removal of activation gates, the
genesis-fixed light-client bridge, the 100B staking economics, and the restored
`prod.sh reset` tooling. Several sections now contradict the code and the
current `helper/prod/l0-reset.md` runbook.

## Blockers

### B1. Scope is wrong: L0-only is refused and SOCIAL must be reset too

§2 says only L0 and ORDER are reset and that social, payment, nft and
contract/EVM are untouched (`plan/fresh-reset-l0-order.md:70-77`). The
genesis-fixed light-client bridge now makes that impossible: an L0-only reset
strands every L1 chain's stored L0 bootstrap, and a kept L1 chain rejects
every new L0 proof (`helper/prod/l0-reset.md:1-16`).

Current code refuses the plan's procedure:

- `prod.sh reset` requires `L0_RESET_WITH_L1=true` and refuses a set
  `BRIDGE_BOOTSTRAP_STATES` before touching anything (`helper/prod/prod.sh:1787-1804`).
- `prod-order.sh` refuses an L1-only reset and requires
  `ORDER_RESET_WITH_L0=true`; `prod-social.sh` has the matching
  `SOCIAL_RESET_WITH_L0=true` guard (`helper/prod/l0-reset.md:12-16`,
  `helper/prod/prod-order.sh:97-116`).
- The supported sequence is L0 first, then ORDER and SOCIAL in the same
  window, then the new `BRIDGE_BOOTSTRAP_STATES` on every L0 node. The plan
  does not mention any of these steps.

### B2. The gate matrix is obsolete and internally contradictory

The only accurate part is the top note saying the gates were removed
(`plan/fresh-reset-l0-order.md:3-8`). The rest still instructs operators to
set removed environment variables:

- §3 lists `L0_CONSENSUS_FIX_*` and `L1_TOKEN_CREATION_FIX_*` values
  (`plan/fresh-reset-l0-order.md:82-108`).
- the open-decisions table still decides gate defaults and `-1` values
  (`plan/fresh-reset-l0-order.md:42-52`).
- §7 and §8 tell operators to verify gate values and gate-off behavior
  (`plan/fresh-reset-l0-order.md:260-287`).

Those variables and gate classes no longer exist. Consensus fixes,
strict finality and the inactivity leak are unconditional. Following §3 or
§7 would at best be a no-op and at worst mislead the cut operator into
expecting controls that are absent.

### B3. Strict finality topology risk is not merely "keep G1 off"

§3.1 says strict finality stays disabled (`G1=-1`) so a host loss does not
halt finality (`plan/fresh-reset-l0-order.md:113-130`). There is no such gate:
the strict threshold is unconditional (`CasperService.justificationThreshold`,
`bigt-ai-servercore/.../CasperService.java:3512-3514`).

With the recorded five-validator/two-host layout, losing one host leaves less
than the required `> 2/3` stake. The plan's accepted risk (D4) is therefore
the actual shipping behavior, not an option the cut can reserve for later.
Before a fresh genesis the operator must either change the host topology or
explicitly re-accept a host-loss finality halt and run the real-topology
drill. The plan's "enable after §3.1" path does not exist.

### B4. ORDER carry-over is retired and refused

D5 says keep ORDER carry-over on (`ORDER_RESET_CARRYOVER=1`), and §4 defers
the decision (`plan/fresh-reset-l0-order.md:27`, `:202-221`). Current scripts
reject that path: a coordinated L0+ORDER cut requires
`ORDER_RESET_KEEP_BIG=0`, because re-cutting L0 destroys the vault collateral
that old BIG was locked against. Carry-over and bridge re-mint modes are
retired (`helper/prod/reset-order.md`, "Legacy preservation modes";
`helper/prod/prod-order.sh:97-117`).

The plan must record the supported outcome: ORDER starts with no old BIG,
then validators stake and the chain is funded from the fresh L0 with
`init-setup` or fresh peg-ins. `prod-order.sh big-report` is a diagnostic, not
a §4 decision check.

### B5. The tooling gap is closed; the manual sequence is now unsafe

§6 says `prod.sh reset` does not exist and gives a manual sequence that
removes containers and drops databases (`plan/fresh-reset-l0-order.md:237-258`).
That is stale. `prod.sh reset --yes` exists and enforces coordinated-cut,
live-config capture, bridge-vault, weak-subjectivity, stale-genesis-CSV,
Kafka-quorum, PostgreSQL preflight, and image checks before the destructive
step (`helper/prod/prod.sh:1784-1923`). The manual sequence bypasses those
guards and is not the supported path.

Use `helper/prod/l0-reset.md` and `helper/prod/reset-order.md`. The plan should
replace §6 with a pointer to those runbooks and record that the manual
procedure is retired.

### B6. The inactivity leak, G4 and penalty sink sections are obsolete

§5 says the reset ships with G4 off and the leak is weight-only
(`plan/fresh-reset-l0-order.md:223-235`). The leak is now unconditional and
value-real, and the fixed-supply policy routes slashed and leaked value to
the deterministic protocol reserve (`PenaltySink`, leak record v4) instead of
burning it. There is no G4 `-1` state to select.

This matters for the cut:

- a fresh chain will exercise leak application without an activation gate;
- the expected UTXO shape and supply invariant include the reserve output;
- the plan's phrase "burn the bonded outputs and mint the reduced value"
  no longer describes the supply policy.

The reset plan needs a current reference to
`plan/staking-economics-100b.md` and the penalty-sink verification evidence.

### B7. The plan omits the current 100B staking, fee and bridge genesis rules

The plan is the decision record for the re-cut, but it says nothing about the
genesis-visible rules now on the tree:

- `StakeWeights` fixes 1,024 active seats, 1,000,000 BIG minimum, 32,000,000
  BIG effective cap, 256-epoch leases and churn (`StakeWeights.java:17-48`).
- Fees use the production v1 0.5 BIG base and the fixed-supply penalty sink.
  The optional 85/15 proposer split remains an open choice.
- The bridge light client is genesis-fixed and every chain needs the
  coordinated bootstrap workflow, `SlotDataCodec` v5, and the bridge drill.
- `GENESIS_VALIDATORS` bootstrap amounts must satisfy the new minimum/effective
  limits and the genesis distribution decision. The plan still uses the legacy
  `L0_GENESIS_VALIDATORS` name as its primary spelling and does not tie the
  bootstrap list to the 100B allocation or the "one genesis key holds all 100B"
  open decision in `plan/staking-economics-100b.md`.
- The bridge commitment cap is 1,024, but the legacy certificate builder still
  fails closed above 64 signers until the committee wire migration and operator
  proof-budget choice are approved. A reset now has to decide whether that
  migration ships with this cut or remains a follow-up.

These are not implementation details for a later pass: a fresh genesis is the
point where they become effective, and a second fresh genesis is expensive.
Either fold the open decisions into this plan or explicitly link the separate
approved decision records and keep only the reset mechanics here.

## Corrections to the plan's facts

| Plan | Current tree / runbook |
|---|---|
| §2: social is untouched after an L0 reset | L0+ORDER+SOCIAL must be re-cut in one coordinated window; L0-only and L1-only resets are refused |
| §2/§4/D5: ORDER carry-over on or deferred | carry-over is retired and refused; `ORDER_RESET_KEEP_BIG=0` is required |
| §3: `L0_CONSENSUS_FIX_*` and `L1_TOKEN_CREATION_FIX_*` values | all those gates and env values were removed; rules are unconditional |
| §3.1: G1 strict finality can be kept `-1` | strict finality is unconditional in `justificationThreshold` |
| §5: G4 inactivity leak can be kept `-1` and is weight-only | leak is unconditional and value-real; penalties transfer to the protocol reserve |
| §6: `prod.sh reset` missing, manual sequence required | `prod.sh reset --yes` exists and has preflight guards; use `l0-reset.md` |
| §7: ORDER reset then restart dependent services | includes SOCIAL reset and `BRIDGE_BOOTSTRAP_STATES` update after all L1 cuts |
| §8: verify gate env values, strict finality off, `big-report` decision | verify coordinated cut, bootstrap specs, `SlotDataCodec` v5, bridge state/drill, current fulltest/drill evidence |
| D6: L0 `prod.sh reset` still open | implemented; `helper/prodsim/genesis-all.sh` and real-host drill remain open |
| §10: D5 says ORDER default stays `ORDER_RESET_CARRYOVER=1` | script default may parse for legacy diagnostics, but reset refuses carry-over and requires `ORDER_RESET_KEEP_BIG=0` |

Internal contradictions also predate the current changes: D5 says keep
carry-over on while §4 says deferred; D6 says full reset tooling for SOCIAL
while §2 says SOCIAL is untouched; D4 accepts the host-loss finality risk while
§3.1 says to disable the rule that creates it.

## Verification notes are historical, not cut evidence

§8.1 through §8.6 record 2026-11-30 and 2026-12-02 builds, test counts and
"no Docker daemon" status. They are useful as history, but they are not
evidence for the current image and they list obsolete gate checks. The current
cut gate must cite the current full `mvn -B verify`, `helper/check-layer-deps.sh`,
the fulltest/fault/leak/seed-outage drills, `RemoteBridgeDrillIT` with the C2
attack on the deployed stack, and the current image/jar parity evidence. The
100B verification record is `plan/staking-economics-100b-verification.md`.

## What still holds

- D1, D2 and D3 remain implemented: `GENESIS_VALIDATORS` fail-fast/digest
  commitment, ORDER hardening from block 0.
- D7's node-local input fixes remain part of the tree, subject to the later
  review records and approval-gated items.
- D4's topology risk is real and more important now that strict finality is
  unconditional.
- §9 rollback guidance remains correct: a genesis change is one-way, and old
  databases/Kafka logs are for forensics, not restart.
- `helper/prodsim/genesis-all.sh` is still missing, and the real-host drill is
  still required.

## Recommended action

Do not run the plan's §3, §6 or §7 sequence. Treat the plan as superseded by:

- `helper/prod/l0-reset.md` and `helper/prod/reset-order.md` for the coordinated
  L0+ORDER+SOCIAL cut and bootstrap workflow;
- `plan/staking-economics-100b.md` for the 100B genesis rules and open
  allocation/reserve decisions;
- the current approval and verification records for bridge, strict finality
  and pending consensus rules.

Then rewrite or annotate the plan in one pass:

1. replace §2 with the coordinated L0+ORDER+SOCIAL scope;
2. mark §3 and the gate-decisions table historical, and record the
   unconditional rules and the strict-finality topology decision;
3. replace §4 and D5 with the no-carry-over fresh-cut policy;
4. replace §5 with the current value-real leak and penalty-reserve behavior;
5. replace §6 with the `prod.sh reset` preflight summary and runbook link;
6. replace §7 and §8 with the coordinated procedure and current verification
   gates;
7. fold in or explicitly link the 100B genesis allocation, fee, penalty-sink
   and bridge committee decisions before any operator cut.
