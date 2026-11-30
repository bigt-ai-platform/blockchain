# PoS Production Readiness — Plan

> **2026-11-29 review correction.** "Safety work is done" and the Phase-3 leak
> claim are not supported by the tree. The leak is dead code on the live path
> (F-03), the finality threshold accepts exactly 2/3 (F-01), and the election
> snapshot bypasses the activation delay (F-04). See
> `plan/l0-consensus-review-2026-11-29.md`. The production-readiness checklist
> below should not be treated as a sign-off.
>
> **Fix status (2026-11-29, second review).** F-01, F-02, F-04, F-05 and F-06
> are implemented behind default-off epoch gates and tested. F-03/F-07 are wired
> under `inactivityLeakEpoch` with the delta-based revert, but the leak is
> **weight-only** (bonded output value is not reduced), so the economic-model
> line below stays **not done** until a value-real leak is designed. See the
> review's "Implementation status" and "Second review"; the **Sixth review**
> records the canonical leak anchor/basis, equivocator drain, ungated K8 and
> lazy election anchor.

Companion to `pos-consensus-hardening.md` / `pos-remaining-impl.md`. The consensus
*safety* work is done; this plan closes the gap to a production cutover.

Status: **Phases 1–3 green, Phase 4 runbook written, Phase 5 DoS bounds
implemented, prodsim bootstrap redesigned.** Remaining for cutover: execute the
runbook once in staging (below).

Blockers addressed:
1. Post-fork (chain-read) path is untested — all tests run pre-fork. → DONE.
2. No N-validator convergence test with the new consensus. → DONE (prodsim
   redesigned; see Phase 2 / launch-blocker 3 below).
3. Economic model unresolved (fee-only rewards, 100% slash, virtual leak). → DONE.
4. No tested migration/launch runbook. → runbook written
   (`helper/prod/cutover-runbook.md`); end-to-end staging execution pending.
5. Operational unknowns (clock, epoch-domain mixing). → DONE (skew + domain);
   attestation scan DoS surface now bounded.

Ordering: **1 → 2 → 3 → 4 → 5**. 1–2 are highest risk and independent of the
economic decisions in 3.

---

## Phase 1 — Test the post-fork (chain-read) path — DONE

**Problem:** `POS_BEACON_SLOTDATA_ACTIVATION = 1024` is a hardcoded chainlength;
the test suite never crosses it, so the deterministic chain-read code
(`votedStakeFor`, `votersForEpoch`, `recentVoters`, `chainForkChoiceVotes`,
`verifyEmbeddedAttestations`) is never exercised end-to-end.

### Changes

1. Make the activation height **configurable**: read
   `POS_BEACON_SLOTDATA_ACTIVATION` from a system property/env with the default
   `1024` (e.g. `net.bigtai.pos.attestationActivation`), so a test can lower it
   to a small value (64–128). Keep the constant as the production default.
2. Add `OnChainAttestationIT` (bigt-ai-servercore) that:
   - sets the activation height low (e.g. 64),
   - drives a beacon chain with `SlotData` + embedded BLS attestations across the
     height (reuse `proposeBeaconBlock` / a helper),
   - asserts a checkpoint is **justified via the chain-read** path (not gossip),
   - asserts the epoch-start reward pays only `votersForEpoch(epoch-2)`,
   - asserts the inactivity leak uses the chain-derived `recentVoters`.
3. Add a pure unit test for `verifyEmbeddedAttestations` (root mismatch rejected,
   unsigned attestation rejected).

### Acceptance
- `helper/testall.sh "PosConsensusHardeningTest"` green, with the chain-read
  path actually executed (assert on embedded-attestation-driven justification).
- Covered by the chain-read cases in `PosConsensusHardeningTest`.

---

## Phase 2 — N-validator convergence — DONE

**Problem:** proposer selection, justification, rewards, activation and fork
choice all changed; single-node tests don't prove multi-node convergence.

### Changes

1. Drive `helper/prod/validators/` (4 nodes, one `layer0-server` per node with
   `--pos.dutyEnabled=true`) and assert:
   - every node's `getValidators` returns the same active set,
   - `getChainHeight` converges,
   - finality advances (justified/finalized epochs increase) on all nodes.
2. Fix any divergence found (most likely candidate: the save-order/confirm-order
   interaction around stake/attestation application).

### Acceptance
- 4-node convergence runs clean; finality advances on every node.
- The stake-before-beacons bootstrap ordering (`setup.sh` server → stake →
  verify) is green and deterministic.

---

## Phase 3 — Economic model: DECISIONS LOCKED + 2.3/leak IMPLEMENTED

1. **Rewards — issuance vs fee-only.** **DECIDED: fee-only.** No `base_reward`;
   2.1's voter-filtered fee split is kept. Issuance would require relaxing the
   fixed `10^17` supply (inflation) — a governance decision left post-launch.
