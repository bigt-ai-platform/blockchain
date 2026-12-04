# L0/ORDER consensus review — 2026-12-09 implementation pass

**Status: in progress. All `[rule]` items are PENDING USER APPROVAL.**

This pass follows four read-only reviews (finality, fork choice, block
validation, staking/slashing) that skipped the items marked fixed in the
2026-12-07/08 records, plus a direct re-read of C1, C2, C3, C5 and H2.

## Authorization and scope

The user directed implementation of the staged scope recommended in review:

- **In scope:** C1, C2, C3, C4, the election-changing H1 fallbacks, H3, H5, H6.
- **Deferred:** H7 (membership/attester derivation for unadopted branches) and
  H8 (RANDAO mandatory reveal) — H8 needs its own design document.
- **Not approved:** all Phase 2 items, including the L0 unconfirm
  `MissingDependencyException` change.
- **H6 policy:** reject re-staking a slashed or exited key. Generation-scoped
  records are a later rule change if key re-entry is required.

No deployment was performed. No image was built from this tree and no genesis
was changed. The coordinated image + fresh genesis remains the deployment
boundary. The 5-node and drill gates have **not** been run for this pass.

## Implemented

| ID | Class | Status | Test | Commit |
|---|---|---|---|---|
| **C5** | `[local]` | **Fixed.** The root-vs-list check now runs before the embedded-attestation memo lookup, so two SlotData values that share a message hash cannot share a cached positive for different lists. | `EmbeddedAttestationListCollisionTest` (seeds the cached positive; the pre-fix tree returns `true` for the mismatching list) | `814375f18` |
| **C1** | `[rule]` | **Fixed.** A `checkSolidity` exception on the gossip/sync/Kafka/batch (`allowUnsolid`) path is no longer swallowed and stored as `Success`. The failure propagates, so the block is retried/deferred instead of stored solid=2. Missing-state results are still returned as `SolidityState`, not thrown, so first-sync ordering is unchanged. | `BlockCheckExceptionIsNotSuccessTest` (forces the checker to throw; asserts the call fails and the block is never `put`/solid=2) | `12a0cbe0a` |
| **C2** | `[rule]` | **Fixed.** A bond spent in the withdrawable-but-not-yet-released gap is no longer counted as seized, and a real spender is never overwritten by the `ZERO_HASH` confiscation marker. Applies to both the bond-model and legacy paths, so a revert cannot re-open the confirmed spend. | `SpentBondNotConfiscatedDbTest` (real PostgreSQL: spend, slash, unconfirm; asserts zero seizure, no refund/reporter mint, and the spender survives) | `30c052813` |

Each new test fails on the pre-fix tree and passes after the fix. A
`newSolidityChecker()` seam was added to `BlockStoreService` to make the C1
failure injectable; it mirrors the existing seam in `ServiceBase`.

## Remaining, in the approved order

- **C6** `[local]` — proposer-side filter so newly activated validators and
  votes outside the inclusion window are not embedded into a beacon that
  validation then rejects.
- **C3** `[rule]` — a reverted STAKE leaves a released row behind with the old
  credentials, so a later STAKE with new credentials is rejected on only some
  nodes.
- **C4** `[rule]` — equivocation evidence is checked against the shared
  `validators_<E-2>` row instead of the block's branch snapshot.
- **H1** — read errors turned into verdicts; the RANDAO and validator-set
  fallbacks are `[rule]`, the rest `[local]`.
- **H2** `[local]` — leak apply/revert swallow every exception; rethrow and keep
  `pending_` only for the deliberate not-derivable deferral.
- **H3** `[rule]` — leaked genesis-seed weight is not subtracted in the
  chain-derived views.
- **H4** `[local]` — burn-visibility walks back to genesis per burned bond.
- **H5** `[rule]` — per-epoch churn cap bypass through deferral; count applied
  transitions from the chain.
- **H6** `[rule]` — reject re-staking a slashed or exited key.

Deferred: **H7**, **H8**. Phase 2 remains unapproved.

Each remaining ID needs its own failing-first test, and the `[rule]` items need
the real-PostgreSQL two-store determinism check before the image/genesis gate.

## Verification

Run in this tree:

- `mvn -o -pl bigt-ai-servercore test` — **pass: 648 tests, 0 failures,
  0 errors, 0 skipped** (645 baseline + the three new tests, including the
  real-PostgreSQL `SpentBondNotConfiscatedDbTest`).
- `mvn -q -o -DskipTests package` — **pass** (exit 0).
- `helper/check-layer-deps.sh` — **pass** (`layer-dependency guard: OK`).

Not run for this pass: `mvn -B verify`, `LateInclusionFinalityIT`,
`SyncForkTest`, the 5-node `run-tests.sh`, the fault/seed-outage/leak drills,
or a real-PostgreSQL two-store determinism test for the new items. Those remain
release gates, not evidence of completion.

## Approval record

- **Scope authorized:** the user directed the staged scope above in the
  2026-12-09 session.
- **`[rule]` deployment:** **PENDING.** The coordinated image and fresh
  L0/ORDER genesis are still required; no mixed mesh.
- **2026-12-08 record:** corrected to a single **PENDING USER APPROVAL** status.
  Its earlier "APPROVED (user standing authorization)" paragraph contradicted
  its own item list and is not supported by the repository.
