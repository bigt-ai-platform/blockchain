# L0 consensus review — 2026-12-01

Second fresh review of L0 consensus after the 2026-11-29 / 2026-11-30
fixes and the gate removal. Findings are reported only where they are new or
where an earlier fix turned out incomplete.

## Decisions

| Decision | Answer |
|---|---|
| Rollout | **Fresh reset.** L0 and ORDER are re-cut from genesis; Phases 1–5 may change rules outright. No activation gate or legacy compatibility path is required. Every node must run the same image and start from the same genesis. |
| Inactivity leak (H3) | **Off.** The leak is weight-only — a leaked validator still withdraws its full bond — so it is disabled (`CasperService.INACTIVITY_LEAK_ENABLED = false`) until it reduces the bonded value itself (value-real leak). The leak test classes are `@Disabled` with this reason. |
| H10 / H11 / K9 (Phase 5) | Pending a separate design pass. H11 (real RANDAO) has its own design note; do not implement it here. |

## Status

Phase 0 (failing tests) has not started. Status below records the decision
work only; each C/H/M finding gets one commit with a red-before-green test and
its evidence recorded here.

| ID | Severity | Status |
|---|---|---|
| C1 burned-output respend | Critical | open — Phase 1 |
| C2 prewarm election cache | Critical | open — Phase 1 |
| H1 reward voter set anchored on parent | High | open — Phase 2 |
| H2 bond release as a chain fact | High | open — Phase 2 |
| H3 inactivity leak | High | **disabled** (decision above); value-real leak + prune/zero-weight/chain-finality fixes deferred to Phase 4 |
| H4 fail-closed checkpoint restore | High | open — Phase 3 |
| H5 peer anchor adoption | High | open — Phase 3 |
| H6 reorg unwind order | High | open — Phase 2 |
| H7 parked-source rule per-node flag | High | open — Phase 1 |
| H8 chain-lock ownership/watchdog | High | open — Phase 3 |
| H9 finality/reorg shared lock | High | open — Phase 3 |
| H10 bootstrap window opens on finality lag | High | design — Phase 5 |
| H11 grindable election seed | High | design — Phase 5 |
| H12 side-branch election weights | High | open — Phase 2 |
| M1 gossip-derived equivocation exclusion | Medium | open — Phase 2 |
| M2 slash refund vs seized amount | Medium | open — Phase 4 |
| M3 refund paid to front-run output 0 | Medium | open — Phase 4 |
| M4 admin stake endpoints | Medium | open — Phase 4 |
| M5 failed transition retry is not durable | Medium | open — Phase 4 |
| M6 empty accepted set stalls the beacon | Medium | open — Phase 3 |
| M7 fail-open spent/finality guards | Medium | open — Phase 1 |
| M8 slashing evidence seed fallback | Medium | open — Phase 2 |
| M9 genesis fallback ignores branch slash/exit | Medium | open — Phase 1 |
| Lower-priority list | Low | open — Phase 5 |

## H3 disable (this commit)

- `CasperService.INACTIVITY_LEAK_ENABLED = false`; `applyInactivityLeak` and
  `retryPendingInactivityLeaks` no-op while disabled, and
  `PosTransitionService` no longer schedules leak operations.
- `bug.md` keeps the value-real requirement as the gate for re-enabling.
- `LeakTopUpSlashTest`, `LeakTopUpSlashDbTest`, `LeakDeferralOrderTest`,
  `LeakFinalityDeterminismTest` are `@Disabled` with the decision reason; they
  are re-enabled with the value-real leak.

## Verification (this commit)

- `mvn -q -pl bigt-ai-servercore -am test` — leak tests disabled, suite green.
- Full `mvn -B verify` / layer0 set / staging drill are re-run after each
  phase; the 4–5 node Docker drill remains the staging gate.