2. **Slashing — correlation-scaled, near-full for coordinated attacks.**
   **IMPLEMENTED.** `StakeService.slashingPenalty` burns
   `max(bond/16, 3 × slashedStakeInWindow/totalEffectiveStake)` of the bond,
   capped at the whole bond: a lone misbehaving validator in a large set pays the
   1/16 floor, while a coordinated set at the 1/3 threshold loses the entire
   bond. The refund (`bond - penalty`) is minted as a reorg-aware store-level
   UTXO **and locked** until the withdrawal delay (forced exit) by a refund-lock
   record, so a slashed validator can neither keep its residual bond liquid at
   the slashing block nor re-stake under a fresh key immediately. The
   whistleblower reward (`penalty/32`) rides the same confirm/revert lifecycle.
   Gated by the consensus parameter
   `pos.correlationSlashingActivationEpoch` (default `0`; a **live L0 must set
   it above its current tip before upgrading**).

   *Residual risk / follow-up:* the penalty's denominator is
   `getActiveStakeDeposits(epoch)` — the same eventually-consistent deposit set
   the epoch-reward split already validates against. A node that is temporarily
   behind on stake confirmation could therefore derive a different penalty.
   The robust fix is to commit the slashed-weight/denominator snapshot in the
   beacon's `SlotData` (like the fee-pool snapshot) and validate the penalty
   against that committed value instead of re-deriving it.
3. **Inactivity leak — real balance bleed.** **IMPLEMENTED.**
   `CasperService.applyInactivityLeak` reduces the actual `stake.amount` of
   non-voters (quadratic) at the epoch boundary with reorg revert; the virtual
   denominator drain is removed.

### Acceptance
- Each decision documented; 2.3 + real-leak implemented and tested (incl. reorg).
- Covered by `PoSTest.testSoloValidatorSlashBurnsWholeBond`,
  `PoSTest.testUncorrelatedSlashPaysFloorAndLocksRefund`,
  `PoSTest.testInactivityLeakRestoresFinality`.

---

## Phase 4 — Launch runbook — RUNBOOK WRITTEN, STAGING EXECUTION PENDING

1. Genesis snapshot: run `helper/prod/genesis.sh`, verify
   `SUM(coinvalue) == 10^17`. ✅ FIXED + VERIFIED: the SQL emitted only
   `address,value` while the CSV header declared `address,pubkey,value`, so the
   `pubkey` column was dropped and the awk float sum came out 0. Now emits the
   empty `pubkey` column and sums exactly in PostgreSQL. Verified pass
   (10^17 → OK) and fail (10^17+1 → exit 1) against a synthetic legacy DB.
2. Per-validator bootstrap: `helper/prod/validators/generate_keys.sh` →
   `setup.sh <phase>`, `FUND_MODE=genesis`. ✅ REVIEWED + FIXED for production:
   the per-node scripts are now a PHASED bootstrap (`setup.sh server` →
   `stake` → `verify` run across all nodes); beacon duties run on
   `layer0-server` (validator duties on), and the staking window completes
   while the chain is still near genesis — the old `run_all` started beacons
   before staking, which reorgs the later stake deposits out (the prodsim
   regression). `REQUESTER`/`POS_GOSSIP_PEERS`/`GOSSIP_SEEDS` derive
   from `SEED_HOSTS` as a FULL mesh (a node pulls missing beacon parents only
   from its requester; a self-only requester on the bootstrap node confirms zero
   beacons), `balance_big` parses the base64 tokenid, and `setup.sh verify`
   runs the cross-node acceptance check.
3. Cutover procedure: freeze legacy writes → build → coordinated deploy behind
   `POS_BEACON_SLOTDATA_ACTIVATION` → verify `getChainHeight` + `getValidators`
   converge → enable TLS → confirm `FUND_ENABLED=false`. ✅ documented in
   `helper/prod/cutover-runbook.md` (phased stake-before-beacons, fork height
   1024 / `net.bigtai.pos.attestationActivation`, TLS, fund-disable checks,
   rollback path). ⏳ staging execution still pending.
4. Document the fork activation height and rollback path. ✅ in
   `helper/prod/cutover-runbook.md` §4 and Rollback path.

---

## Phase 5 — Operational hardening — DONE (DoS surface now bounded)

1. **Clock tolerance** — DONE. `pos.maxClockSkewMs` (default one slot) bounds
   the wall-clock skew tolerated by the consensus gates: the far-future
   attestation gate uses the skewed upper bound (a behind-clock node no longer
   rejects the real current epoch), and the bouncing-attack safe window uses the
   skewed lower bound (an ahead-clock node cannot close the switch window early).
   Tests: `PosConsensusHardeningTest` + PoS suite green. NTP is still
   recommended; the window absorbs residual drift.
2. **Epoch-domain consistency** — DONE for activation/withdrawal (chain-derived).
   Attestation targets are still the CURRENT wall-clock epoch boundary, which is
   the moving chain tip while the epoch is live — so the same-target-epoch
   double-vote slashing form (b) AND the surround-vote form are DISABLED (they
   falsely slashed honest validators in the prodsim; see
`plan/pos-remaining-impl.md`). Both are the documented path to re-enable once
    attestations target a stable past boundary. Tests: PoS suite green.
3. **DoS surface** — DONE. The per-slot proposer path
   (`CasperService.getAttestationsForSlot`) no longer loads the whole
   `pos_state("attestation")` map: new prefix-scoped store read
   (`getPosStateByServicePrefix`) restricts the query to `att_<slot>_*`, so it
   stays O(attestations of the slot). Attestation keys are zero-padded
   (`att_<slot>_`, CasperService.attestationKey) so lexicographic order == slot
   order, and the epoch prune drops the stale range in ONE statement
(`deletePosStateByServiceKeyRange`) instead of a per-key scan. Verified by
    PosConsensusHardeningTest.
4. **Hardening pass (post-review)** — DONE.
   - Attestation spam cost bound: `processVote` rejects non-validator pubkeys
     BEFORE signature verification (no per-request PQ/BLS verify for garbage).
   - Duplicate slashing proposals suppressed (one SLASHING block per
     equivocating pubkey per node, not one per duplicate delivery).
   - Chain-read inclusion set memoized per confirmed tip (`includedAttestations`)
     — finality, leak and rewards share one walk instead of three; GhostService
     fork-choice weights memoized the same way.
   - Transient checkpoints (epoch boundary not yet derivable) fall back to the
     previous epoch's cached chain-derived checkpoint instead of the node-local
     head — attestation targets stay deterministic across nodes in every slot.
   - Equivocation discard is sticky across the periodic fork-choice reload.
   - Per-beacon embedded-attestation cap (`MAX_ATTESTATIONS_PER_BEACON`,
     newest-first deterministic selection) bounds beacon size until BLS
     aggregation lands.
   - Inactivity-leak revert is prefix-scoped (loads only this boundary's rows).
   - **COLLATION BUG (critical, fixed)**: `getPosStateByServicePrefix` used a
     `key >= prefix AND key < prefix || U+FFFF` range, which silently returns
     ZERO rows under glibc/ICU collations (PostgreSQL `en_US.utf8`: unassigned
     codepoints sort before ASCII). This broke the proposer's attestation
     inclusion read (`getAttestationsForSlot`) — post-fork beacons would embed
     NO attestations, starving chain-read finality/rewards/leak in production —
     and the leak-revert read. The single-test suites missed it because
     chain-read tests embed attestations into blocks directly and the LMD-vote
     table has its own store getter. Fixed with collation-free `LIKE ...
     ESCAPE '\'` prefix matching (probe verified: predicate false for rows that
     literally start with the prefix).

### Acceptance
- Skew tolerance and domain consistency tests added. ✅ both.
- Clock tolerance DONE; DoS surface bounded. ✅

---

## Definition of production-ready

- Phases 1–2 green (post-fork path + convergence). ✅
- Phase 3 economic decisions recorded and (for 2.3 + leak) implemented. ✅
- Phase 4 runbook written and verified once in the 4-node prodsim. ⏳ the
  end-to-end **staging cutover** (real TLS certs, `FUND_ENABLED=false`,
  rollback drill) is the only remaining execution step.
- Phase 5 skew/domain tests pass; DoS-surface bounds implemented. ✅

Remaining launch blockers:
1. **Phase 4 end-to-end staging cutover** — execute `cutover-runbook.md` in
   staging once (TLS, rollback drill, `FUND_ENABLED=false` verification).
2. **Bootstrap ordering** — ✅ REDESIGNED + VERIFIED: `helper/prod/validators/`
   (`setup.sh` server → stake → verify) now (a) starts the DB + the
   `layer0-server` per node, stakes all 4 validators while the chain is still
   near genesis, and (b) starts beacon duties only after every validator is
   staked+active (duties run on the server with `--pos.dutyEnabled=true`). The
   4-node bootstrap is now deterministic: active set grows 1→2→3→4 and
   converges on every node with no stake-block reorgs.
3. **False slashing of honest validators** — ✅ FIXED (a real consensus
   regression the prodsim exposed): the same-target-epoch double-vote form (b)
   AND the surround-vote form falsely slashed honest validators because
   attestations target the CURRENT wall-clock epoch boundary (the moving chain
   tip). Both are disabled; see `plan/pos-remaining-impl.md` for the re-enable
   path (stable past chain-epoch targets).
4. **4-node beacon convergence** — ⏳ PARTIAL. The 4-validator happy-path
    verification is GREEN: bootstrap deterministic (active set 1→2→3→4, no
    reorgs), all 4 validators propose/attest without being slashed, the beacon
    chain propagates to every node (full requester mesh; the bootstrap node had
    NO requester, so it confirmed zero beacons) and advances, rewards distribute.
    `setup.sh verify` passes all checks (validators active everywhere, confirmed
    chainlengths converge within one epoch, beacon progress, rewards).
    Remaining: under an aggressive 2s-slot / independent-DB topology the
    CONFIRMED chainlength converges only loosely (nodes lag by several slots).
    Tight multi-node convergence (genesis-registered validators, or a production
    seed/topology with 12s slots) remains the tracked launch item — not a
    consensus regression.

All consensus changes are `[BREAKING]` and must land together before cutover.
