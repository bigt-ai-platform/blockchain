# Consensus state snapshots, history compaction and prod-reset integration

**Status: plan only. No code, no running-chain change.**
Date: 2026-12-23. Revised: 2026-12-27 (second review pass), 2026-12-28 (third and fourth review passes).
Review baseline: `plan/consensus-state-snapshot-history-compaction-review.md` inspected
`3dfe81826` (2026-12-23). This revision was fact-checked against
`bfa404d11` (2026-12-27) and re-checked in the tree at plan revision commit
`8ee328db3` (2026-12-28), and re-checked in the tree at the fourth-pass
commit (2026-12-28); the evidence is in
`plan/verification/2026-12-27-plan-review/README.md` and
`plan/verification/2026-12-27-plan-review/latest-review-findings.md`.
Related: `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`,
`plan/fresh-reset-l0-order.md`, `plan/branch-derived-state-design-2026-12-13.md`,
`plan/consensus-state-snapshot-history-compaction-review.md`,
`plan/consensus-era-rebase.md` (Option B, deferred), `AGENTS.md`.

## Normative decisions (binding)

These IDs are referenced by the later sections. Where prose and this table
could conflict, this table wins. Each rule has exactly one statement here.

| ID | Decision |
|---|---|
| R1 | **A-local classification.** `A-local-pre` covers only changes with no wire or consensus-verdict change (P2P real-floor advertisement, finality-bounded cleanup, retention/measurement, operational metadata). Replacing `AncestryFold.MAX_CONFIRMED_BLOCKS` with a compact confirmed-set floor changes a path used by beacon validation and `AncestryCheckpointIndex` writes, so it is a **consensus-read change** and belongs with A-sync behind the same explicit-approval + fresh-genesis gate. It is not in `A-local-pre`. |
| R2 | **Trust anchor is mandatory always.** Snapshot sync imports only after verifying a pinned `TrustAnchor` supplied by config/genesis or an independent trusted source. The anchor is never derived from the snapshot or its peers, and the requirement is never relaxed for fresh snapshots. Missing, malformed, mismatched or stale anchor refuses snapshot sync and falls back to full sync. |
| R3 | **Anchor validity, freshness and scope.** The anchor is **operator-trusted as finalized** (it carries no verifiable finality certificate in Phase 3c; a fresh node has no chain to check it against). A fresh node MUST recompute `validatorSetRoot` from the pinned `validatorSet` entries using the canonical validator-set encoding (§4.1) and require equality with the anchor field and, for `C == A`, `modules["validator"].root`; the validator set must be sorted by raw pubkey bytes, have no duplicates, and contain at most `MAX_ACTIVE_VALIDATORS` (1024) entries. Valid iff `version`, `schemaVersion`, `ruleVersion`, `chainId`, `eraId`, `genesisHash`, `parametersDigest` match; the snapshot checkpoint is exactly the anchor checkpoint (`C == A`: equal `checkpointHash`, `checkpointChainlength`, `checkpointSlot`, `checkpointEpoch`, `validatorSetRoot`); and `0 <= currentSlot - anchor.checkpointSlot <= WITHDRAWAL_DELAY_SLOTS` (8192 slots, `StakeService.java:69`, equal to `WITHDRAWAL_DELAY_SLOTS / slotsPerEpoch` = **1024 epochs** at 8 slots/epoch, `MainNetParams.java:67`). **`C > A` and `C < A` are refused.** Phase 3c accepts only `C == A`; a `C > A` path requires a separately specified, versioned `AnchorChain` message and verification algorithm with test vectors and negative tests (not prose) and is not part of Phase 3c. A missing, stale, malformed or mismatched anchor refuses snapshot sync and falls back to full sync. |
| R4 | **Checkpoint selector.** At an epoch-boundary beacon `B` (`SlotService.isEpochStartBeacon`, `SlotService.java:679`) with chain epoch `e = chainlength / slotsPerEpoch`, the committed checkpoint `C` is the latest finalized checkpoint **strictly below `e`** (`C.epoch < e`) on `B`'s own reward ancestry. Compute it with `CasperService.finalityOnAncestry(B.hash, chainlength, store, slotsPerEpoch, e - 1)` (or a new `finalizedAnchorOnAncestryBelow(..., maxExclusiveEpoch = e)` helper that re-checks `anchor.epoch < e` and derives the boundary with `epochBoundaryHash`), never with the bare `finalizedAnchorOnAncestry` helper's `tipChainlength / slotsPerEpoch` epoch: that helper can return an anchor at epoch `e` when `chainlength % slotsPerEpoch != 0`, and `finalityOnAncestry` caps at `min(e, (chainlength - 1) / slotsPerEpoch)`. `checkpointSlot` MUST come from a retained source, never from a prunable block body: a new deterministic `blocks.slot` header column populated at admission from the signed SlotData (`SlotDataCodec` is not called on a prunable body; `slotOf` returns `-1` when the body is blanked) or, for the snapshot floor, the verified floor metadata recorded at import. Missing/unreadable retained slot or floor metadata is **defer** (`TransientCheckException`), never a committed `-1`. Never read the node-local checkpoint map (`getLastFinalizedCheckpoint()`, `CasperService.java:1158`). Before the first finalized epoch the commitment is `ZERO_HASH`. During a finality stall the selector repeats the same `C` and commitment. Incomplete/unreadable ancestry defers the read. Tests cover a non-multiple `chainlength` and a pruned-body selector. |
| R5 | **Invalid vs defer.** Wrong commitment, wrong `stateRoot`, wrong `checkpointHash`, missing or invalid QC, validator set mismatch, wrong chain/era/genesis/parameters, unknown schema/rule version or `snapshotRuleVersion` is **Invalid or refused with no writes**. Missing or unreadable local state (store error, missing parent header, incomplete ancestry, missing retained checkpoint slot/floor metadata) is **defer/retry**. A wrong root is never deferred. |
| R6 | **Coverage rule.** Every table created by a store and every `pos_state` service is classified exactly once in Appendix A as **Include**, **Derived-recompute**, **Node-local**, or **Drop**. `ancckpt` is Derived-recompute (best-effort cache, debug-skipped at `AncestryCheckpointIndex.java:253-256`, cleared on unwind). Because `AncestryFold.walkFacts` and `finalityOnAncestry` terminate only at an `ancckpt` fold or genesis (`AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288`), a snapshot import MUST seed a verified floor terminator at `C` (a deterministic `fold_<C>`/floor marker derived from the imported signed lookback state) so readers terminate at `C` without pre-floor bodies or `brfact` rows; readers also accept a verified snapshot floor `C` as a terminator. `brfact` and `spend_index` are Include. `settings` is Node-local metadata and is validated separately against `schemaVersion`. Any unknown table, service, column or schema version fails closed. Every Include table/service also has exactly one root filter/window per R15 and Appendix A.4. |
| R7 | **Cleanup and retention rule.** Every delete or prune path in `BlockStoreService`, `DatabaseFullBlockStore`, `BlockPruneService`, `SlotService` and `CasperService` is bounded by the finalized checkpoint (using the R15 deterministic window) or listed as an explicit exception in Appendix B. Deletion uses the same position predicate as the root filter; nodes that lag cleanup keep extra rows that the root computation filters out. No wall-clock deletion of Include rows (including the `attestation` prune, which currently uses `getCurrentSlot()`). The prune floor is persisted no later than the deletions it advertises. `p2p.prunedBelow` is derived dynamically from the persisted floor, not from a static env value. |
| R8 | **Option B is deferred and out of scope of this plan.** Option B (consensus era rebase) is kept as a separate design only in `plan/consensus-era-rebase.md`, with explicit entry criteria (A proven, a need beyond history size, separate approved design, explicit operator approval and fresh genesis). No B work starts from this plan. |
| R9 | **Kafka retention and replay.** The deployed default is **3 days**: `KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS:-259200000}"` (`helper/prod/kafka/prod-kafka.sh:95-97`, applied at `:519` and `:528-532`; `helper/prod/prod.md:155,613,993`). Helper comments still claiming a negative retention or unbounded retention (`helper/prod/l0-reset.md:52`, `helper/prod/prod-order.sh:414,2577,2588`, `helper/prod/prod-social.sh:1535`) are stale documentation, not the deployed configuration. Kafka is a bounded transport, not the archive. DB floor and consumer-group offsets must be aligned, and pre-floor replay is impossible or explicitly suppressed. |
| R10 | **Preflight after pruning.** `ConsensusHistoryPreflight` audits retained bodies only; it skips blanked bodies (`ConsensusHistoryPreflight.java:51-54,75-76`). A pruned or snapshot-synced node must either present an archive preflight artifact covering blocks below its floor or record an explicit operator-approved downgrade with a prominent startup warning and metric. Silence is not allowed. |
| R11 | **State at checkpoint C.** Every committed root describes state at the selected finalized checkpoint `C`, not at the confirmed tip. The mechanism is chosen in Phase 0 (incremental authenticated state tree preferred, or checkpoint-scoped copy with bounded undo). A root must not depend on the tip, node-local columns, or cleanup progress. |
| R12 | **Boundary beacon commitment and wire version.** `SlotData` gains a 32-byte `snapshotCommitment` field (ZERO on non-boundary beacons). `SlotDataCodec` moves from `SlotData2` v5 (`SlotDataCodec.java:21`) to v6; the v5 decoder is removed (no legacy path). Required touchpoints: `SlotData.getMessageHash()` (`SlotData.java:38`) serializes it after `attestationRoot`; `SlotData.copyWithoutProposerSignature()` (`:101-115`) copies it; `SlotDataCodec.encodeCompact` writes and `decodeCompact` reads it after `attestationRoot` and before the `attestationRoots` count; structural readers `proposerReveal` (`SlotDataCodec.java:81`) and `slotOf` (`:151`) parse and skip it; `canonicalizeWithZeroProposerSignature` (`:237`) copies it into both canonical and zeroed outputs. `BeaconCommitment.slotDataTxHash` (`BeaconCommitment.java:182-184`) hashes `SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature())`, so the field enters beacon signing via the codec plus the copy method, **not via `getMessageHash()`** (BeaconCommitment does not use `getMessageHash()`). A new `snapshotRuleVersion` parameter enters the `rule-activation-and-block-rules` group so `NetworkParameters.consensusDigest()` (`NetworkParameters.java:1355`) and the P2P handshake digest change. This requires a fresh genesis and one coordinated image. |
| R13 | **Snapshot artifact identity.** `snapshotBodyHash = SHA256("BIGT-FSS-BODY-V1" \|\| canonical(body without QC))`. `snapshotCommitment = SHA256("BIGT-FSS-COMMIT-V1" \|\| snapshotBodyHash)` is the 32-byte value carried in boundary-beacon `SlotData` and signed by snapshot votes (R14). `snapshotId = SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)` is computed from deterministic body fields only and **never includes the QC**, so different valid signer subsets produce the same id. The signed body has **no `prevCheckpoint`/lineage field**: a predecessor is not a deterministic function of `C` (finality stalls repeat `C`, and historical snapshot bodies are pruned), so lineage is out of scope for `C == A` and belongs to any future `AnchorChain` protocol. `validatorSetRoot = modules["validator"].root` and `lookbackRoot = modules["lookback"].root`: both are ordinary entries of the `modules` map and are covered by `stateRoot`; there are no separate top-level body fields. This is not circular because `stateRoot` is over state roots, not over the body hash. |
| R14 | **Snapshot QC signing duty.** The snapshot QC is a set of new ML-DSA-87 snapshot votes, not existing beacon attestations. The signed message is `snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" \|\| snapshotCommitment)`. Duty: a validator in the active set at `C` validates `selectSnapshotCheckpoint`, the state root and the resulting commitment; if it matches the boundary beacon's `snapshotCommitment`, it signs `snapshotVoteDigest`. Signing is off-consensus: it must never block proposal, attestation, confirmation or finality, and a validator signs at most one digest per checkpoint. Verification uses the anchor's pinned validator set for `C == A`, strict supermajority `signedWeight * 3 > totalWeight * 2`, canonical signer ordering (validator index `i` in raw-pubkey order; bitmap bit `i` is LSB-first within byte `i/8`; signatures listed in ascending validator index with the k-th signature belonging to the k-th set bit), and the size cap. Missing/invalid QC is refused; unreadable local state defers (R5). No new block vote type. |
| R15 | **Deterministic root window and cleanup boundary.** At checkpoint `C`, every Include table/service is either full-state (all rows) or windowed with a deterministic predicate `windowStart(C)` derived only from `C.checkpointChainlength`, `C.checkpointEpoch`, `C.checkpointSlot` and fixed protocol constants (never wall clock, node config or local cleanup progress). Constants: `W_confirmed = FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN` (= 4688 chainlengths at 8 slots), `W_epoch = ATTESTATION_LOOKBACK_EPOCHS + BOOTSTRAP_FINALITY_LAG_EPOCHS + 1` (= 15), `W_slot = W_epoch * slotsPerEpoch` (= 120 at 8 slots). Appendix A.4 lists the windowed set and each row's position function: `outputs` (unspent always; spent rows with spender chainlength >= `C.checkpointChainlength - W_confirmed`), `spend_index`, spent `orders`, `posvalidators`, `pos`, `slotmap`, `attestation` (slot >= `C.checkpointSlot - W_slot`), epoch-keyed `casper`/`withdraw`/`leak` (chain or wall-clock epoch >= the C-derived epoch minus `W_epoch`), and the explicit `pruneLeakKeys` retain rules. The root at `C` includes exactly the rows satisfying the predicate; computation filters rows even if local cleanup has not deleted them yet. Cleanup deletes only rows with position < the same boundary for the finalized `C`; snapshot import carries only the filtered rows. A node at a different cleanup stage or a fresh snapshot node therefore computes the same root. |

## 1. Problem

Today's `helper/prod/prod-order-reset.sh` / `prod-order.sh reset` is an
**out-of-band operator reset**, not a consensus rule:

1. node 0 exports a snapshot (BIG ledger, token metadata, token UTXOs,
   multisign rows, peg-in skip list) into `order-reset-snapshots/`;
2. the operator stops containers, drops the L1 database and purges Kafka
   topics;
3. a fresh genesis is built from the exported CSV/skip list;
4. `OrderTokenCarryoverTool` re-creates every token on the fresh chain using
   issuer and domain-authority private keys, and validators are re-staked;
5. the operator proves the new UTXO multiset matches the old one.

Consequences:

- Every node has to trust the operator-provided snapshot and the issuer keys;
- the old blocks, transaction history, orders, predictions, stake records,
  contract/EVM state, stablecoin policies and security actions are lost (only
  BIG and non-BIG token outputs are carried; `reset-order.md` states the
  limits);
- the chain identity (genesis hash) changes, so every node must be cut over
  together and every external reference to old block/tx hashes is affected.

The earlier revision overstated this by saying `DROP DATABASE` was the sole mechanism to stop growth.
That is stale. The tree already has `fullpruned` mode, `BlockPruneService`
(`bigt-ai-servercore/src/main/java/net/bigtai/server/service/schedule/BlockPruneService.java`)
and `prunedHistoryUTXO`/`prunedClosedOrders` (`DatabaseFullBlockStore.java:1644,1694`).
What is missing is bounded scope and a verifiable floor: `pruneBlockBytes`
blanks only confirmed `TRANSFER` and `BEACON` bodies (`DatabaseFullBlockStore.java:1663-1675`),
cleanup is not tied to finality (`BlockStoreService.java:4467-4479`), there
is no compact floor or snapshot sync, and P2P advertises a static
`p2p.prunedBelow=0` (`P2PRelayService.java:91-92`). Startup also re-parses
every stored body in `ConsensusHistoryPreflight` (`ConsensusHistoryPreflight.java:59,70`).

The goal is to make history reduction a **consensus-verifiable operation**
instead of an operator convention, and to determine whether the reset itself
can become a protocol feature (deferred to `plan/consensus-era-rebase.md`).

## 2. Feasibility verdict

Yes, in distinct layers. They must not be conflated:

| Layer | What it does | Genesis/chain identity | Needs fresh genesis? |
|---|---|---|---|
| **A-local-pre. Operational and measurement fixes** | Real P2P floor advertisement, finality-bounded `cleanUpDo`, preflight policy, retention and baseline measurements. No wire or consensus-verdict change. | Unchanged | **No** (but any L0 deployment change still requires operator confirmation per `AGENTS.md`) |
| **A-local-consensus. Compact floor and deeper pruning** | Replace `AncestryFold.MAX_CONFIRMED_BLOCKS` with a compact active-set/lifecycle floor, make every reader floor-aware, prune bodies below the floor | Unchanged | **Yes** (consensus-read change; explicit approval; see R1) |
| **A-sync. Finalized state snapshot + root/QC + snapshot sync** | Every finalized checkpoint commits a deterministic state root; a fresh node imports a verified snapshot and tails forward; old bodies are pruned | Unchanged chain, new consensus field/QC and wire format | **Yes**, the commitment/wire change is from genesis (R12) |
| **B. Consensus era rebase** | A certified snapshot becomes the base of a new era/genesis | Changes (era id / parent-era hash / new genesis) | Deferred: `plan/consensus-era-rebase.md` (R8) |

**Direction:** build A first. Option A reduces storage without changing chain
identity and is the trust primitive any later era rule needs. The compact
floor half of A-local is a consensus-read change (R1), so it is reviewed,
tested and approved together with A-sync rather than slipped in as a
"local-only" change. Option B is **deferred** (R8). The earlier revision
made A+B the working target without disposing of the review recommendation
to drop B until a need beyond history size appears. This revision records
that disposition: the reviewer's recommendation is accepted for the scope of
this plan, and the B design is retained only as a linked separate document
with entry criteria.

**Hard constraint from `AGENTS.md`:** anything that changes L0 consensus,
storage, block acceptance, startup or deployment is high risk and requires
explicit confirmation and (for an existing chain) a new genesis. Nothing in
this plan may be enabled on a running L0 chain without that approval. The
plan marks every consensus-affecting step as "explicit approval / fresh
genesis".

## 3. What already exists, what is missing, and urgent pre-work

Existing building blocks (line numbers at `bfa404d11`):

- `fullpruned` mode, `BlockPruneService` and `PostgreSQLFullBlockStore`
  block-byte blanking. `pruneBlockBytes` currently blanks only confirmed
  `TRANSFER` and `BEACON` bodies (`DatabaseFullBlockStore.java:1663-1675`),
  so token, order, contract and other module bodies stay and an ORDER chain
  may shrink little. The keep window is enforced at startup
  (`ServerConfiguration.java:275` default `pruneKeepChainLength = 8192`;
  `BlockPruneService.java:48-49,67-77`: `FINALITY_WALK_STEPS (4096) +
  ATTESTATION_LOOKBACK_EPOCHS (10) * slotsPerEpoch + PRUNE_KEEP_MARGIN (512)`;
  with production 8 slots per epoch (`MainNetParams.java:67`) this is
  **4688** chain lengths). It guards pending leak boundaries and persists a
  monotonic floor in `pos_state` `prune/blocks` (`BlockPruneService.java:34-35,188-191`).
  `pruneStep` updates block bytes (`:145`) and persists the floor in a
  separate statement (`:146`), so crash/concurrency ordering must be fixed
  (R7, Appendix B);
- `AncestryCheckpointIndex`, `BranchFacts` and `AncestryFold` (bounded
  ancestry reads, checkpoint folds, branch-derived validator/slash/exit/leak
  state). `AncestryCheckpointIndex` service is `ancckpt`
  (`AncestryCheckpointIndex.java:38`), stride `CHECKPOINT_STRIDE = 1024`
  (`:44`), snapshots written at `:239` and failures logged at debug and
  swallowed (`:253-256`). `BranchFacts` service is `brfact` (`BranchFacts.java:41`).
  `AncestryFold` has `MAX_ANCESTRY_WALK = 4096` (`:52`) and
  `MAX_CONFIRMED_BLOCKS = 200_000` (`:61`), checked at `:385,:408,:520`);
  `walkFacts` and `finalityOnAncestry` terminate only at an `ancckpt` fold
  (`AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288`), so a
  snapshot-synced node must seed a verified floor terminator at `C` (R6, §5.2);
- per-epoch election validator snapshots (`SlotService` `posvalidators`),
  finality from embedded attestations, branch facts;
- `BlockStoreService` / `ServiceVerifyReward` confirmation and unwind paths
  with transactional batch writes;
- operational reset scripts and snapshot file formats;
- `ConsensusHistoryPreflight` re-parses every stored block body at startup
  (`ConsensusHistoryPreflight.java:59,70`) and skips blanked bodies
  (`:51-54,75-76`), so pruning weakens its audit guarantee (R10);
- `SlotService.prunePosState` (`SlotService.java:2287-2324`) already prunes
  `posvalidators`, `pos`, `slotmap`, `chainlen`, `casper`, `withdraw`, `leak`
  and persisted `attestation` keys using chain/wall floors.

Urgent issues that must not be deferred behind a new root (classification per
R1 and R7):

1. **`AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000` is cumulative from
   genesis** (`AncestryFold.java:61,385,408,520`). Each checkpoint fold
   carries its whole confirmed prefix (`mergePrefix` at `:564`), so the cap
   eventually throws `TransientCheckException` for validation and silently
   stops `AncestryCheckpointIndex` snapshot writes (`:253-256`). The compact
   floor must replace the full confirmed list with active set plus lifecycle
   state. Per R1 this is a **consensus-read change**: explicit approval and a
   fresh-genesis gate, not `A-local-pre`.
2. **`BlockStoreService.cleanUpDo` is not finality-bounded.** `cleanUp`
   passes `cacheBlockService.getMaxConfirmedReward(store)` to `cleanUpDo`
   (`BlockStoreService.java:4462-4468`); that value is the confirmed tip, which
   the same class also calls `confirmedTip` (`:2523`). `cleanUpDo` calls
   `prunedClosedOrders(rewardblock.getTimeSeconds())` (`:4471`) using the
   confirmed tip block's **block time** (not wall-clock time) and
   `prunedHistoryUTXO(rewardblock.getLastMiningRewardBlock() - 500)`
   (`:4474-4476`) using the confirmed tip reward block's
   `lastMiningRewardBlock - 500`. Both bounds are **confirmed-tip-relative**,
   not finalized-checkpoint-relative (the earlier wording that called the
   argument wall-time or denied the confirmed-tip reference was wrong and is
   corrected here). If finality stalls longer than the gap, the state at a
   finalized checkpoint cannot be rebuilt by undoing blocks. `prunedPriceTicker` exists
   (`DatabaseFullBlockStore.java:1722`) but its call is commented out
   (`BlockStoreService.java:4477-4478`). Every path is mapped in Appendix B
   and bounded by the finalized checkpoint.
3. **`p2p.prunedBelow:0` is a static env value (default 0)**
   (`P2PRelayService.java:91-92`), while the HTTP path reports the real floor
   from `BlockPruneService.prunedChainLength` (`BlockService.java:570`). The
   P2P service bits and `prunedBelow` are captured at P2P node construction
   (`P2PRelayService.java:169-170,178`), so replacing the env default is not
   enough: the node must re-advertise or reconnect when the floor advances.
4. **Preflight interaction.** `ConsensusHistoryPreflight` skips pruned
   bodies, so pruning silently weakens the startup audit. Define the archive
   report or explicit downgrade policy (R10).
5. **Kafka retention facts.** Deployed default is 3 days
   (`KAFKA_RETENTION_MS=259200000`, `helper/prod/kafka/prod-kafka.sh:95-97,519,528-532`;
   `helper/prod/prod.md:155,613,993`). Some helper comments still claim a
   negative or unbounded retention (`helper/prod/l0-reset.md:52`,
   `helper/prod/prod-order.sh:414,2577,2588`, `helper/prod/prod-social.sh:1535`).
   Those are documentation bugs. The design issue is DB floor vs Kafka
   retention alignment, consumer-group offset bootstrap and pre-floor replay
   suppression (R9, §5.3).
6. **No baseline exists.** Measure table sizes, row counts, Kafka topic bytes
   and startup time before choosing retention numbers (§8 baseline).

Missing:

1. **A canonical state commitment and state at checkpoint C.** There is no
   state root over the UTXO set, stake/validator state, bridge/vault state,
   token registry or module state, and current tables hold the state at the
   confirmed tip, not a versioned state at an older finalized checkpoint
   (R11). The mechanism is chosen in Phase 0.
2. **A verifiable snapshot artifact and external bootstrap anchor.** The reset
   CSV/TSV files are operator data, not an attested Merkle/accumulator opening
   against a chain hash. A QC over a snapshot whose validator set comes from
   the same snapshot is circular, so snapshot sync requires an independent
   pinned `TrustAnchor` bundle; under R3 this plan accepts only `C == A` and
   refuses `C > A` until a separately specified `AnchorChain` protocol exists
   (R2, R3, §5.1).
3. **Snapshot bootstrap/sync.** A fresh node can only replay blocks from
   genesis; there is no way to import state at checkpoint C and continue from
   C+1, and Kafka must not replay pre-floor blocks into a pruned store.
4. **A compact local fold floor and lookback window.** Reading only a snapshot
   at C plus blocks after C is insufficient for
   `getActiveStakeDepositsOnAncestryAtPosition`, election snapshot lag,
   finality/justification lookback, bootstrap finality lag, leak windows,
   withdrawal/churn queues, `txreward` and confirmation ledgers below C. The
   floor must carry the required epoch/checkpoint facts and confirmed anchors
   must read `stake_deposits` plus the confirmation ledgers (§4.4).
5. **A consensus era-transition rule.** No protocol concept of carrying state
   across a rebase. This is deferred to `plan/consensus-era-rebase.md` (R8).
6. **History-retention tooling and state-coverage rules.** Kafka is bounded
   at 3 days (R9), `pruneBlockBytes` covers only two body types, and the
   per-table classification lives in Appendix A (R6).
7. **A complete bridge/vault and `pos_state` inventory.** `vault` is required
   for peg-in replay protection and peg-out release (`PostgreSQLFullBlockStore.java:455-465`).
   Appendix A lists every table with its exact columns/types and every
   `pos_state` service with its key patterns and value encoding (`casper`,
   `randao`, `duty`, `attestation_guard_*` keys under `duty`, `stakeact`,
   `stakeconf`, `posexit`, `posslash`, `leak`, `ancckpt`, `brfact`, `genesis`,
   `bridge_confirm`, `valkey`, and related proofs). A snapshot that omits
   these can double-mint, lose a peg-out or make a restored validator sign
   without its guard.

## 4. Core primitive: Finalized State Snapshot (FSS)

One snapshot object is used by A (and later by B if it is ever reopened).
Field table and canonical encodings:

| Field | Type | Canonical encoding | In `snapshotBodyHash` | Notes |
|---|---|---|---|---|
| `version` | u16 big-endian | fixed 2 bytes | yes | FSS format version, 1 |
| `schemaVersion` | u32 big-endian | fixed 4 bytes | yes | store schema/codec version. Unknown version fails closed (R6) |
| `ruleVersion` | u32 big-endian | fixed 4 bytes | yes | must equal `snapshotRuleVersion` from chain params (R12) |
| `chainId` | UTF-8 string | u32 byte length + bytes | yes | must equal genesis/params chain id |
| `eraId` | u64 big-endian | fixed 8 bytes | yes | `0` in A |
| `parentEraHash` | 32 bytes | fixed | yes | `ZERO_HASH` in A |
| `genesisHash` | 32 bytes | fixed | yes | chain identity |
| `checkpointHash` | 32 bytes | fixed | yes | finalized beacon block hash of C, from `CasperService.ChainFinalityAnchor.blockHash` |
| `checkpointChainlength` | i64 big-endian | fixed 8 bytes | yes | reward chainlength of C |
| `checkpointSlot` | i64 big-endian | fixed 8 bytes | yes | slot of C's beacon (wall-clock slot domain) |
| `checkpointEpoch` | i64 big-endian | fixed 8 bytes | yes | chain epoch `chainlength / slotsPerEpoch` |
| `parametersDigest` | 32 bytes | fixed | yes | `NetworkParameters.consensusDigest()` (`NetworkParameters.java:1355`) |
| `stateRoot` | 32 bytes | fixed | yes | root over ordered `(moduleName, module.root)` entries (below) |
| `stateCoverageDigest` | 32 bytes | fixed | yes | `SHA256("BIGT-COVERAGE-V1" \|\| canonical(Appendix A class map + schemaVersion))` |
| `modules` | ordered map | u32 count + entries sorted by UTF-8 name: name (u32 len + bytes), `{version u32, root 32, chunkManifestRoot 32, leafCount u64}` | yes | deterministic order |
| `quorumCertificate` | variable | canonical snapshot QC (below) | **no** | snapshot votes sign `snapshotVoteDigest` over `snapshotCommitment` (R13/R14) |

`snapshotBodyHash`, `snapshotCommitment` and `snapshotId` are defined in R13;
the QC signs `snapshotVoteDigest` (R14), and `snapshotId` is used for
artifact addressing. There is no `prevCheckpoint`/lineage body field (R13):
lineage is not a deterministic function of `C` and is deferred to any future
`AnchorChain` protocol. `stateRoot` is
`SHA256("BIGT-STATE-V1" || canonical(ordered (moduleName, module.root)))`
where the module order is UTF-8 byte order. `validatorSetRoot` and
`lookbackRoot` are **not separate body fields**: they are
`modules["validator"].root` and `modules["lookback"].root`, ordinary module
entries covered by `stateRoot`. This is the single canonical arrangement;
there is no duplicate top-level copy.

State namespaces included (classifications in Appendix A):

- **Core UTXO state:** all confirmed unspent outputs keyed by outpoint
  (tx hash + index), script, token id, amount, confirmation position. Spent
  outputs inside the R15 deterministic window must be provably absent from
  `outputs` and present in `spend_index` (no resurrection). Spent outputs older
  than the window are absent from both tables and their creation/spend is below
  the retained/finalized floor, so they cannot be resurrected. Include the
  confirmation ledger, `spend_index`, `txreward` and confirmation records
  needed at the floor, all filtered by the R15 window at `C`.
  Included `outputs` columns: `blockhash, hash, outputindex, coinvalue,
  scriptbytes, toaddress, addresstargetable, coinbase, tokenid, fromaddress,
  memo, minimumsign, time, spent, spenderblockhash, confirmed`. Excluded
  node-local columns: `spendpending, spendpendingtime` and the additive
  `spendpendingtxhash` (`PostgreSQLFullBlockStore.java:60-84`;
  `OrderPostgreSQLFullBlockStore.java:149-150`). Exact column/key rules for
  every table and service are in Appendix A.
- **Bridge/vault state:** `vault` rows (`chainId, utxoBlockHash, utxoIndex,
  pegInBlockHash, amount, tokenIdHex, ownerAddress, spent`), `anchor` rows,
  bridge lock/release records, `bridge_confirm` and cross-chain replay
  markers. Reconcile locks, vault records and L1 mints at the cut.
- **Token and stablecoin state:** `tokens` rows (metadata, creation identity,
  supply, stop/decimals/classification, domain authority), `multisign*`,
  `paymultisign*`, stablecoin policy rows and current policy state.
- **Stake/validator and consensus-safety state:** `stake_deposits`,
  `stake_bonds`, `stake_bond_burns`, active/slashed/exiting status,
  activation/withdrawable epochs, leaks, pending churn, `pos_state` services
  `casper`, `randao`, `duty` (including `attestation_guard_*` keys),
  `stakeact`, `stakeconf`, `pospreimg`, `posexit`, `exitnonce`, `posslash`,
  `posslash_ev`, `slashout`, `slashprogress`, `slash`, `genseed`,
  `withdraw`, `stake_bonds`, `postx`, `brfact`, `refout`, `consensusinvalid`,
  `fee`, `valkey`. A restored validator must not lose the guard that prevents
  conflicting signatures. `reject`, `ancckpt`, `chainlen`, `genesis` and
  `payoutscan` are not in the immutable root (Node-local or
  Derived-recompute; see Appendix A).
- **Lookback state:** the epoch/checkpoint window required by §12 (election
  snapshot lag, attestation/finality lookback, bootstrap finality lag, leak
  window, churn, withdrawal/challenge and confirmation ledgers). Carried in
  the `modules["lookback"].root` module (the `lookbackRoot` accessor) or
  retained as blocks below the cut. Includes `casper`, `posvalidators`,
  `slotmap`, `pos`, `attestation`, `leak`, `withdraw` rows inside the window
  (§4.4); `chainlen` is Derived-recompute.
- **Module state:** orders/matching (`orders`, `matching*`, `ordercancel`,
  `orderresult`, `ordersettle`; `matchingdaily`/`matchinglast`/`matchinglastday`
  are Derived-recompute), predictions (payout event history; the `payoutscan`
  cursor is Derived-recompute), contract/EVM
  (`contractevent`, `contracteventcancel`, `contractresult`, `evm_receipt`),
  security (`security_snapshot`, `security_entitlement`), DID/social
  (`social_groups`, `social_group_members`), payment (`paymultisign*`,
  `multisign*`, `userdata`, `outputsmulti`; `accountBalance` is
  Derived-recompute). Each module exports a versioned codec from its own
  store.

### 4.0 State at checkpoint C, not at the tip

The current store holds `outputs`, `pos_state`, `vault` and module tables at
the confirmed tip. `cleanUpDo` may already have deleted spent history below
the finalized checkpoint once the `A-local-pre` bound lands, and before that
it deletes by the confirmed tip's `lastMiningRewardBlock - 500`
(`BlockStoreService.java:4474-4476`).
A root computed from those tables would describe the tip, not checkpoint C,
and two nodes with different confirmation progress would disagree.

Decision criteria for the Phase 0 mechanism (open decision until approved):

- root at C is a pure function of the committed ancestry and the included
  state set, independent of the confirmed tip and of `cleanUpDo` progress;
  every Include row is filtered by the R15 deterministic window/filter at `C`
  (nodes that have not yet deleted old rows filter them out identically);
- bounded/incremental update in confirm/unconfirm paths, with measured cost
  targets (§8);
- all deletion paths are bounded by the finalized checkpoint before roots are
  trusted (R7, Appendix B);
- unknown schema, unknown column or extra column fails closed;
- unconfirm/reconfirm, restart and pruned-vs-unpruned replay all reproduce
  the same root.

Options:

- **Preferred:** an incrementally maintained authenticated state tree (or
  versioned per-beacon root/accumulator) updated in the confirm/unconfirm
  paths, with a per-checkpoint version keyed by `(checkpointHash,
  checkpointChainlength)`, so the root at a finalized checkpoint is available
  and derivable without copying tables.
- **Fallback:** a checkpoint-scoped state copy written at the finalized
  boundary, with undo/forward replay available until the copy is verified and
  pinned. It must not depend on node-local columns or on the current tip.

Explicitly excluded node-local/runtime fields and classes: `spendpending`,
`spendpendingtime`, `spendpendingtxhash`, wall-clock and surrogate columns
(`inserttime`, `chainlengthlastupdate`, `inserted`, `createdtime`, `id`
surrogates, md5/index helpers), mempool/batch queues (`batchblock`),
`chainblockqueue`, `lockobject`, `myserverblocks`, `transactionstatus`,
notification delivery and nonce tables (`notification_*`), access/runtime
tables (`access_grant`, `access_permission`), `actionadmission` (mempool
admission lease with wall-clock `owner`/`inserttime`), `settings`
schema-version rows, `pos_state` service `prune`, and unordered/order-by-map
artifacts (`matchingdaily`/`matchinglast`/`matchinglastday` analytics are
recomputed, see Appendix A). `subtangle_permission` is chain-created
permission state and is Include. The canonical encoding lists every included
column and its type (Appendix A); unknown extra columns or schema versions
fail closed.

### 4.1 Commitment rule

**Checkpoint selector (R4).** Implement as a pure function of the boundary
beacon's confirmed ancestry:

```
selectSnapshotCheckpoint(B, ri, store, params):
  require B.blockType == BEACON
  slots = params.getSlotsPerEpoch()
  cl = ri.getChainlength()
  e = cl / slots
  if !SlotService.isEpochStartBeacon(B, ri, slots): return NONE   # SlotService.java:679
  if e < 1: return NONE                                           # epoch 0 is the shared floor
  # strictly below e: pass e-1, because finalityOnAncestry caps at
  # min(chainEpoch, (cl - 1) / slots), which can equal e when cl % slots != 0
  fin = CasperService.finalityOnAncestry(B.hash, cl, store, slots, e - 1)
  if !fin.complete: throw TransientCheckException                  # missing state defers
  if fin.highestFinalizedEpoch < 1: return NONE                    # before first finality
  # new helper: finalizedAnchorOnAncestryBelow(B.hash, cl, store, slots, e)
  # derives epochBoundaryHash(fin.highestFinalizedEpoch) and rejects anchor.epoch >= e
  anchor = CasperService.finalizedAnchorOnAncestryBelow(B.hash, cl, store, slots, e)
  if anchor == null: return NONE
  require anchor.epoch < e                                        # defensive invariant
  # retainedSlot reads blocks.slot (new deterministic header column) or the
  # verified snapshot floor metadata; it NEVER calls SlotDataCodec.slotOf on a
  # prunable body, which returns -1 after pruneBlockBytes blanks the body
  slot = retainedSlot(anchor.blockHash)
  if slot < 0: throw TransientCheckException                     # missing state defers
  return C = {checkpointHash=anchor.blockHash,
              checkpointChainlength=anchor.chainlength,
              checkpointEpoch=anchor.epoch,
              checkpointSlot=slot}
```

Rules:

- Non-epoch-start beacons carry `snapshotCommitment = ZERO_HASH` (R12). A
  non-zero value there is Invalid.
- `checkpointSlot` is sourced from the retained `blocks.slot` header column
  (populated at admission from the signed SlotData before any body blanking;
  additive schema column) or from the verified snapshot floor metadata after
  import (`(checkpointHash, checkpointChainlength, checkpointSlot,
  checkpointEpoch, stateRoot, snapshotId, coverageDigest)`). `SlotDataCodec.slotOf`
  is not an acceptable source for the selector: it parses the block body and
  returns `-1` when `pruneBlockBytes` blanked it (`SlotDataCodec.java:135-159`;
  `DatabaseFullBlockStore.java:1663-1671`). A missing/unreadable retained slot
  or floor metadata is **defer** (`TransientCheckException`), never a committed
  `-1`.
- Before the first finalized epoch `selectSnapshotCheckpoint` returns NONE and
  the commitment is `ZERO_HASH`. Validation expects `ZERO_HASH`.
- During a finality stall the selector returns the same finalized checkpoint
  `C` and the same commitment; it never falls back to the node-local
  checkpoint map (`getLastFinalizedCheckpoint()`, `CasperService.java:1158`).
- `anchor.epoch < e` is mandatory. The bare `finalizedAnchorOnAncestry`
  helper (`CasperService.java:3190`) passes `tipChainlength / slots` to
  `finalityOnAncestry`, whose cap `(chainlength - 1) / slots`
  (`:3246-3250`) can equal `e` when `chainlength % slotsPerEpoch != 0`; the
  selector must not use it without the strict bound. Test both a multiple and
  a non-multiple `chainlength`.
- Incomplete or unreadable ancestry throws `TransientCheckException` (defer),
  not a guessed root (R5).
- The boundary beacon maps to snapshot checkpoint `C` by exact equality of
  `(checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch)`.
  A snapshot with any other checkpoint fields is not the commitment certified
  by that beacon.
- The commitment hash is `snapshotCommitment = SHA256("BIGT-FSS-COMMIT-V1" ||
  snapshotBodyHash)` (R13). `snapshotBodyHash` already commits every body
  field: checkpoint fields, `stateRoot`, `stateCoverageDigest`, `modules`,
  `validatorSetRoot`/`lookbackRoot` as module roots, `snapshotRuleVersion`,
  chain/era/genesis/parameters. There is no separate per-field formula to
  drift from the body.

**Wire shape (R12).**

- Add `Sha256Hash snapshotCommitment` to `SlotData` adjacent to
  `dagStateRoot` (`SlotData.java:14`). It is distinct from `dagStateRoot`
  (the fork-choice GHOST root captured at proposal time) and from the existing
  `attestationRoot`.
- `SlotData.getMessageHash()` (`SlotData.java:38-61`) serializes the 32-byte
  commitment immediately after `attestationRoot` and before `proposerReveal`.
  `SlotData.copyWithoutProposerSignature()` (`SlotData.java:101-115`) must
  copy it: `BeaconCommitment.slotDataTxHash` (`BeaconCommitment.java:182-184`)
  computes `SlotDataCodec.toTransaction(params,
  sd.copyWithoutProposerSignature()).getHash()`, so omitting the copy drops
  the field from the beacon signature. `BeaconCommitment` does not use
  `getMessageHash()`.
  `SlotDataCodec.encodeCompact` writes and `decodeCompact` reads it after
  `attestationRoot` and before the `attestationRoots` count. The structural
  readers without pubkey lookup must parse and skip it: `proposerReveal`
  (`SlotDataCodec.java:81-126`, `:90-96` is the hash section) and `slotOf`
  (`:151-159`, which delegates to `proposerReveal`). The canonicalizer
  `canonicalizeWithZeroProposerSignature` (`:237-304`, hash copies around
  `:256-258`) must copy it into both canonical and zeroed outputs. Missing any
  of these misaligns the compact frame or changes the beacon commitment.
  `BeaconCommitment` signs the whole beacon including the SlotData
  transaction, so existing attestations over beacon hashes certify the
  boundary beacon and its `snapshotCommitment` once the beacon is finalized.
  They do **not** produce the FSS snapshot QC (R14): that QC is a separate set
  of snapshot votes over `snapshotCommitment`.
- `SlotDataCodec` bumps `VERSION` from 5 to 6 (`SlotDataCodec.java:21`). Both
  `encodeCompact` (`:339`) and `decodeCompact`/structural readers (`:87,:155,:247,:388`)
  accept only version 6. **The v5 decoder is removed; there is no legacy
  path** (fresh genesis, one coordinated image). `CLASS_COMPACT` remains the
  same data class name for wire tag stability.
- Add `snapshotRuleVersion` (constant 2) to the
  `rule-activation-and-block-rules(...)` group in
  `NetworkParameters.consensusParameterGroupDigests()` (`NetworkParameters.java:1322-1353`)
  so `consensusDigest()` (`:1355`) and the P2P handshake change. There is no
  activation height or toggle: the rule applies from genesis.
- Validation hooks: `ServiceBaseCheck` (beacon/SlotData verification, including
  `verifyBeaconSlotData` and canonical-transaction checks at
  `ServiceBaseCheck.java:348,1656-1690`) and `ServiceVerifyReward` validate
  the field and the selector result.

**Snapshot QC format, signing duty and size budget (R14).**

The snapshot QC is not a beacon attestation certificate and is not produced by
existing attestation signatures. Each validator in the active set at `C`
validates the selector/root/commitment and signs a dedicated snapshot vote
message with its ML-DSA-87 key:

```
snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" || snapshotCommitment)
```

- **Duty and liveness.** On confirming an epoch-boundary beacon `B` whose
  `slotData.snapshotCommitment` is non-zero, a validator in the active set at
  `C` independently runs `selectSnapshotCheckpoint`, verifies its local state
  root for `C`, and signs `snapshotVoteDigest` only if its computed commitment
  equals `B.slotData.snapshotCommitment`. Signing is asynchronous and
  off-consensus: failure or absence never blocks beacon proposal, attestation,
  confirmation or finality, and never affects a block-validity verdict. A
  validator signs at most one digest for a given checkpoint; a conflicting
  local digest is refused and logged. Votes for the same commitment are
  idempotent across finality stalls.
- **Vote record and collection.** A vote is:

```
SnapshotVote {
  version              u16            # 1
  snapshotCommitment   32 bytes
  checkpointHash       32 bytes
  checkpointChainlength i64
  checkpointEpoch      i64
  validatorPubkey      u32 length + 2592 bytes  # PQConstants.java:34
  signature            4627 bytes     # ML-DSA-87 over snapshotVoteDigest, PQConstants.java:48
}
```

  Votes are collected off-chain (gossip/peer request) and deduplicated by
  validator pubkey. Two distinct commitments for the same checkpoint from the
  same validator are rejected as conflicting evidence and logged. The
  collector sorts accepted votes by canonical validator pubkey order and
  builds the QC bitmap; the QC never includes a vote whose checkpoint fields
  differ from the snapshot body.
- **Validation.** Verify every signature over `snapshotVoteDigest` against the
  canonical active validator set at `C` (for `C == A`, the anchor's pinned
  set), check `validatorSetRoot`, canonical ordering, bitmap bounds,
  `signatureCount == popcount(signerBitmap)`, and the strict supermajority
  threshold below. Missing local key or unreadable store is defer/retry;
  wrong commitment/root/signature/bitmap/threshold is Invalid/refused.

Canonical QC encoding:

```
SnapshotQC {
  version            u16            # 1
  snapshotCommitment 32 bytes       # = SHA256("BIGT-FSS-COMMIT-V1" || snapshotBodyHash)
  checkpointHash     32 bytes
  checkpointChainlength i64
  checkpointEpoch     i64
  validatorSetRoot   32 bytes       # must equal modules["validator"].root
  signatureCount     u32            # must equal popcount(signerBitmap)
  signerBitmap       bytes          # ceil(N/8), bit i = validator i signed
  signatures         count * 4627 bytes  # signatures over snapshotVoteDigest, PQConstants.java:48
}
```

**Canonical bitmap and signature order (R14).** Validator indices are assigned
by the active set at `C` sorted by raw pubkey bytes (`i = 0..N-1`), and
`validatorSetRoot` commits that exact order. `signerBitmap` is `ceil(N/8)`
bytes with **LSB-first bit numbering**: validator `i` is signed iff
`(signerBitmap[i / 8] >> (i % 8)) & 1 == 1`. All bits `>= N` in the final
byte MUST be 0. `signatures` contains exactly `popcount(signerBitmap)` entries
in ascending validator-index order: the `k`-th signature (0-based) belongs to
the `k`-th set bit of the bitmap. A decoder rejects a bitmap with set padding
bits, a `signatureCount` mismatch, duplicate/unsorted validator pubkeys, or a
re-encoding that is not byte-identical.

Verification recomputes `snapshotBodyHash` from the FSS body (QC excluded),
then `snapshotCommitment`, and requires equality with the QC field and
checkpoint fields; `snapshotId` is never part of the signed message (R13).
- Validator ordering is canonical: active validator set sorted by pubkey
  bytes. `validatorSetRoot` commits ordered entries `{pubkey (2592 bytes,
  PQConstants.java:34), effective weight (canonical big-endian big integer),
  activation index}`.
- `N <= StakeWeights.MAX_ACTIVE_VALIDATORS = 1024` (`StakeWeights.java:42`,
  active-set selection capped at `:113-114,130`). A set larger than 1024 or a
  QC with an unknown bit is Invalid/refused.
- Threshold: strict supermajority `signedWeight * 3 > totalActiveWeight * 2`,
  matching `CasperService.isSupermajority` (`CasperService.java:2992-3004`)
  and the ancestry finality check (`:3419-3460`).
- Exact byte bound:
  `qcBytes = 2 + 32 + 32 + 8 + 8 + 32 + 4 + ceil(N/8) + S * 4627`,
  where `N <= 1024` and `S <= N` is the signer count.
  Worst case `N = S = 1024`: `2+32+32+8+8+32+4+128+1024*4627 = 4,738,294`
  bytes (about 4.52 MiB). Default cap `snapshot.maxQcBytes = 8 MiB`; reject a
  QC above the cap. This stays below the P2P default message limit of 32 MiB
  (`P2PNodeConfig.java:34-35`, `P2PRelayService.java:79-80`). Snapshot chunk
  messages additionally cap each chunk at 1 MiB and may carry the QC in its
  own manifest chunk.
- Failure behavior: `N > 1024`, bitmap/signature count mismatch, invalid
  signature, insufficient weight, wrong `snapshotCommitment`/`snapshotBodyHash`
  or wrong `validatorSetRoot` is Invalid/refused. A locally missing validator
  key or unreadable store is defer/retry. Never treat a wrong root as defer
  forever (R5).

**Failure matrix.**

| Condition | Verdict |
|---|---|
| Computed root differs from committed root | Invalid |
| Commitment present but selector expected NONE, or vice versa | Invalid |
| Non-zero commitment on non-boundary beacon | Invalid |
| Wrong/unknown codec version, `snapshotRuleVersion`, `parametersDigest` | Invalid/refused |
| Missing/invalid QC, insufficient weight, forged validator set | Refused (no writes) |
| Wrong/stale/malformed anchor, `C != A` (including `C < A` and `C > A`) | Refused (fallback to full sync) |
| Missing/unreadable local state, incomplete ancestry, missing retained `blocks.slot`/floor metadata | Defer/retry |
| Unknown table/service/column/schema version in snapshot | Refused |

### 4.2 Canonical encoding, proofs and chunking

Canonical encoding rules:

- Integers are unsigned/signed big-endian fixed widths (u16/u32/u64/i64) with
  no ambiguity; `BigInteger` values are length-prefixed two's-complement
  big-endian bytes (zero = one `0x00` byte).
- Byte strings are u32 length-prefixed; fixed 32-byte hashes are raw 32
  bytes. Strings are UTF-8 with a u32 byte length. NULL is encoded as a
  one-byte presence tag `0x00`; empty is `0x01` followed by length `0`.
- Maps/collections are sorted by unsigned byte lexicographic order of the
  encoded key, never by Java object, hash-map or SQL row order. Booleans are
  `0x00`/`0x01`.
- Every leaf uses the exact included columns, types, leaf key and value
  encoding listed per table/service in **Appendix A**. Unknown columns or
  schema versions fail closed (R6).

Authenticated tree and proofs:

- Namespaces are `core`, `bridge`, `token`, `stake`, `lookback`, `validator`,
  and each selected `module:<name>`.
- Leaf key: `namespaceHash = SHA256(0x01 || namespace UTF-8)`,
  `keyHash = SHA256(0x02 || namespaceHash || keyBytes)`.
- Leaf value: `valueHash = SHA256(0x04 || valueBytes)`, and
  `leafHash = SHA256(0x03 || keyHash || valueHash)`.
- Tree: binary sparse Merkle tree of depth 256 with default empty child
  `ZERO_32`; internal node `SHA256(0x05 || left || right)`; empty tree root
  `SHA256("BIGT-SMT-EMPTY-V1")`. The path from root to leaf is the 256 bits
  of `keyHash` from most significant to least significant.
- Presence proof: `{keyBytes, valueBytes, siblings[256]}`; verify by
  recomputing `keyHash`, `valueHash`, leaf and root from the siblings and
  comparing to the module root. Absence proof: `{keyBytes, siblings[256],
  terminal=EMPTY}`; verify that the path reaches the empty leaf and the
  recomputed root matches. Absence is required where it is meaningful:
  spent outputs inside the R15 window absent from `outputs` and present in
  `spend_index`,
  non-active validators absent from the active set, deleted module rows and
  dropped services.
- Deterministic chunking: collect leaves sorted by `keyHash` ascending;
  split into chunks of at most `CHUNK_MAX_BYTES = 1,048,576` canonical leaf
  bytes or `CHUNK_MAX_LEAVES = 4096` leaves, whichever comes first. A chunk
  is `chunkBytes = canonical ordered leaves`; `chunkHash =
  SHA256("BIGT-CHUNK-V1" || chunkBytes)`.
- Top-level chunk manifest per module: ordered entries
  `{index u32, firstKeyHash 32, lastKeyHash 32, leafCount u32, rawBytes u32,
  chunkHash 32}`, with `chunkManifestRoot = SMT root over the manifest entry
  leaves` (same tree/leaf scheme, namespace `manifest:<module>`, key = index
  as u32 big-endian, value = canonical manifest entry bytes). The
  `modules` map in the FSS body binds every `chunkManifestRoot`; therefore
  the QC over `snapshotVoteDigest(snapshotCommitment)` authenticates the
  manifest via the body hash.
- Light-client chunk verification: given a trusted `snapshotBodyHash` and
  `modules` header, verify the module `chunkManifestRoot`; fetch chunk `i`;
  check `chunkHash` and `rawBytes`/`leafCount` against manifest entry `i`;
  verify the chunk's leaf membership proofs (batch of deduplicated SMT
  siblings sorted by node) against `module.root`; for an absence query verify
  the absence proof against `module.root`. A missing, truncated, extra or
  hash-mismatched chunk aborts import with no writes.

State-at-C eligibility: a snapshot is valid only when `C` is finalized, the
root was computed for `C`'s state (not the tip), all included namespaces are
present, every Include table/service is filtered by the R15 deterministic
window at `C` (the same root whether or not the local node has completed
cleanup), and every coverage entry matches Appendix A and `schemaVersion`.

### 4.3 State coverage classification

The complete per-table and per-service manifest is **Appendix A** (and
`plan/verification/2026-12-27-plan-review/coverage-manifest.md`). The class
rule is R6. Appendix A lists every DDL column with its type, each Include
table's leaf key and included value columns, each excluded column, and every
`pos_state` service's key patterns and value encoding. Table summary:

| Class | Meaning | Rule |
|---|---|---|
| **Include** | Consensus or module state carried in the root and imported | Canonical root and snapshot import; rows filtered by the R15 deterministic window at `C` (Appendix A.4); cleanup lags do not change the root |
| **Derived-recompute** | Rebuildable from included state or retained headers | Rebuilt after import before serving or accepting duties; never part of the immutable root |
| **Node-local** | Runtime/cache/metadata with no consensus meaning | Not in root; reset or reinitialize on import; validated separately if security/version relevant |
| **Drop** | Intentionally not carried | Explicitly listed in the signed coverage manifest; never silently absent |

Resolved duplication from the earlier draft: `ancckpt` is Derived-recompute,
`brfact` and `spend_index` are Include, and `settings` is Node-local metadata.
Classification refinements in the generated manifest: `accountBalance` and
`matchingdaily`/`matchinglast`/`matchinglastday` are Derived-recompute (view
aggregates of `outputs`/`matching`); `actionadmission` is Node-local
(mempool/admission lease with wall-clock `owner`/`inserttime`); `payoutscan` is
Derived-recompute (scan cursor replayed from contract events). The first
implementation must include bridge/`vault` and safety-critical `pos_state`
rows. A minimal snapshot cannot be called safe if it omits either.
The exact windowed set, position function and `windowStart(C)` for every
Include table/service are in Appendix A.4; an entry not listed there is
full-state.

### 4.4 Lookback window at the floor

The snapshot at `C` carries the `lookback` module root
(`modules["lookback"].root`, the `lookbackRoot` accessor) containing the
facts the readers need below `C`, or the retention window keeps the
corresponding blocks. All lookback-scoped Include rows are filtered by the
R15 windows at `C` (Appendix A.4), so different cleanup progress does not
change the root. `C.checkpointSlot` comes from the retained `blocks.slot`
header or the snapshot floor metadata (R4). At minimum:

- election snapshots (`posvalidators` `validators_<epoch>` and boundary
  snapshots) for the lag derived from `slotsPerEpoch` (two epochs),
- `casper` checkpoint/vote rows and finality/justification lookback
  (`ATTESTATION_LOOKBACK_EPOCHS = 10`, `CasperService.java:2942`),
- bootstrap finality closure (`BOOTSTRAP_FINALITY_LAG_EPOCHS = 4`,
  `ServiceBaseCheck.java:2682`; `EVER_FINALIZED_MAX_STEPS = 4096`,
  `CasperService.java:3394`),
- pending leak state and owner/delta rows (`leak`),
- withdrawal/churn/release queue rows (`withdraw`, `stakeconf`, `postx`),
- `txreward`, `spend_index` and confirmation-ledger rows needed by
  `getActiveStakeDepositsOnAncestryAtPosition` and reward confirmation,
- `brfact` and checkpoint linkage proving the floor is on the anchor's
  ancestry; confirmed anchors read `stake_deposits` plus the confirmation
  ledgers, so those are carried too.
- an `ancckpt` floor terminator at `C` seeded on import (R6): `walkFacts`
  and `finalityOnAncestry` stop at the verified floor instead of walking to
  genesis over missing/pruned bodies and `brfact` rows.

## 5. Option A: snapshot bootstrap and pruning

A has three milestones: **A-local-pre** (Phase 3a, no wire/consensus-verdict
change), **A-local-consensus** (Phase 3b, compact floor and deeper pruning,
gated by R1) and **A-sync** (Phase 3c, committed root/QC/snapshot sync, fresh
genesis per R12).

### 5.1 New-node snapshot sync (A-sync)

#### Trust anchor (R2, R3)

The anchor is a pinned bundle, never derived from the snapshot or its peers:

```
TrustAnchor {
  version            u16
  schemaVersion      u32                  # must match snapshot body
  ruleVersion        u32                  # must equal snapshotRuleVersion
  chainId            UTF-8 string
  eraId              u64                  # 0 in A
  genesisHash        32 bytes
  parametersDigest   32 bytes
  checkpointHash     32 bytes             # finalized checkpoint A
  checkpointChainlength i64
  checkpointSlot     i64
  checkpointEpoch    i64
  validatorSetRoot   32 bytes
  validatorSet       ordered entries { pubkey (2592 bytes), weight (big-endian), activationIndex u64 },
                     sorted by raw pubkey bytes, no duplicates, count <= 1024
}
```

- **Trust model:** the anchor is **operator-trusted as finalized** in Phase 3c.
  It carries no embedded finality certificate, because a fresh node has no
  chain against which to verify one; the operator obtains the anchor from a
  finalized node/two independent sources and pins it out of band. The trust
  assumption is recorded in the risk matrix (§15). A verifiable anchor
  certificate is out of Phase 3c scope and requires its own versioned format.
- **Validator-set validation:** recompute `validatorSetRoot` from the pinned
  `validatorSet` entries using the canonical validator-set encoding (`§4.1`
  active-set leaf scheme: raw pubkey order, `{pubkey, weight, activationIndex}`)
  and reject unless it equals the anchor field and, for `C == A`,
  `modules["validator"].root`. Reject unsorted pubkeys, duplicates, weights
  outside the valid range, or more than `MAX_ACTIVE_VALIDATORS` entries.
- **Source:** operator config or genesis/chain-parameter file, or an
  independent trusted provider. The node pins it locally (config file,
  read-only, mode 0600 or equivalent) and never accepts an anchor from the
  snapshot peer or the snapshot payload.
- **Rotation:** a running node keeps its pinned anchor. An operator updates
  it out of band only after verifying the new anchor against the node's own
  finalized chain (or two independent sources), records the old/new anchor in
  the node log and metrics, and restarts the node. A node that already has
  verified state never rolls its anchor backwards. A stale anchor is refused
  and requires an operator refresh; the node falls back to full sync in the
  meantime.
- **Freshness formula (R3):** the anchor is valid at snapshot sync time iff
  all identity fields match, the anchor is pinned as finalized (operator-trusted;
  no embedded finality certificate in Phase 3c), and
  `0 <= currentSlot - anchor.checkpointSlot <= WITHDRAWAL_DELAY_SLOTS`
  (`StakeService.java:69`, 8192 slots = 1024 epochs at the production 8
  slots/epoch, `MainNetParams.java:67`). `currentSlot` is the node's
  configured slot clock at sync time; a negative difference (anchor ahead of
  clock) is refused. A snapshot older than the unbonding window without a
  fresh anchor is not accepted.
- **Anchor-to-snapshot verification (R3):**
  - `C == A` (the only accepted case in Phase 3c): require exact equality of
    `version`, `schemaVersion`, `ruleVersion`, `chainId`, `eraId`,
    `genesisHash`, `parametersDigest`, `checkpointHash`,
    `checkpointChainlength`, `checkpointSlot`, `checkpointEpoch` and
    `validatorSetRoot`, then verify every `SnapshotQC` signature over
    `snapshotVoteDigest(snapshotCommitment)` against the anchor's pinned
    `validatorSet` at the strict supermajority threshold (R14).
  - `C != A` (including `C > A` and `C < A`) is **refused** with no writes and
    falls back to full sync. There is no prose-defined "header chain": a
    future `C > A` path requires a separately versioned `AnchorChain` message
    (ordered epoch-boundary headers, validator-set rotation proofs, finality
    certificates and an exact verification algorithm with test vectors and
    negative tests) approved as its own design. It is not implemented or
    assumed in Phase 3c.

Sync procedure:

1. Load and validate the pinned `TrustAnchor` first (R2). Missing, stale,
   malformed, wrong chain/era/genesis/parameters anchor refuses snapshot sync
   and falls back to full sync. A node never starts by trusting a snapshot's
   own validator set.
2. Ask peers for the FSS whose checkpoint is exactly `A` (fast path) or for
   an FSS at `C != A` (refused). Refuse any snapshot whose genesis, era, chain
   parameters, schema/rule version, `snapshotRuleVersion`, checkpoint binding
   or `C == A` anchor equality does not match.
3. Verify `snapshotBodyHash`/`snapshotId`, the QC, the coverage digest, the
   chunk manifest and every content-addressed chunk, and every membership
   proof needed for import. A forged validator set, wrong root, missing QC,
   partial chunk or conflicting checkpoint aborts with no writes.
4. Import into a staging area (never directly into the live store), then
   atomically swap into every module store. Record the snapshot floor
   `(checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch,
   stateRoot, snapshotId, coverage digest)`. Seed the verified floor terminator
   / `ancckpt` fold at `C` from the imported signed lookback state (R6), so
   `walkFacts` and `finalityOnAncestry` terminate at `C` without pre-floor
   bodies or `brfact` rows.
5. Remain read-only and accept no validator duty until state is verified and
   the node has caught up to the live tip. Start block sync at
   `checkpointChainlength + 1`; reject peer ranges below the retained floor
   only after the floor is persisted.
6. Initialize Kafka/notify offsets and derived indexes at the floor so a new
   consumer group cannot replay pre-floor blocks into a pruned store. If no
   valid snapshot is available, fall back to existing full sync.
7. On any failure, discard staging state and leave the live store untouched.

The existing store factory/module split is preserved: `BlockStoreInterface`
stays chain-agnostic; core UTXO/stake/token/bridge import lives in the module
store (or shared store where appropriate); module capability interfaces expose
versioned export/import. No module-specific methods are added to
`BlockStoreInterface`.

### 5.2 Compact local floor and lookback (A-local-consensus and A-sync)

Per R1, replacing the confirmed-list fold is a consensus-read change and is
gated with Phase 3b (explicit approval, fresh genesis, one coordinated
image). It is not part of `A-local-pre`.

`AncestryFold`, finality/justification, the election snapshot reader, fork
choice, leak replay and confirmation readers must start at a compact floor,
not by carrying the full confirmed list. The floor contains at least:

- the active validator set and lifecycle/activation/churn state;
- stake confirmation, slash/exit, leak and duty/attestation-guard facts;
- the finalized checkpoint, justification source/target, RANDAO/seed and
  election-snapshot facts for the lookback window;
- the `BranchFacts`/checkpoint-index linkage needed to prove the floor is on
  the anchor's ancestry;
- confirmed anchors reading `stake_deposits` plus the confirmation ledgers
  (the fold-first active-set reader is switched off, so carried stake and
  confirmation rows are required).
- the retained `blocks.slot` header value for the floor checkpoint (and for
  every retained beacon header) so the selector never derives `checkpointSlot`
  from a prunable body (`SlotDataCodec.slotOf` returns `-1` after body
  blanking).

The existing `MAX_CONFIRMED_BLOCKS = 200_000` full-list fold must be replaced
or bounded by this compact floor before any deeper pruning. Phase 3b accepts
a locally derived floor that satisfies the same deterministic checks; A-sync
also verifies the committed `stateRoot`/coverage. Requests for positions below
the floor return a deterministic pruned/deferred result, never a node-local
fallback. A finalized checkpoint below the floor cannot be reorged; the
finality rule must enforce that sibling branches below it are never adopted.
After snapshot import at `C`, `AncestryFold.walkFacts` and
`CasperService.finalityOnAncestry` must terminate at the seeded `C` floor
terminator (an `ancckpt` fold/floor marker plus a verified-floor acceptance
path); they must not walk below `C` over missing bodies or `brfact` rows.
`ancckpt` remains Derived-recompute because the terminator is deterministically
derived from the imported signed lookback state, not an independent source of
truth.

### 5.3 Pruning, retention, Kafka and preflight

- First fix `BlockStoreService.cleanUpDo` so spent-output, `spend_index` and
  spent-order deletion is bounded by the finalized checkpoint using the R15
  deterministic windows, not by the confirmed tip's block time or
  `lastMiningRewardBlock - 500` reward blocks
  (`BlockStoreService.java:4467-4479`). Appendix B maps every path, including
  the `SlotService.prunePosState` Include-row prunes (where `attestation`
  currently uses wall-clock `getCurrentSlot()`) and
  `CasperService.pruneJustificationStatesBelow`/`pruneLeakKeys`.
- Expand pruning beyond `pruneBlockBytes`, which currently blanks only
  `TRANSFER` and `BEACON` bodies (`DatabaseFullBlockStore.java:1663-1675`).
  Token, order, prediction, contract, security, bridge and other module
  bodies need explicit coverage or a documented archive-only policy. A
  "pruned" ORDER chain that keeps token/order bodies may not save the expected
  space.
- Keep headers/hashes, reward-chain links, checkpoint roots, manifests,
  quorum certificates, anchor proofs and the lookback window. Full bodies are
  optional on archive nodes.
- Keep a retention window covering finality/attestation lookback, bootstrap
  finality lag, election lag, leak windows, churn/activation and the
  withdrawal/challenge window plus margin; do not shrink the current 4688-step
  L0 keep window (`BlockPruneService.java:48-49,67`) until the compact floor
  is tested. State root computation and pruning must be bounded,
  incremental/cached and benchmarked.
- Run pruning as a crash-safe, batched, resumable job. The persist order and
  transaction rules are in R7 and Appendix B: the floor is a conservative
  lower bound and must never lag behind deletions, so persist the floor in
  the same transaction as the byte update or before the delete, and make
  concurrent readers tolerate a floor that only moves forward.
- Replace the static `p2p.prunedBelow` env with the real persisted floor and
  advertise snapshot service bits. Because `P2PRelayService` captures
  `services`/`prunedBelow` when the `P2PNode` is constructed
  (`P2PRelayService.java:169-170,178`), floor advances must trigger a
  re-advertise/update path (or a controlled reconnect) rather than only a
  config change. Snapshot serving has chunk/rate limits, hash verification
  and an explicit age policy.
- Kafka policy (R9): the deployed default is 3 days, 259200000 ms
  (`helper/prod/kafka/prod-kafka.sh:95-97,519,528-532`). Fix the stale helper
  comments (`helper/prod/l0-reset.md:52`, `helper/prod/prod-order.sh:414,2577,2588`,
  `helper/prod/prod-social.sh:1535`) as documentation follow-up. Kafka is
  bounded transport, not the archive. Rules:
  - a node records the Kafka offset corresponding to its persisted DB floor
    and never consumes/produces below that offset into a pruned store;
  - a new consumer group bootstraps at the floor/latest offset, not at
    earliest; if an existing group's committed offset is below the floor,
    the node resets it to the floor (or refuses and requires snapshot/full
    sync if the floor mapping is unavailable) and logs the reset;
  - pre-floor records that still exist in Kafka are deterministically
    suppressed by chainlength/floor check, never silently applied;
  - if Kafka retention expires data a lagging node still needs, that node
    must snapshot-sync or full-sync from peers. Kafka retention and DB
    retention are compared in the measurement/runbook, not assumed infinite;
  - an explicit archive-node policy (full bodies, DB backup/export) is
    required before deleting old history.
- Preflight (R10): `ConsensusHistoryPreflight` skips blanked bodies
  (`ConsensusHistoryPreflight.java:51-54,75-76`). Retain full-body audit on
  archive nodes; a pruned or snapshot-synced node either verifies an
  `archivePreflightReport` (hash-bound to the snapshot/floor) or records an
  explicit operator downgrade with a startup warning and metric. The report
  is part of the snapshot/import evidence, not an operator CSV.
- Establish a baseline before choosing numbers: table/row sizes, Kafka bytes,
  `fullpruned` savings, `ConsensusHistoryPreflight` startup cost, root
  computation time and snapshot sync bandwidth (§8).

### 5.4 State coverage decision

The detailed classification is in §4.3 and Appendix A. The minimum
acceptable snapshot for history/UTXO reduction is core UTXO + confirmation
ledgers + bridge/`vault` + token/stablecoin current state + stake/validator/
leak/duty-guard state + lookback/election/finality facts. The full-state
option adds orders, matching, predictions, contract/EVM, security/DID and
other module rows.

The current operator reset carries only BIG and non-BIG token UTXOs. It must
not be used as the snapshot specification: it omits bridge/vault replay state,
safety guards and most modules. Each module codec is versioned in its own store
and the manifest commits exactly what is carried, recomputed or dropped.

### 5.5 Relationship to the operational reset

`prod-order-reset.sh`, `prod.sh reset` and `l0-reset.md` remain emergency or
legacy tools during the transition. Normal "make the chain smaller" becomes:

- runtime pruning on existing nodes (no DB drop);
- snapshot sync for new/restarted nodes (no full replay, no CSV trust);
- an operator CLI that exports/verifies FSS for backup/audit and archive.

No issuer keys are required to carry token state because state is part of the
quorum-attested snapshot, not replayed as new issuance transactions. Retire the
destructive reset only after A's replacement runbooks, drills and archive
policy pass.

## 6. Option B: consensus era rebase (deferred, separate design)

Per R8, Option B is **deferred and out of scope of this plan**. The design is
kept in `plan/consensus-era-rebase.md` only so the A primitives remain
compatible with a possible later era rule. Entry criteria before B is even
reopened:

1. A-local-pre, A-local-consensus and A-sync are shipped, tested and proven on
   ORDER L1 (including the anchor, QC, coverage manifest and drills);
2. a concrete need beyond history size (for example a required chain-identity
   boundary or a governance-mandated era) is documented;
3. a separate approved design references an independently anchored,
   finalized A snapshot/QC, never `prod.sh reset`, an operator CSV or issuer
   keys;
4. explicit operator approval and a fresh-genesis decision per `AGENTS.md`, one
   coordinated image, no mixed old/new era nodes, and a deterministic boundary
   (fixed chain parameter epoch/height or certified governance, never
   wall-clock time);
5. external migration (bridge/vault, L0/L1 anchors, wallets, indexers,
   contract addresses, old block/tx hash references) and an archive of the
   old era are specified and tested.

The reviewer recommendation ("drop Option B from this document until a need
beyond history size appears") is accepted for this plan. The previous
revision's "A+B working target" is withdrawn. `plan/consensus-era-rebase.md`
records the deferred design, the approval gate and the reasons it is not an
implementation target here.

## 7. Implementation touchpoints

| Area | Candidate locations | Notes |
|---|---|---|
| State encoding/root | `bigt-ai-core` state/root codecs; no module imports | deterministic binary encoding, golden vectors, SMT proofs/chunks |
| Snapshot SPI/import/export | `bigt-ai-servercore` service interface + `StoreFactory` wiring; module stores implement | `BlockStoreInterface` stays chain-agnostic; module capabilities only |
| Consensus commitment/validation | `ServiceBaseCheck`, `ServiceVerifyReward`, `SlotData`, `SlotDataCodec`, `BeaconCommitment`, `NetworkParameters` | fresh genesis/explicit approval; v6 codec, v5 removed, `snapshotRuleVersion`, no activation gates |
| Fold/finality/election floor | `AncestryFold`, `AncestryCheckpointIndex`, `SlotService`, `CasperService` | compact floor replacing 200k cap; `stakesnap` base + checkpoint ancestry check; consensus-read (R1) |
| Pruning job | store maintenance/`PostgreSQLFullBlockStore`, `ServerConfiguration` retention config, `BlockPruneService` | batched, crash-safe, resumable; floor persisted no later than deletion; keep manifest/QC |
| Sync/P2P | requester/sync services, `P2PNodeConfig`/handshake/addr, snapshot chunk serving, `P2PRelayService` | dynamic real floor, service bits, chunk limits, fallback to full sync |
| Module codecs | `l1-order-server` (tokens/orders/contract/stablecoin/security/predictions), `l1-social-server`, `l1-payment-server` as selected | versioned per module; no cross-module imports |
| L0 | `layer0-server` only after explicit L0 approval and a fresh L0 genesis | L0 is production settlement; do not protrude L1 changes into it |
| Ops tooling/docs | `helper/prod/` snapshot/prune/verify CLIs, `plan/verification/` evidence, helper comment fixes | retire destructive reset only after replacement runbooks |

## 8. Phased delivery, verification matrix and measurable targets

Every phase has an entry gate, deliverables, exact commands, expected result,
evidence path and target. Evidence is stored under
`plan/verification/<date>-<phase>/` with a `README.md` naming the commit,
commands and exit codes. The Docker scripts exist at
`helper/fulltest/run-tests.sh`, `helper/fulltest/fault-drill-5.sh`,
`helper/fulltest/seed-outage-drill.sh` and `helper/fulltest/leak-drill-5.sh`.

| Phase | Entry gate | Deliverables | Commands | Expected result / exit criteria | Evidence path | Measurable target |
|---|---|---|---|---|---|---|
| **0. Decisions and specification** (no code) | Plan approved for design work only | Decision record separating (a) closed decisions (R1-R15, Appendices A/B signed as implementation baseline, ORDER-first scope, `C == A` only) from (b) the §9 open decisions with owner and date (state-at-C mechanism, root algorithm/budget, anchor operational procedure, retention/archive policy, minimal vs full module carry, L0/go-live). B disposition recorded in `plan/consensus-era-rebase.md` | `git rev-parse HEAD`; review of `plan/verification/2026-12-27-plan-review/` | Every §9 open decision has an owner and a recorded choice or an explicit deferral; no code started | `plan/verification/<date>-phase0/README.md` | 0 unresolved blockers for Phase 0.5/1; manifest has 0 unclassified tables/services/columns and 0 duplicate classes |
| **0.5. A-local-pre and baseline** (no consensus change) | Phase 0 decisions for the operational items; operator confirmation for any L0 deployment change | Baseline artifact: per-table bytes/row counts, Kafka topic bytes, `fullpruned` before/after size, startup time with/without preflight, root/sync metrics (if benchmark harness present); fix `p2p.prunedBelow` dynamic floor; bound `cleanUpDo` by finalized checkpoint; Kafka helper-doc corrections; preflight archive-report/downgrade policy; tests showing `pruneBlockBytes` coverage | `mvn -q -DskipTests package`; `mvn -B verify`; `helper/check-layer-deps.sh`; baseline SQL/Kafka/time commands below; `helper/fulltest/run-tests.sh` | Baseline artifact committed; unit/DB tests green; no consensus verdict changed | `plan/verification/<date>-phase0.5/` (`baseline.sql`, `baseline-kafka.txt`, `baseline-timing.txt`, `mvn-verify.exit`, `layer-deps.log`) | Baseline recorded with date and commit; `p2p.prunedBelow` equals `BlockPruneService.prunedChainLength` after a prune pass; cleanup predicate uses finalized checkpoint; keep window unchanged at 4688 |
| **1. Canonical encoding, state at C, root** (no consensus wire change yet) | Phase 0.5 green + state-at-C mechanism chosen | Deterministic codecs and SMT roots for core/UTXO, tokens/stablecoins, stake/validator/leak/duty-guard/lookback, bridge/vault and selected modules; every leaf uses the exact Appendix A column/key manifest (including excluded wall-clock/surrogate columns: `evm_receipt.inserttime` and `orderresult.inserttime` excluded; `matching`/`contractresult` block-time `inserttime` included); R15 root filter/window applied at `C`; golden vectors; proof/chunk generators; state-at-C implementation with tests across pruned/unpruned, differing cleanup stages, unconfirm/reconfirm, restart and two independent stores; negative tests for tampered/missing/duplicate rows, absent rows, spent outputs, unknown schema/column, node-local fields; snapshot import seeds the `ancckpt`/floor terminator at `C` and `walkFacts`/`finalityOnAncestry` terminate without pre-`C` bodies or `brfact`; selector slot from retained `blocks.slot`/floor metadata | `mvn -B verify`; DB integration tests in `bigt-ai-servercore`/`l1-order-server`; `helper/check-layer-deps.sh` | Identical root on two independent PostgreSQL stores, across restart/replay/unconfirm/reconfirm, pruned vs unpruned and different cleanup progress; unknown schema fails closed; every included/excluded column matches Appendix A; no included leaf contains a wall-clock column | `plan/verification/<date>-phase1/` | Root time targets: incremental confirm/unconfirm update p95 <= 5 ms; epoch-boundary emission p95 <= 250 ms; full root recompute <= 60 s on the recorded ORDER baseline; 0 nondeterministic roots across 10 runs; manifest conformance test covers 47/47 tables and 35/35 services |
| **2. Consensus commitment/validation** (fresh genesis, explicit approval) | Phase 1 green; approval for consensus change; fresh-genesis plan | `SlotData.snapshotCommitment` with `copyWithoutProposerSignature` and compact codec/structural-reader updates (R12), codec v6 (v5 removed), `snapshotRuleVersion` in parameter digest, `ServiceBaseCheck`/`ServiceVerifyReward` validation, selector strict-below-`e` helper, retained `blocks.slot`/floor-metadata slot source with pruned-body and missing-slot defer tests, snapshot vote message/duty and `SnapshotQC` encode/verify/bitmap/size caps with LSB-first bitmap and ascending-signature-order tests (R14), anchor validator-set-root recomputation and full equality-field tests, Invalid-vs-defer matrix, forged-set/stale-anchor negative tests, two-node equivalence, reorg/finality-boundary tests | `mvn -B verify`; targeted tests; one coordinated fresh-genesis test mesh | Wrong root/commitment/QC/anchor/schema rejects as Invalid or refuses; missing local state or retained slot defers; no partial writes; old v5 codec rejected; `snapshotCommitment` included in `BeaconCommitment` via copy+codec; snapshot votes are domain-separated and do not use existing attestations; selector never commits `-1` | `plan/verification/<date>-phase2/` | 100% of failure-matrix rows covered by a named test; QC worst-case <= 4,738,294 bytes and below configured cap; no activation height/toggle |
| **3a. A-local-pre operational hardening** | Phase 0 decisions; any consensus change still gated | `p2p.prunedBelow` dynamic update path (re-advertise/reconnect), finality-bounded `cleanUpDo` with `prunedPriceTicker` kept disabled, R15 deterministic cleanup windows (C-based for `attestation`, `pruneJustificationStatesBelow`, `pruneLeakKeys` exception rules), deterministic RPC/API errors for pruned history, preflight report/downgrade policy, Kafka offset bootstrap/pre-floor replay suppression, archive policy, helper doc corrections | `mvn -B verify`; `helper/check-layer-deps.sh`; `helper/fulltest/run-tests.sh`; `helper/fulltest/fault-drill-5.sh`; `helper/fulltest/seed-outage-drill.sh`; `helper/fulltest/leak-drill-5.sh` | All suites/drills pass; no consensus verdict change; P2P floor matches persisted floor; pre-floor Kafka replay impossible; cleanup uses the same window predicate as the root filter | `plan/verification/<date>-phase3a/` (`run-tests.log`, `fault-drill-5/final-snapshot.txt`, `seed-outage-drill/final-snapshot.txt`, `leak-drill-5/final-snapshot.txt`, `mvn-verify.log.gz`) | Drills exit 0; cleanup never deletes above finalized checkpoint or outside R15 window; `pruneBlockBytes` coverage tests name every body type; snapshot floor monotonic |
| **3b. A-local-consensus: compact floor + deeper pruning** (fresh genesis, explicit approval) | Phase 1/2 green; approval for consensus-read fold replacement; Phase 3a green | Compact active-set/lifecycle floor replacing `MAX_CONFIRMED_BLOCKS`; retained `blocks.slot` additive header column and floor metadata; regression past the cap for validation and `AncestryCheckpointIndex`; floor-aware readers; expanded `pruneBlockBytes` coverage per approved policy; deterministic pruned/deferred errors; `AncestryCheckpointIndex` remains derived; seeded floor terminator after snapshot import; two-store/pruned-node equivalence | `mvn -B verify`; DB parity tests (`FoldFirstActiveSetDbTest`, `FoldLedgerEquivalenceTwoStoreDbTest`, `PrunedAnchorSeedParityDbTest`, `SlashingBoundaryPrunedParityDbTest` patterns); `helper/check-layer-deps.sh`; fresh-genesis mesh | Validation and checkpoint writes work past 200,000 confirmed blocks; pruned node agrees with full node in the retention window; old ranges return deterministic results; no state lost; `walkFacts`/`finalityOnAncestry` terminate at verified floor `C` with no pre-floor bodies/brfacts | `plan/verification/<date>-phase3b/` | Regression at cap passes with lowered test cap and >200k simulation; root/ancestry equality 100% on fixture chains; prune keep window >= 4688 until floor tests pass; prune throughput >= 100 chainlengths per scheduled pass (`STEP`) and >= 10,000 rows/min on baseline; >= 95% eligible bodies blanked within one sweep |
| **3c. A-sync: root/QC + snapshot sync + archive serving** (fresh genesis, explicit approval) | Phases 2 and 3b green; mandatory anchor policy, validator-set-root/equality tests and negative tests; Phase 3a Kafka/preflight policy | Snapshot export/import with staging atomic swap, pinned `TrustAnchor` (operator-trusted as finalized; `C == A` accepted; `C != A`, including `C > A` and `C < A`, refused; validator-set root recomputation and full field equality), snapshot vote collection and `SnapshotQC` verification, chunk manifest/proofs, snapshot serving limits/age policy, readiness/read-only/inactive duty rules, Kafka/derived-index floor bootstrap, archive preflight report, fallback to full sync; full-state vs incremental harness | `mvn -B verify`; `helper/check-layer-deps.sh`; `helper/fulltest/run-tests.sh`; `helper/fulltest/fault-drill-5.sh`; `helper/fulltest/seed-outage-drill.sh`; `helper/fulltest/leak-drill-5.sh`; snapshot tamper/missing-QC/wrong-anchor/C!=A/crash/root-window/floor-terminator tests | Fresh node from verified FSS + tail reaches the same state root and tip as full replay, including with different local cleanup stages; forged validator set/wrong anchor/C!=A/partial chunk rejects with no writes; all drills pass | `plan/verification/<date>-phase3c/` (`snapshot-sync.log`, `memory-only-node.json`, drill final snapshots, disk/Kafka measurements) | Snapshot artifact <= 25% of baseline full-history DB bytes at same checkpoint; chunk <= 1 MiB; wire bytes <= 1.5x artifact; snapshot sync time <= 25% of full replay; DB growth reduction >= 50% over a 14-day simulated baseline |
| **4. Option B** | Deferred (R8) | Not delivered here; see `plan/consensus-era-rebase.md` | N/A | Not part of this plan | `plan/consensus-era-rebase.md` | No B work without separate approved design, explicit approval and fresh genesis |

**Baseline measurement task (Phase 0.5).** Define and record in one artifact:

- Postgres table sizes/row counts:
  `SELECT relname, n_live_tup, pg_total_relation_size(relid), pg_relation_size(relid) FROM pg_stat_user_tables ORDER BY pg_total_relation_size(relid) DESC;`
  and exact `count(*)` for large tables.
- Kafka topic bytes:
  `docker exec <kafka-container> kafka-log-dirs --bootstrap-server localhost:9092 --describe --topic-list <topics>`
  (sum `size` per topic) plus `retention.ms` for each topic (must report
  259200000 unless overridden).
- `fullpruned` savings: total DB size before/after one prune sweep, rows
  blanked by body type.
- Startup time: cold start duration with and without
  `ConsensusHistoryPreflight` on the same store, plus preflight body count.
- Root time: p50/p95 for incremental confirm/unconfirm update, epoch-boundary
  emission and full recompute on the baseline dataset.
- Snapshot sync: artifact bytes, chunk count, wire bytes, wall time and
  bandwidth on a controlled link/mesh.
- Prune throughput: chainlengths and rows blanked per minute on the baseline
  dataset.

Numeric targets are gates. They may be tightened or corrected once the first
baseline artifact exists, never silently loosened. Document the ratification
in `plan/verification/<date>-phase0.5/README.md`.

**Acceptance criteria (measurable).**

- **A-local-pre:** `mvn -B verify`, `helper/check-layer-deps.sh`, and the four
  `helper/fulltest/` scripts pass on one coordinated image. A pruned node
  returns deterministic pruned/deferred errors below its floor, advertises
  the persisted floor over P2P, and `cleanUpDo` deletes nothing above the
  finalized checkpoint.
- **A-local-consensus:** regression past 200,000 confirmed blocks passes for
  validation and checkpoint writes; a pruned node verifies all
  blocks/ancestry/finality/election in the retention window identically to a
  full node; two-store parity is 100%.
- **A-sync:** a fresh node syncing only a verified FSS plus tail blocks
  reaches the same state root and tip as a full-replay node; missing or stale
  anchor, forged validator set, wrong root or commitment, missing/invalid QC
  (including signatures not over `snapshotVoteDigest`), `C != A`, wrong
  chain/era, partial chunk or crash during import leaves no partial writes;
  `snapshotId` is independent of QC signer subset; baseline targets in the
  Phase 0.5/3c rows are met or the deviation is explicitly ratified.
- **Drills:** exact commands and evidence paths in the Phase 3a/3c rows.
- **Reviews:** each phase evidence `README.md` records commit, command, exit
  code and artifact hashes.

## 9. Risks and open questions

1. **Finality/quorum precondition.** A state root is only trusted when the
   checkpoint is finalized. The production topology (3/5 stake per host)
   currently makes strict finality a host-loss halt (`fresh-reset-l0-order.md`
   §3.1); snapshot QC inherits that. Decide whether finality is hardened or a
   different approved certificate is used.
2. **Pruning without consensus proof.** Pruning old blocks before every
   consensus reader is snapshot-floor-aware will break ancestry-derived
   validator/leak/finality/election logic. Phase 3b is gated on Phase 1/2 and
   the compact floor; Phase 3c is additionally gated on the mandatory anchor.
3. **"Reduce history" vs auditability.** If all nodes prune, old history is
   unavailable. Keep headers/commitments plus optional archive nodes; decide
   legal/audit retention before deleting Kafka/DB history. Preflight is not a
   substitute for archive audit once bodies are blanked (R10).
4. **State coverage.** Current reset loses orders/predictions/stakes/contract/
   EVM/stablecoin/security state and does not preserve bridge/vault state.
   Minimal carry already includes bridge/vault, token/stablecoin current state,
   stake/validator guards and lookback; full carry needs all module codecs.
   A root that omits `vault` or `attestation_guard_*` is unsafe.
5. **Chain identity and external references.** Any B transition changes
   genesis/era and old block/tx hashes; bridge peg-out, anchors, indexers and
   wallets need explicit migration (already a known reset limitation in
   `l0-reset.md` §4). B is deferred (R8).
6. **State at checkpoint C.** A root from the current tip can be unavailable
   or divergent after cleanup/different confirmation progress. The chosen
   mechanism must be versioned, bound by finality and tested on pruned stores;
   it is the main architectural blocker (review finding B1).
7. **Wrong root vs missing state.** Wrong root, missing QC, wrong anchor or
   conflicting snapshot is invalid/refuse; missing/unreadable local state is
   defer/retry (R5, review B2). Mixing these lets a node wait forever or accept
   an invalid chain.
8. **Trust anchor.** Snapshot sync must not derive its validator set only from
   the snapshot it is verifying. A mandatory pinned anchor bundle (R2, R3) and
   forged-set/stale-anchor negative tests are required (review B3, critic C2).
   Phase 3c accepts only `C == A`; any future `C > A` path needs an approved
   `AnchorChain` protocol, not prose.
9. **Performance.** State root computation over the full UTXO/module sets per
   checkpoint must be incremental/bounded and benchmarked; snapshot chunk
   sizes and sync bandwidth need limits (§8).
10. **L0 scope.** Applying any of this to L0 changes production settlement
    consensus/storage and requires explicit confirmation and a fresh L0
    genesis; L1 ORDER is the safer first proving ground.

Open decisions to close in Phase 0 (kept explicit, not silently "resolved"):

- state-at-C mechanism (incremental authenticated tree vs checkpoint copy);
- root algorithm, proof/chunk implementation and performance budget sign-off;
- minimal vs full module carry and per-chain module selection;
- anchor source/rotation operational procedure and freshness override (may
  not exceed `WITHDRAWAL_DELAY_SLOTS`);
- future `AnchorChain` protocol for `C > A` (out of Phase 3c scope; separately
  specified and approved);
- retention/Kafka/archive policy and archive-preflight evidence format;
- whether L0 is approved after the ORDER L1 proving ground.

## 10. Rough order of effort (indicative only)

Working direction is **A only**, with B deferred (R8):

- Phase 0 decisions/spec and Appendix A/B baseline: 2-4 days
- Phase 0.5 A-local-pre operational fixes and baseline measurements: 1-3 days
  (depends on approval for any consensus-read item and L0 deployment changes)
- Phase 1 canonical encoding, state at C, root: 2-4 weeks
- Phase 2 consensus commitment + tests: 2-4 weeks
- Phase 3a A-local-pre hardening (if not already completed in 0.5): 1-2 weeks
- Phase 3b compact floor/deeper pruning (consensus-read, approval): 1-3 weeks
- Phase 3c snapshot sync/A-sync pruning + anchor + drills: 2-4 weeks

Option B is in `plan/consensus-era-rebase.md` and is not estimated here. No
implementation should start against a running chain before the Phase 0
decisions, Appendix A manifest and the resulting fresh-genesis plan are
confirmed. L0 remains production settlement; use ORDER L1 for the first
proving ground unless the operator explicitly approves L0.

## 11. Review of deployed PoS systems: history reduction and reset risk

Cross-system sanity check for the design above. Exact parameters vary by
network and release; the pattern is what matters.

| System | How a node avoids full history | Trust anchor for fast bootstrap | What counts as a reset | Main risk for us |
|---|---|---|---|---|
| Ethereum (PoS) | Checkpoint sync from a weak-subjectivity checkpoint; execution `snap`/`full`/`archive`; history expiry (EIP-4444 style) leaves state/headers and delegates old bodies to archives | Finalized state root + a socially/operationally known weak-subjectivity checkpoint (or trusted checkpoint provider); checkpoint must be recent enough | New genesis only for a new/test chain or a coordinated hard fork; no routine "drop mainnet history" consensus reset | Long-range attacks if checkpoint is outside the weak-subjectivity window; slashing/unbonding and validator churn are what make the window meaningful |
| Cosmos SDK / Tendermint | State sync at a trusted height: download snapshot chunks, verify the app hash against the trusted header; local pruning (`pruning=...`, snapshot interval) | Trust height/hash (light-client header) obtained from a trusted RPC/operator | State export at height H + new genesis/chain restart; coordinated upgrade/halt for chain-wide migration | Trust height is an external anchor; app-hash determinism; unbonding period must cover the trust window |
| Polkadot / Substrate | Warp sync to a finalized header plus state/warp proof; pruned vs archive nodes | GRANDPA finality certificate/warp proof | Runtime upgrade via governance, not a history reset; a new chain for a real restart | Finality proof and authority-set history; bonded stake/unbonding; warp sync must not accept an old authority set |
| Tezos | Node snapshot import/export; rolling/full/archive modes and checkpoints | Snapshot/checkpoint data supplied operationally | Protocol amendment via governance; node snapshots are local sync tools, not a consensus reset | Snapshot is opaque/trusted input; finality and rollback semantics; checkpoints must be on the canonical branch |
| Solana | Bank snapshots + incremental snapshots + ledger tail; history compaction/pruning | Snapshot/ledger from peers, with stake-weighted vote history; no slashing | Coordinated hard fork/restart (new genesis) for chain-wide reset | Snapshot/ledger trust, long-range alternative history without slashing, finality tied to stake |
| BNB Smart Chain | Fast/snapshot sync and state pruning | Trusted snapshot/fast-sync anchor | Coordinated hard fork/genesis change | Validator-set centralization and trusted snapshot anchor |
| Cardano | Epoch snapshots/ledger state; chain sync can use Mithril certified state snapshots | Stake-based threshold multi-sig certificate (Mithril) or trusted snapshot | New genesis/protocol era via governance; rollback limit `k` is a chain parameter | Certificate/committee trust; stake-epoch lag; rollback limit must be respected by snapshot floor |
| Algorand | Fast catchup from a catchpoint; compact certificates; node pruning | Catchpoint hash/label supplied by a trusted source | New genesis for a new network; no mainnet reset | Catchpoint trust anchor; pure-PoS finality assumptions and online-stake threshold |
| Aptos / Sui (BFT) | State sync from checkpoints with state-tree proofs; state pruning | Quorum-signed checkpoints/state root; trusted genesis/checkpoint for bootstrap | Genesis/validator-set change on a new chain or a coordinated migration | Validator quorum and epoch changes; proof format/determinism |
| NEAR | State sync of state parts at epoch boundaries; chunk/block header proofs | Trusted block/epoch header and state parts proofs | New genesis for a new network | Epoch-boundary validator rotation and unbonding window |
| Avalanche | State sync via snapshots (MerkleDB) | Snapshot/root from peers plus the validator-set trust model | New genesis for a new network | Snapshot trust; validator-set/stake locking assumptions |
| EOSIO / Antelope | Snapshot files for state at a block; LIB-based pruning of blocks.log | Snapshot file supplied operationally; LIB finality | New chain/testnet reset; no routine reset of live history | Snapshot is an operator artifact; finality is delegated |

Common conclusions (consistent with R2/R3/R8):

1. **Production PoS chains separate two operations.** Local pruning / state
   snapshot sync is a normal online operation; a chain-identity reset is a
   rare, coordinated, governance/socially approved new-genesis event.
   Dropping the whole canonical history as a routine consensus operation on a
   live mainnet is not the norm. That is why B is deferred (R8).
2. **Every fast-bootstrap path needs a trust root.** The strongest is a
   quorum/finality certificate over a deterministic state root; the weaker
   fallbacks are a trusted light-client header, a weak-subjectivity checkpoint
   (a socially distributed hash), or an operator snapshot (what
   `prod-order-reset.sh` uses today). Our FSS uses a pinned `TrustAnchor`
   bundle plus a quorum QC (R2/R3). A bare checkpoint hash is not enough
   because it does not provide the validator set, and a snapshot below the
   anchor cannot be verified against the anchor's set.
3. **Long-range attacks are the key PoS-specific risk.** A new node that does
   not know recent history cannot tell which of two histories is
   canonical solely from current validator keys. Ethereum-style weak
   subjectivity, Cosmos trust heights, Algorand catchpoints, Cardano/Mithril
   certificates and stake unbonding/slashing all exist to bound this. A
   snapshot older than the unbonding/challenge window is not safe to accept
   without an independent fresh anchor; the anchor is mandatory at every
   snapshot sync and has the freshness bound in R3.
4. **History expiry is not history deletion everywhere.** Mature designs
   keep headers, state roots and checkpoints (and often an archive/portal
   network) so the chain remains auditable; only bodies are pruned. Any plan
   that lets every node delete all old state must decide where audit copies
   live.
5. **State sync and pruning are consensus-visible only through
   determinism.** A node must verify it reached the same state root before it
   serves or builds on that state. Pruning is local only after every
   consensus reader is able to use the snapshot floor; otherwise two nodes
   with different local retention can disagree.

## 12. Chain-length and horizon constraints specific to this codebase

These existing bounds must be part of the reset/snapshot design, not an
afterthought (all verified at `bfa404d11` and re-checked at `3dfe81826`):

| Mechanism | Current bound/constant | Consequence for reset/pruning |
|---|---|---|
| Slots per epoch | `NetworkParameters` default `32` (`NetworkParameters.java:665`); production `MainNetParams` **8** (`setSlotsPerEpoch(8)` at `MainNetParams.java:67`, so `slotsPerEpoch = 8`) | Choose the snapshot cut on a **chain/epoch boundary** (`slot % slotsPerEpoch == 0` / epoch-start beacon, `SlotService.java:679`), not an arbitrary chainlength; do not hard-code 32 in snapshot math |
| Election snapshot lag | two epochs (`slot/slotsPerEpoch - 2` / parent chain epoch - 2) | The epoch whose snapshot is needed at the cut must have its boundary beacon and snapshot material available in the snapshot/retention |
| Finality/attestation lookback | `ATTESTATION_LOOKBACK_EPOCHS = 10` (`CasperService.java:2942`) | A pruned node must still be able to prove finality/justification from recent ancestry; the snapshot floor must seed the fold/justification state, or retain at least this window |
| Bootstrap/finality closure | `BOOTSTRAP_FINALITY_LAG_EPOCHS = 4` (`ServiceBaseCheck.java:2682`); `everFinalizedOnAncestry` capped at `EVER_FINALIZED_MAX_STEPS = 4096` steps (`CasperService.java:3394`) | A chain beyond the step cap that cannot prove finality from recent ancestry treats the ancestry as closed; the snapshot floor must carry the finalized marker/proof so a pruned/mature chain does not reopen bootstrap or stall |
| Bounded ancestry walk | `AncestryFold.MAX_ANCESTRY_WALK = 4096` reward steps, segmented folds (`AncestryFold.java:52,330-340`) | A mature chain cannot walk to genesis on every read; after pruning, every read must start from a verified checkpoint/snapshot floor |
| Confirmed-list fold cap | `AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000`, cumulative from genesis (`AncestryFold.java:61,385,408,520`) | **Urgent and consensus-read (R1):** a mature chain eventually fails validation and stops checkpoint-index writes; replace with the compact floor behind the approval/fresh-genesis gate |
| History cleanup window | `BlockStoreService.cleanUpDo` receives `getMaxConfirmedReward` (the confirmed tip) and calls `prunedClosedOrders(rewardblock.getTimeSeconds())` (confirmed tip block time) and `prunedHistoryUTXO(rewardblock.getLastMiningRewardBlock() - 500)` (`BlockStoreService.java:4462-4479`), not tied to finality; `prunedPriceTicker` exists (`DatabaseFullBlockStore.java:1722`) with its call commented out (`BlockStoreService.java:4477-4478`) | **Urgent (R7):** bound by finalized checkpoint using R15 windows; both arguments are confirmed-tip-relative (not wall-clock, not finalized); see Appendix B |
| P2P prune advertisement | `p2p.prunedBelow:0` is a static env value (default 0) (`P2PRelayService.java:91-92`), captured at P2P node construction (`:169-170,178`); real floor is `prune/blocks` (`BlockPruneService.java:34-35,188-191`); HTTP reports the real floor (`BlockService.java:570`) | Mis-advertises full history from pruned nodes; fix dynamically before pruning |
| Checkpoint index stride | `AncestryCheckpointIndex.CHECKPOINT_STRIDE = 1024` chainlengths (`AncestryCheckpointIndex.java:44`) | Snapshot cuts should align with (or explicitly bridge) checkpoint folds; verify the retained checkpoint is on the anchor's ancestry |
| Prune keep window | `requiredKeepChainLength = 4096 + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + 512` (`BlockPruneService.java:48-49,67-77`); on 8-slot production chains = **4688**, while `pruneKeepChainLength` default = 8192 (`ServerConfiguration.java:275`). `FINALITY_WALK_STEPS` duplicates `EVER_FINALIZED_MAX_STEPS` and `MAX_ANCESTRY_WALK` | Define how the snapshot floor changes this validation and whether the three 4096 steps become one chain parameter; do not shrink the keep window before the fold floor is tested |
| Activation delay | `MAX_SEED_LOOKAHEAD = 4` (`StakeService.java:82`), activation = deposit epoch + 5 | Pending deposits in the activation window are state; snapshot must carry deposited/queued/activation state, and the cut should not land mid-transition without committing it |
| Churn/deferred transitions | `PosTransitionService` apply order `(position, hash)`, pending queues and `x_` markers (`postx`) | Snapshot must include pending transition state or choose a cut after queues drain; otherwise a replay from snapshot diverges from a full node |
| Slash/exit withdrawal delay | `WITHDRAWAL_DELAY_SLOTS = 8192` (`StakeService.java:69`); `withdrawalDelayEpochs = ceil(8192 / slotsPerEpoch)`. On 8-slot production chains this is **1024 epochs (~27.3 h at 12 s slots)**; the `WITHDRAWAL_DELAY_EPOCHS = 256` constant (`StakeService.java:67`) is the 32-slot value and must not be assumed | Unbonding/challenge window is a design input for snapshot age and long-range trust; ~27 h is much shorter than typical weak-subjectivity windows, so an explicit pinned anchor with the R3 freshness bound is mandatory |
| Inactivity leak | starts after finality delay >4 epochs; leak deltas/basis state (`leak`) | A leak-in-flight epoch is state; snapshot must include applied/pending leak state, and reset should not cut in the middle of an unreverted leak |
| Slot/chain epoch domain | wall-clock slot epoch uses fixed offset; chain epoch uses reward chainlength / slotsPerEpoch (`SlotService.prunePosState` comment at `SlotService.java:2270-2286`) | If an era rebase resets chainlength/slot numbering, signatures, `SlotData`, `BeaconCommitment`, RANDAO seeds and `NetworkParameters` need era/domain separation; B is deferred (R8) |
| Finality topology | current production topology puts 3-of-5 L0 stake (and 2-of-5 ORDER) on one host; losing that host leaves 3/5, which the strict `>2/3` rule does not accept (`fresh-reset-l0-order.md` §3.1) | A finalized-quorum snapshot cannot be produced while finality is stalled; snapshot QC inherits the strict-finality/topology risk. Resolve the topology or explicitly define the approved certificate before relying on snapshot cuts |
| Startup preflight | `ConsensusHistoryPreflight.audit` walks stored hashes and reads bytes (`ConsensusHistoryPreflight.java:59,70`), skipping blanked bodies (`:51-54,75-76`) | Pruning weakens the audit guarantee; apply R10 (archive report or explicit downgrade) |

Chain-length risks in plain terms:

- **Long-chain replay is not the only issue.** Hash/stake validators can stay
  consistent over a short chain, but after >4096-step ancestry segments,
  pruning or a reset breaks every read that assumes "walk to genesis". The
  snapshot floor must be a first-class chain fact before any pruning beyond
  the current byte-blanking `fullpruned` mode.
- **A reset changes the time/position domain.** Reward chainlength, chain
  epoch, slot epoch, RANDAO seed, election snapshots, finality windows and
  inactivity-leak epochs are all anchored in position. Whether an era keeps
  or restarts those counters must be specified and tested; B is deferred
  (R8).
- **Snapshot age is a security parameter.** With 8192 slots (~27 h at 12 s
  on 8-slot chains), a snapshot/checkpoint older than the unbonding/challenge
  window needs an external weak-subjectivity anchor (or a larger unbonding
  period); otherwise an old validator set could sign a competing history. The
  anchor is mandatory at every snapshot sync regardless of snapshot age
  (R2, R3).

## 13. Conditions for a safe reset (gate checklist)

### 13.1 For a node-local prune/snapshot bootstrap (Option A)

Phase 3a (`A-local-pre`) changes no wire format and no consensus verdict.
Phase 3b (compact floor/deeper pruning) and Phase 3c (A-sync root/QC/snapshot
sync) are consensus changes (R1, R12) and require explicit approval, a fresh
genesis and a coordinated-image decision. Do not start either below its gates:

- [ ] A finalized checkpoint exists and is beyond the retention/lookback
      windows; its state root is committed and has a valid quorum certificate
      (Phase 3c). The root is for state at that checkpoint C, not the tip,
      and deletion/`cleanUpDo` is bounded by finality (R11, R7).
- [ ] Snapshot sync has a mandatory pinned `TrustAnchor` bundle (R2, R3);
      missing/stale anchor refuses sync; `C == A` is required and `C != A`
      (both `C < A` and `C > A`) is refused. A forged-set and stale-anchor
      test exists; the anchor is documented as operator-trusted as finalized,
      `validatorSetRoot` is recomputed from the pinned set and matches, and
      all identity fields including `checkpointSlot` and versions are compared.
- [ ] `checkpointSlot` is read from the retained `blocks.slot` header/floor
      metadata, never from a pruned body; missing retained slot or floor
      metadata defers (R4, R5). A pruned-body selector test exists.
- [ ] The snapshot root is reproducible by at least two independent nodes
      (and by a full replay on a test store) at different cleanup stages;
      manifests/chunks match; no tampered/missing rows; R15 window predicates
      are identical in the root and cleanup paths.
- [ ] Every consensus reader (`AncestryFold`, finality/justification,
      election, leak, fork-choice) is snapshot-floor-aware and tested on a
      pruned store before any pruning job is enabled and terminates at a
      verified floor `C` (seeded `ancckpt` terminator, no pre-`C` bodies or
      `brfact` rows); the 200k confirmed-list cap and `cleanUpDo`
      finality/R15 bound are fixed (R1).
- [ ] Retention is >= max(attestation lookback, finality lag, bootstrap
      finality lag, leak windows, activation/churn, withdrawal/challenge
      window) plus margin; archive nodes and Kafka retention policy are
      agreed (R9).
- [ ] DB backup/export exists; pruning is batched, crash-safe and resumable;
      the floor ordering rule in R7 holds; rollback of the floor is impossible
      after commit, so the manifest/QC is retained.
- [ ] P2P advertises the real persisted pruned floor (dynamic, not static
      `p2p.prunedBelow=0`)/snapshot capability; peers never ask for a range
      below the floor and snapshot serving is rate/chunk-limited. Kafka
      cannot replay pre-floor blocks into a pruned module store (R9).
- [ ] Preflight policy (R10) is implemented: archive report verified or
      explicit operator downgrade recorded with warning/metric.
- [ ] No active reorg/quarantine around the checkpoint; finality is
      advancing; all nodes run the same image/config (no mixed mesh).

### 13.2 For a consensus era reset (Option B)

Option B is deferred (R8). Its gate checklist lives in
`plan/consensus-era-rebase.md`. Any future B work still requires explicit
user/operator approval and fresh genesis per `AGENTS.md`, one coordinated
image, no mixed old/new era nodes, and all the A gate conditions above.

### 13.3 Conditions that must forbid a reset

- finality stalled or two conflicting finalized checkpoints;
- state root divergence between validators/nodes, or an unreadable module
  snapshot;
- active deep reorg/quarantine or an in-flight leak/slash/exit withdrawal
  not accounted for in the state;
- pending bridge lock/mint/peg-out discrepancy, L0/L1 anchor mismatch, or
  unconfirmed control transactions;
- mixed images/configs/genesis/era/chain parameters, or Kafka consumer
  offsets not aligned (R9);
- no archive/backup of pre-reset state or no operator approval for a
  chain-identity change.

## 14. Can the process continue?

| Operation | Chain keeps processing? | Node/operator impact | Conditions |
|---|---|---|---|
| Local pruning of old bodies below finalized snapshot floor (A-local-pre/consensus) | **Yes** | Background job; no consensus pause; existing nodes keep producing/attesting | Snapshot floor in all readers; retention >= lookback windows; rollback floor is monotonic; 200k cap/cleanUpDo/P2P fixes; A-local-consensus requires approval/fresh genesis (R1) |
| New node snapshot sync + tail sync (A-sync) | **Yes, once fresh-genesis image is live** | New node joins from snapshot; peers continue | Mandatory pinned anchor (R2/R3); valid QC/root/manifest; fallback to full sync; peers advertise real floor |
| State root commitment at each epoch (A-sync) | **Yes, once shipped in a fresh-genesis coordinated image** | Validators compute/validate root of a finalized checkpoint at an epoch boundary; must not stall because computation is unbounded | Canonical encoding/root deterministic; state at checkpoint C; bounded/incremental computation; **wrong root is Invalid, missing/unreadable state defers** (R5); fresh genesis required (R12) |
| Consensus era rebase (B) | Deferred | Not part of this plan | `plan/consensus-era-rebase.md`, R8, explicit approval + fresh genesis |
| Current `prod-order-reset.sh` destructive reset | **No** | Stops containers, drops DB and Kafka, re-creates tokens with keys, re-stakes validators | Emergency/legacy only; replace history reduction with A |

Bottom line: **history reduction can be continuous with snapshot sync and
pruning (A)**. Option B is deferred to a separate design and is not a target
of this plan. The current operator script cannot be made continuous or
trust-minimized without first introducing A's deterministic checkpoint state
root, mandatory anchor, snapshot sync and coverage rules.

## 15. Risk matrix and recommended order

| Risk | Severity | Likelihood | Mitigation / decision |
|---|---|---|---|
| Long-range / weak-subjectivity attack on snapshot sync | High | Medium | Mandatory pinned `TrustAnchor` (R2, operator-trusted as finalized) with freshness `<= WITHDRAWAL_DELAY_SLOTS` (R3); `validatorSetRoot` recomputed from the pinned set; full equality incl. `checkpointSlot` and versions; `C == A` only in Phase 3c and `C != A` refused; future `C > A` needs an approved `AnchorChain` protocol; forged-set/stale-anchor tests; snapshot QC over the commitment |
| Pruning causes consensus divergence between nodes with different local retention | High | High if shipped early | Snapshot floor is consensus fact; all readers seeded at floor; two-store/pruned-node equivalence tests; default full mode until gate passes |
| State-root non-determinism/implementation bug | High | Medium | Canonical codecs + golden vectors + cross-store/cross-JVM tests; R15 deterministic root windows independent of cleanup progress; wall-clock columns excluded (`evm_receipt.inserttime`, `orderresult.inserttime`); retained `blocks.slot`; independent replay verifier; staged rollout |
| Finality stall / 3-of-5 host topology during reset | High | Medium/High with current topology | Snapshot only at certified finalized checkpoint; harden topology or define approved certificate before L0 use; abort on missing QC |
| Partial/broken state coverage silently losing orders/contract/stablecoin/etc. | Medium/High | Medium | Versioned per-module manifest; Appendix A explicit classes; unknown table/service/schema fails closed; migration tests and post-cut multisets |
| Snapshot/QC publication and peer trust | High | Medium | Quorum certificate, chain/era binding, chunk/manifest hash checks, multi-peer, rate limits, mandatory pinned anchor, forged-validator-set negative test |
| Wrong root vs missing local state handling | High | Medium | R5 table: wrong root/QC/anchor = Invalid/refuse; missing/unreadable local state = defer/retry; no partial writes; test both |
| State at old checkpoint C unavailable/divergent | High | High if root uses tip tables | Incremental authenticated tree or checkpoint copy; R15 deterministic root/cleanup windows from finalized `C`; bound `cleanUpDo`/pruning by finality; test at different cleanup stages and on pruned stores |
| 200k confirmed-list cap / unbounded cleanup | High | Certain on long chains | Phase 0.5/3b urgent fixes with regressions; cap change is consensus-read (R1) and needs approval + fresh genesis |
| 4x epoch/retention arithmetic error | Medium/High | Medium | Use per-network `slotsPerEpoch`; production is 8, withdrawal ~1024 epochs (~27 h), keep 4688; golden tests |
| Chain-length/replay/domain bug across era or reset counters | High | Low/Medium | Explicit era id/prev-era hash/domain separation if B is reopened (deferred); A keeps counters unchanged |
| Performance/liveness of computing state root/snapshot | Medium | Medium | Incremental/cached roots at epoch boundaries, bounded chunk work, benchmark; missing-root deferral rules; §8 targets |
| External breakage (bridge peg-out, L0 anchors, wallets, indexers) on era reset | High | Medium/High for B | Deferred with B; A's snapshot/import still requires deterministic pruned errors and wallet/indexer compatibility notes |
| Operator error / partial cut / data loss | High | Medium | Gate checklist, preflight/post-verify, backups, fail-closed abort, runbooks; snapshot import into staging with atomic swap; keep archive until verified |
| Kafka retention vs DB floor mismatch | High | Medium | R9: 3-day default recorded, offset bootstrap at floor, pre-floor replay suppression, fallback to snapshot/full sync, archive policy; fix stale helper comments |

Recommended order: **A-local-pre (Phase 0.5/3a), then A-local-consensus
(Phase 3b), then A-sync (Phase 3c)** with Phase 0.5 baseline and Phase 0
decisions first. All consensus-read and wire items share the explicit
approval/fresh-genesis gate (R1, R12). Option B is deferred and not in this
order (R8); its separate design and approval/fresh-genesis entry gate live in
`plan/consensus-era-rebase.md`. ORDER L1 is the safer first proving ground; L0
requires explicit approval and a fresh L0 genesis.

## 16. Review findings resolution (2026-12-27, revised 2026-12-28)

This revision incorporates
`plan/consensus-state-snapshot-history-compaction-review.md` and the
second-round criticisms C1-C12. The plan is still design-only. Status values:
`resolved (artifact)`, `partially addressed`, `open decision`,
`rejected (with rationale)`. `resolved (artifact)` always links a plan
section and a verification artifact; a resolved row with no artifact or test
is invalid. Evidence baseline:
`plan/verification/2026-12-27-plan-review/README.md` (commit `bfa404d11`, with
constants re-checked at review commit `3dfe81826`).

### 16.1 Original review findings

| Finding | Status | Plan location | Artifact / remaining gate |
|---|---|---|---|
| Review B1: snapshot is state at checkpoint C, not current tip; bound spent-output cleanup | resolved (artifact) | §4.0, R7, R11, Appendix B | `plan/verification/2026-12-27-plan-review/cleanup-inventory.md`; Phase 0 mechanism choice remains an open decision |
| Review B2: wrong root is `Invalid`; missing/unreadable state defers | resolved (artifact) | R5, §4.1 failure matrix, §9.7 | `plan/verification/2026-12-27-plan-review/README.md`; Phase 2 tests |
| Review B3: trust anchor must be external; forged validator set must fail | resolved (artifact) | R2, R3, §5.1, §9.8, §13.1 | `README.md` (anchor policy); Phase 2/3c negative tests |
| Review B4: split local floor (no wire change) from consensus/wire snapshot sync | resolved (artifact), revised by C1 | R1, §2, §5, §8 Phase 3a/3b/3c | `README.md`; C1 reclassifies the compact floor as consensus-read |
| Urgent: `MAX_CONFIRMED_BLOCKS=200_000` stops folds | resolved (artifact) | §3.1, §12, R1, Phase 3b | `README.md`; regression past the cap in Phase 3b; approval gate |
| Correction: 32 slots per epoch -> production 8 | resolved (artifact) | §3, §12 | `README.md` (`MainNetParams.java:67`) |
| Correction: withdrawal delay 256 -> 1024 epochs | resolved (artifact) | §12 | `README.md` (`StakeService.java:67,69`) |
| Correction: prune keep window 4688 | resolved (artifact) | §3, §12 | `README.md` (`BlockPruneService.java:48-49,67-77`) |
| Correction: `DROP DATABASE` is the only way to stop growth | resolved (artifact) | §1, §3 | `README.md` (`BlockPruneService`, `prunedHistoryUTXO`) |
| Correction: §3 item 4 partly stale (BranchFacts/CheckpointIndex allow body-free folds) | resolved (artifact) | §3, §4.4, §5.2 | `README.md`; missing compact authenticated floor is still Phase 3b |
| Correction: §5.2 confirmed anchors read `stake_deposits` + confirmation ledgers | resolved (artifact) | §4.4, §5.2 | `README.md`; carried rows listed in Appendix A |
| Correction: §15 "decisions in §10" -> §8 Phase 0 | resolved (artifact) | §8 Phase 0, §9 open decisions | `plan/verification/2026-12-27-plan-review/README.md`; this document §8/§9 |
| Gap 1: cheaper wire shape (epoch-boundary beacon commits latest finalized root on ancestry; budget ML-DSA QC) | resolved (artifact) | R4, R12, §4.1 (selector, v6 codec, digest, QC size formula) | `README.md`; Phase 2 tests |
| Gap 2: node-local columns excluded (`spendpending`, `spendpendingtime`); list included columns | resolved (artifact) | §4.0, Appendix A (columns column) | `coverage-manifest.md`; Phase 1 negative tests |
| Gap 3: pruning coverage only TRANSFER/BEACON; ORDER may shrink little | resolved (artifact) | §3, §5.3, Appendix A/B | `README.md`, `cleanup-inventory.md`; Phase 3b coverage policy |
| Gap 4: P2P floor is static (`p2p.prunedBelow=0`) | resolved (artifact) | §3.3, §5.3, R7, Phase 3a | `README.md`; dynamic re-advertise requirement |
| Gap 5: startup preflight re-parses bodies; pruning weakens it | resolved (artifact) | R10, §3, §5.3, §12 | `README.md`; preflight archive/downgrade policy |
| Gap 6: no baseline; Kafka unbounded-retention claim | resolved (artifact), fact corrected | §3.5, §5.3, §8 baseline, R9 | `README.md` (3-day `259200000` default and stale helper comments); baseline artifact required Phase 0.5 |
| Recommended order 1: reproduce/resolve 200k cap | resolved (artifact) | Phase 3b, R1 | `README.md`; regression test |
| Recommended order 2: measure table/Kafka sizes and `fullpruned` savings | resolved (artifact) | §8 baseline measurement task | Baseline artifact required Phase 0.5 |
| Recommended order 3: fix P2P floor and finality-bounded spent-output pruning | resolved (artifact) | §3.2/3.3, Appendix B, Phase 3a | `cleanup-inventory.md` |
| Recommended order 4: Phase 3a compact local floor, no wire change | rejected (with rationale) | R1, §2, §8 Phase 3b | Rejected as "no wire change": the compact floor changes a consensus-read path (`AncestryFold`/`AncestryCheckpointIndex`), so it moves behind the approval/fresh-genesis gate (C1). Operational A-local-pre remains genesis-free (Phase 3a). |
| Recommended order 5: resolve B1-B3 then specify root/snapshot sync for ORDER | resolved (artifact) | §4, §5, §8 Phase 1/2/3c | `README.md`; open decisions documented in §9 |
| Recommended order 6: drop Option B until need beyond history size appears | resolved (artifact) | R8, §6, §10, §15, `plan/consensus-era-rebase.md` | `plan/consensus-era-rebase.md` (deferred, with entry criteria); `README.md` |
| Housekeeping: `.gitignore` for snapshot dirs | resolved (artifact) | This section | `.gitignore:11-12` contains `helper/prod/order-reset-snapshots/` and `helper/prod/reset-snapshots/` at `bfa404d11` (not yet at review commit `3dfe81826`). Recorded in `README.md`. |
| Addendum 1: bridge/vault state missing from snapshot list | resolved (artifact) | §4, Appendix A (`vault`, `anchor`, `bridge_confirm`) | `coverage-manifest.md`; Phase 1/3c bridge tests |
| Addendum 2: `pos_state` service/key inventory absent | resolved (artifact) | Appendix A (all services), §4.4 | `coverage-manifest.md` |
| Addendum 3: no state-coverage matrix | resolved (artifact) | §4.3, Appendix A | `coverage-manifest.md` generated from all CREATE TABLE and service prefixes |
| Addendum 4: historical lookback window at floor missing | resolved (artifact) | §4.4, §5.2 | `coverage-manifest.md` (lookback-scoped rows); Phase 1 tests |
| Addendum 5: derived indexes and startup preflight open dependency | resolved (artifact) | R6, R10, Appendix A (`ancckpt` Derived, `settings` Node-local) | `coverage-manifest.md`, `README.md` |
| Addendum 6: sync/join and Kafka lifecycle | resolved (artifact) | §5.1 (readiness/inactive until caught up), §5.3, R9 | `README.md`; Phase 3c Kafka offset tests |
| Addendum 7: commitment details under-specified | resolved (artifact) | §4.2, R13 | This document; golden vector tests Phase 1 |
| Addendum 8: operational and external behaviour | resolved (artifact) | §5.3, §8, §13, Appendix B | `cleanup-inventory.md`; pruned RPC error tests Phase 3a/3c; snapshot serving limits/age policy |
| Addendum 9: validator and cross-chain continuity tests | resolved (artifact) | §8 Phase 1/2/3c and required-test list below | `README.md`; tests listed below |

### 16.2 Second-round criticisms C1-C12 and document quality

| Criticism | Status | Plan location | Artifact / note |
|---|---|---|---|
| C1: A-local contradicted approval rule for `MAX_CONFIRMED_BLOCKS` | resolved (artifact) | R1, §2, §3.1, §8 Phase 3a/3b, §13 | `README.md`; compact floor moved behind approval/fresh-genesis gate |
| C2: trust anchor under-defined/inconsistent ("at or before anchor", conditional wording) | resolved (artifact), scope narrowed by finding 8 | R2, R3, §5.1, §11, §12, §15 | `README.md`; anchor bundle, rotation, freshness; `C == A` only, `C != A` refused; future `C > A` requires an approved `AnchorChain` protocol |
| C3: commitment selector, QC sizing, codec and digest unspecified | resolved (artifact) | R4, R5, R12, §4.1 | `README.md`; selector algorithm, boundary mapping, v6 codec no v5 path, QC size formula |
| C4: FSS commitment/proof format missing | resolved (artifact), revised by fourth pass | R13, §4, §4.2 | `README.md`; body/id hashes, `prevCheckpoint` removed in the fourth pass, SMT leaf/absence proofs, chunk manifest |
| C5: `ancckpt`/`brfact`/`spend_index` double-classified; `settings` unclassified | resolved (artifact) | R6, §4.3, Appendix A | `coverage-manifest.md`: `ancckpt` Derived, `brfact`/`spend_index` Include, `settings` Node-local |
| C6: state-coverage manifest named but not delivered | resolved (artifact) | Appendix A, §4.3 | `coverage-manifest.md` generated from 47 CREATE TABLE names and all `pos_state` services |
| C7: Option B scope contradicts review and is not actionable | resolved (artifact) | R8, §2, §6, §10, §15, §16, `plan/consensus-era-rebase.md` | `plan/consensus-era-rebase.md` (separate document with entry criteria); A+B target withdrawn |
| C8: Kafka infinite-retention claim wrong | resolved (artifact) | R9, §3.5, §5.3 | `README.md` records 3-day default and stale helper comments |
| C9: cleanup inventory incomplete (`prunedClosedOrders` wall time, `prunedPriceTicker`, `BlockPruneService` persist ordering) | resolved (artifact) | Appendix B, R7 | `cleanup-inventory.md` lists every path and exception |
| C10: stale problem statement; P2P fix needs dynamic floor | resolved (artifact) | §1, §3.3, §5.3, R7 | `README.md`; re-advertise/reconnect path required |
| C11: pruning effect on `ConsensusHistoryPreflight` unaddressed | resolved (artifact) | R10, §3, §5.3, §12 | `README.md`; archive report or explicit downgrade |
| C12: acceptance criteria not measurable/executable | resolved (artifact) | §8 phase matrix, baseline commands and numeric targets | Phase matrix names exact scripts and evidence paths; baseline artifact required |
| Doc quality: duplicated urgent items caused stale claims | resolved (artifact) | Normative decision table R1-R13; sections reference IDs | `plan/verification/2026-12-27-plan-review/README.md`; this document R1-R13 |
| Doc quality: statuses "resolved" without artifacts | resolved (artifact) | §16 status values and artifact links | `plan/verification/2026-12-27-plan-review/README.md`; this document §16 |
| Doc quality: `.gitignore` housekeeping already satisfied | resolved (artifact) | §16.1 housekeeping row | `.gitignore:11-12`, `README.md` |
| Doc quality: phases lack deliverables/exit criteria/evidence; decided vs open mixed | resolved (artifact) | §8 matrix, §9 open decisions | Phase 0/0.5/1/2/3a/3b/3c gates; open decisions explicit |

### 16.3 Required regression tests (addendum 9)

Each test is named here and assigned to a phase in §8:

- restored validator duty/`attestation_guard_*` fails closed when a snapshot
  omits or corrupts guard state;
- RANDAO seed/withholding (`randao`) state survives snapshot import and
  selection/reveal matches full replay;
- bridge vault no-double-mint, peg-in replay protection and peg-out release
  after import (`vault`, `anchor`, `bridge_confirm`);
- Kafka offset bootstrap at the floor and no pre-floor replay into a pruned
  module store, including a new consumer group;
- every table/service in Appendix A is covered: an unclassified table,
  service, column or schema version fails closed, and every DDL column is
  classified (included/excluded/not-in-root) with no duplicate classes;
- stale/forged parameters digest, schema version and `snapshotRuleVersion`
  are refused;
- snapshot age beyond `WITHDRAWAL_DELAY_SLOTS`, missing anchor, stale anchor,
  forged validator set and `C != A` (both `C < A` and `C > A`) are refused;
- selector returns the latest finalized checkpoint strictly below `e`; a
  `chainlength` that is not a multiple of `slotsPerEpoch` must not select
  epoch `e` (test both multiple and non-multiple);
- snapshot QC signatures verify only over
  `snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" || snapshotCommitment)`,
  not over an existing beacon attestation; wrong message/bitmap/threshold is
  refused; `snapshotId` is identical for different valid QC signer subsets
  and independent of QC;
- `SlotData.snapshotCommitment` survives `copyWithoutProposerSignature()`
  and the v6 compact `encodeCompact`/`decodeCompact`, `proposerReveal`,
  `slotOf` and `canonicalizeWithZeroProposerSignature` paths, and changes
  `BeaconCommitment` and the parameter digest;
- `validatorSetRoot`/`lookbackRoot` appear only as `modules` entries covered
  by `stateRoot`; no duplicate top-level body fields exist;
- excluded node-local columns (`spendpending`, `spendpendingtime`,
  `spendpendingtxhash`, wall-clock `inserttime`/`inserted`/`createdtime`,
  surrogate `id` columns, md5 helpers) are absent from the root;
- `evm_receipt.inserttime` (writer `Utils.currentTimeSeconds()`,
  `ContractStoreBase.java:311`) and `orderresult.inserttime`
  (`record.getTime()`, `OrderPostgreSQLFullBlockStore.java:745`) are excluded
  from their leaves; included `matching.inserttime` (block time via
  `ServiceBaseOrder.java:228-238`/`OrderMatchingConfirmation.java:66`) and
  `contractresult.inserttime` (block time via `ContractEngine.java:130-134,213-215`)
  are reproducible across two stores;
- the FSS body has no `prevCheckpoint` field; two archives with different
  predecessor histories and different QC signer subsets produce the same
  body hash/id/commitment;
- the R15 root filter is identical across nodes at different cleanup stages
  and on a fresh snapshot import; deleted rows below `windowStart(C)` do not
  change the root; no Include row is pruned by wall clock;
- selector `checkpointSlot` comes from `blocks.slot`/floor metadata after the
  beacon body is blanked; missing slot/floor metadata defers and never
  commits `-1`;
- `TrustAnchor` validation recomputes `validatorSetRoot` from the pinned
  validator set (rejecting unsorted/duplicate/oversized sets), compares
  `checkpointSlot` and versions, and documents the operator-trusted-final
  assumption;
- Snapshot import seeds an `ancckpt` fold/floor terminator at `C`; a node with
  no bodies or `brfact` rows below `C` terminates `walkFacts` and
  `finalityOnAncestry` at `C` instead of walking to genesis;
- `SnapshotQC` canonical bitmap uses LSB-first bit `i` in byte `i/8`,
  padding bits rejected, signatures ordered by ascending validator index with
  the k-th signature mapped to the k-th set bit;
- `CasperService.pruneJustificationStatesBelow` and
  `SlotService.pruneLeakKeys`/`pruneAttestationKeys` use finalized-C windows
  and their documented exceptions (`delta_*`, `pending_*`/basis retention);
  `pruneLeakKeys` never deletes `delta_*` or pending basis rows;
- `prunedHistoryUTXO` deletes in one transaction (or a split retry never
  advances the floor): a crash after the outputs delete leaves an orphan
  `spend_index` row, never a spent output missing its index; retry converges;
- crash/disk-full during snapshot staging import and during prune leaves the
  live store retryable and the floor never ahead of deletions;
- `AncestryFold` regression past `MAX_CONFIRMED_BLOCKS` for validation and
  `AncestryCheckpointIndex` writes;
- pruned-vs-full node parity for ancestry, finality, election, leak and
  fork-choice in the retention window;
- preflight archive report present/downgrade warning and metric;
- deterministic pruned/deferred RPC/API errors below the floor;
- `SlotDataCodec` v5 is rejected and `SlotData.snapshotCommitment` is bound
  into `getMessageHash` and `BeaconCommitment` (via copy+codec, not
  `getMessageHash`).

### 16.4 Third review pass findings (2026-12-28)

All findings from the latest review are resolved in this revision. Evidence
and code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup evidence is in `coverage-manifest.md` and
`cleanup-inventory.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: FSS QC had no signing path and contradicted existing-attestations claim | resolved (artifact) | R14, §4.1, §5.1, §16.3 | Added dedicated snapshot vote message `snapshotVoteDigest` over `snapshotCommitment`, off-consensus signing duty, validation (anchor set, supermajority, bitmap, size cap); existing attestations certify only the boundary beacon's commitment, not the FSS QC. Tests named in §16.3; `latest-review-findings.md` |
| 2: selector did not enforce strict `C.epoch < e` | resolved (artifact) | R4, §4.1, §16.3 | Selector passes `e-1`/new `finalizedAnchorOnAncestryBelow`, requires `anchor.epoch < e`, and adds non-multiple-chainlength test; cites `CasperService.java:3246-3250` |
| 3: `snapshotId`/`prevCheckpoint` not canonical because `snapshotId` hashed QC | resolved (artifact), revised by fourth pass | R13, §4.1, §16.3 | `snapshotId = H("BIGT-FSS-ID-V1" || snapshotBodyHash)`, QC excluded; `prevCheckpoint` was removed from the signed body in the fourth pass (finding 3) because it was not deterministic; signer-subset test added |
| 4: `validatorSetRoot`/`lookbackRoot` both inside and outside `stateRoot` | resolved (artifact) | R13, §4 table, §4.1, §16.3 | Single arrangement: both are `modules` entries covered by `stateRoot`; no top-level body fields; commitment formula derives from `snapshotBodyHash` |
| 5: `SlotData` signing/parsing touchpoints incomplete | resolved (artifact) | R12, §4.1, §16.3 | Named `copyWithoutProposerSignature`, `encodeCompact`/`decodeCompact`, `proposerReveal`, `slotOf`, `canonicalizeWithZeroProposerSignature`; corrected claim that BeaconCommitment uses `toTransaction(copy)` not `getMessageHash()` |
| 6: coverage manifest class-level only, no per-table/service columns/keys | resolved (artifact) | §4.2, §4.3, Appendix A, `coverage-manifest.md` | Regenerated Appendix A/manifest with all 47 tables' DDL columns/types, leaf key, included value columns, excluded columns, and all 35 services' key patterns/value encodings; class refinements called out |
| 7: Appendix B B3 crash-order statement inverted | resolved (artifact) | Appendix B B3, `cleanup-inventory.md` | Requires one transaction (or split retry with floor not advancing); corrected crash outcome to orphan `spend_index` row, never spent output missing index |
| 8: `C > A` anchor verification chain still prose | resolved (artifact), `C > A` deferred/refused | R3, §5.1, §13.1, §15, §16.3 | Phase 3c accepts only `C == A`; `C != A` (including `C > A`) refused; future `C > A` requires separately specified/approved `AnchorChain` protocol and tests |
| Minor: §5.1 step 5 said reject ranges "above" the retained floor | resolved (artifact) | §5.1 step 5 | Corrected to reject peer ranges **below** the retained floor |

### 16.5 Fourth review pass findings (2026-12-28)

Findings from the latest review are dispositioned here. Evidence and code
citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup evidence is in `coverage-manifest.md` and
`cleanup-inventory.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: `evm_receipt.inserttime` wall-clock column in signed root | resolved (artifact) | Appendix A (`evm_receipt`), Appendix A.4, §8 Phase 1, §16.3 | Removed `inserttime` from the `evm_receipt` leaf (excluded; writer uses `Utils.currentTimeSeconds()`, `ContractStoreBase.java:311`). Checked other included `inserttime`: `matching` and `contractresult` use block time; `orderresult` producer is not proven block-time in-tree so its `inserttime` is also excluded. `coverage-manifest.md` |
| 2: selector `checkpointSlot` unavailable after pruning; `slotOf` returns `-1` | resolved (artifact) | R4, R5, §4.1, §5.2, §5.1 step 4, §8 Phase 2/3b, §16.3 | New retained `blocks.slot` header column (additive) and snapshot floor metadata record `checkpointSlot`; selector uses retained slot or defers on missing state; pruned-body selector test; never commits `-1`. §4.1 cites `SlotDataCodec.java:135-159` and `pruneBlockBytes` |
| 3: `prevCheckpoint` not a deterministic function of `C` | resolved (artifact) | R13, §4 table, §4.1, §16.3 | Removed `prevCheckpoint` from the signed FSS body; lineage is out of scope for `C == A` and deferred to any future `AnchorChain` protocol. Body/id/commitment derive only from deterministic fields |
| 4: state-at-C requirements conflict with cleanup and manifest include window | resolved (artifact) | R7, R15, §4.0, §4.2, §4.3, §4.4, Appendix A.4, Appendix B, §8 | R15 defines deterministic C-derived root windows (`W_confirmed`, `W_epoch`, `W_slot`) and the windowed Include set; root computation filters rows regardless of cleanup progress; cleanup uses the same predicate (including C-based `attestation` slot window); snapshot carries only filtered rows. Appendix A.4 + `coverage-manifest.md` |
| 5: anchor validity not verifiable as specified; missing slot/versions, no validator-set-root recompute | resolved (artifact) | R3, §5.1, §13.1, §15, §16.3 | Explicit operator-trusted-as-finalized trust model; anchor bundle gains `schemaVersion`/`ruleVersion`; equality includes `checkpointSlot` and all identity/version fields; `validatorSetRoot` recomputed from pinned sorted set; unsorted/duplicate/oversized rejected; negative tests |
| 6: `cleanUpDo` factual correction wrong (confirmed tip vs wall time) | resolved (artifact) | §3.2, §12, Appendix B B1/B2, `cleanup-inventory.md` | Restored accurate wording: `cleanUp` passes `getMaxConfirmedReward` (confirmed tip); `prunedClosedOrders` uses confirmed tip block time (not wall-clock), `prunedHistoryUTXO` uses confirmed tip `lastMiningRewardBlock - 500`; both must be rebound to finalized `C` per R15 |
| 7: snapshot-synced node cannot rebuild `ancckpt`; walk does not terminate | resolved (artifact) | R6, §4.4, §5.2, §5.1 step 4, §8 Phase 1/3b/3c, Appendix A.3, §16.3 | Snapshot import seeds a deterministic `ancckpt` fold/floor terminator at `C` derived from signed lookback state; `walkFacts`/`finalityOnAncestry` accept the verified floor; tests require termination without pre-`C` bodies/`brfact`. `ancckpt` stays Derived |
| 8: cleanup inventory omits `pruneJustificationStatesBelow` and `pruneLeakKeys` | resolved (artifact) | Appendix B B14/B15, B7/B7a, `cleanup-inventory.md` | Added `pruneJustificationStatesBelow` (`CasperService.java:5639-5665`, called `:5404`) and `pruneLeakKeys` (`SlotService.java:2436`, explicit `delta_*`/pending-basis retention exceptions) with bounds, exceptions and transaction notes; attestation prune row uses C-based slot window |
| 9: `plan/consensus-era-rebase.md` still promises `A -> C` verification | resolved (artifact) | `plan/consensus-era-rebase.md` entry criterion 1, §6/R8 | Updated to parent plan semantics: mandatory pinned anchor, `C == A` only, `C != A` (both `<` and `>`) refused; future `C > A` requires its own `AnchorChain` protocol; no `A -> C` chain promised |
| 10: snapshot QC bitmap/signature canonical ordering unspecified | resolved (artifact) | R14, §4.1 (canonical bitmap and signature order), §16.3 | Defined validator index order (raw pubkey sort), LSB-first bitmap bit mapping `i/8`, `i%8`, zero padding bits, signatures in ascending validator index mapping k-th signature to k-th set bit, and byte-identical re-encoding requirement |

## Appendix A. Complete state coverage manifest

Generated from every `CREATE TABLE`/`ALTER TABLE ADD COLUMN` in the store

modules (47 distinct tables) and every `pos_state` service used in main code

(35 services). Every name appears exactly once and every DDL column is

classified. Classes follow R6; `stateCoverageDigest` commits this class map

plus `schemaVersion`; an unknown table, service, column or schema version

fails closed. Source lines: `PostgreSQLFullBlockStore.java`,

`OrderPostgreSQLFullBlockStore.java`, `ContractStoreBase.java`,

`SocialGroupStore.java`, `NotificationStore.java`, and the service constants

in `bigt-ai-servercore`/`l1-order-server`.

The same generated manifest with class counts is

`plan/verification/2026-12-27-plan-review/coverage-manifest.md`.


### A.1 Canonical leaf rule

Leaf key = the listed key columns in order (big-endian fixed widths for

integers, raw bytes for BYTEA/hash columns, UTF-8 length-prefixed text).

`ROW_HASH` = `SHA256("BIGT-ROW-V1" || canonical(included columns))`. Leaf

value = canonical encoding (§4.2) of the listed included value columns in

DDL order; key columns are not repeated in the value. Excluded columns are

never in the root (node-local, wall-clock, pending or derived helpers).


### A.2 SQL tables

| Table | Defined at | Class | Leaf key | Included value columns (types) | Excluded / not in root | Notes |
|---|---|---|---|---|---|---|
| `access_grant` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `address` varchar(255), `createTime` bigint |  |
| `access_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `accessToken` varchar(255), `pubKey` TEXT, `refreshTime` bigint |  |
| `accountBalance` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | n/a | n/a | `id` SERIAL PRIMARY KEY, `address` varchar(255), `tokenid` TEXT, `coinvalue` BYTEA NOT NULL, `time` bigint, `lastblockhash` BYTEA NOT NULL, `address_tokenid_md5` UUID NOT NULL | View aggregate of outputs; rebuilt after import, never in the immutable root. |
| `actionadmission` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `txhash` BYTEA PRIMARY KEY, `owner` VARCHAR(16) NOT NULL, `inserttime` BIGINT NOT NULL, `blockhash` BYTEA | Mempool/action-admission lease; owner and inserttime are wall-clock and node-local. |
| `anchor` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockHash` | `chainId` varchar(255) NOT NULL, `eventId` varchar(255), `l1RewardHeadHash` varchar(255) NOT NULL, `l1Height` bigint NOT NULL, `confirmedRoot` varchar(255), `signatureHex` TEXT, `signatureHexList` TEXT, `spvProofHex` TEXT, `burnJson` TEXT, `confirmed` boolean NOT NULL DEFAULT false | none | Bridge anchor rows. |
| `attestation_votes` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash`, `pubkey`, `slot` | `weight` BIGINT NOT NULL | `id` SERIAL PRIMARY KEY, `inserted` TIMESTAMP DEFAULT CURRENT_TIMESTAMP, `pubkey_blockhash_md5` UUID NOT NULL | Persisted vote weights for finality lookback; inserted timestamp and md5 helper excluded. |
| `batchblock` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `inserttime` TIMESTAMP NOT NULL |  |
| `blocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `hash` | `height` bigint NOT NULL, `prevblockhash` BYTEA NOT NULL, `prevbranchblockhash` BYTEA NOT NULL, `blocktype` VARCHAR(50) NOT NULL, `chainlength` bigint NOT NULL, `confirmed` boolean NOT NULL, `solid` bigint NOT NULL, `confirmingbeacon` BYTEA, `slot` bigint NOT NULL DEFAULT -1 (new deterministic header column populated at admission from the signed SlotData; R4) | `block` BYTEA NOT NULL, `chainlengthlastupdate` bigint NOT NULL, `inserttime` bigint NOT NULL | Headers/metadata only; body bytes are optional archive/pruned data and never hashed into the state root. `slot` is the retained selector source; `-1` is never accepted as a valid selector slot (defer). |
| `chainblockqueue` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `chainlength` bigint NOT NULL, `orphan` boolean, `inserttime` bigint NOT NULL, `parent` BYTEA, `source` BYTEA, `qpriority` integer DEFAULT 1 |  |
| `contractevent` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | `blockhash`, `collectinghash` | `contracttokenid` TEXT NOT NULL, `targetcoinvalue` BYTEA, `targettokenid` TEXT, `beneficiaryaddress` varchar(255) NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | none |  |
| `contracteventcancel` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | `blockhash` | `eventblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | none |  |
| `contractresult` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | `blockhash` | `contracttokenid` TEXT NOT NULL, `contractresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL, `inserttime` bigint NOT NULL | none |  |
| `evm_receipt` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | `blockhash` | `contracttokenid` TEXT NOT NULL, `receipt` BYTEA NOT NULL | `inserttime` bigint NOT NULL (writer `Utils.currentTimeSeconds()`, `ContractStoreBase.java:311`; node-local, excluded from root) | EVM receipt per EVM transaction; EVM world state is in contractresult. |
| `lockobject` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `lockobjectid` varchar(255) NOT NULL, `locktime` bigint NOT NULL |  |
| `matching` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | ROW_HASH | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL | `id` SERIAL | Order matching event analytics; row key is content hash because id is SERIAL and not deterministic. |
| `matchingdaily` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | n/a | n/a | `id` SERIAL, `matchday` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `avgprice` __MONEY__ NOT NULL, `totalQuantity` __MONEY__ NOT NULL, `highprice` __MONEY__ NOT NULL, `lowprice` __MONEY__ NOT NULL, `open` __MONEY__ NOT NULL, `close` __MONEY__ NOT NULL, `matchinterval` varchar(255) NOT NULL, `inserttime` bigint NOT NULL | OHLC analytics derived from matching events. |
| `matchinglast` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | n/a | n/a | `id` SERIAL PRIMARY KEY, `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL, `token_basetoken_md5` UUID NOT NULL | Latest-price analytics derived from matching events. |
| `matchinglastday` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | n/a | n/a | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL | Daily summary derived from matching events. |
| `multisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `id` | `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `address` varchar(255), `blockhash` BYTEA NOT NULL, `sign` int NOT NULL | none |  |
| `multisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | ROW_HASH | `blockhash` BYTEA NOT NULL, `tokenid` TEXT NOT NULL, `address` varchar(255), `pubKeyHex` TEXT, `posIndex` int, `tokenHolder` int NOT NULL DEFAULT 0 | `id` SERIAL PRIMARY KEY |  |
| `myserverblocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `prevhash` BYTEA NOT NULL, `hash` BYTEA NOT NULL, `inserttime` bigint |  |
| `notification_delivery` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java` | Node-local | n/a | n/a | `id` BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, `subscriptionid` VARCHAR(64) NOT NULL, `txhash` VARCHAR(128) NOT NULL, `eventid` VARCHAR(64) NOT NULL, `event` VARCHAR(64) NOT NULL, `payload` TEXT NOT NULL, `state` VARCHAR(16) NOT NULL, `attempts` INTEGER NOT NULL, `nextattempt` BIGINT NOT NULL, `lasterror` VARCHAR(1024), `createdtime` BIGINT NOT NULL, `deliveredtime` BIGINT, `claimedat` BIGINT, `claimedby` VARCHAR(64) |  |
| `notification_nonce` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java` | Node-local | n/a | n/a | `nonce` VARCHAR(128) PRIMARY KEY, `createdtime` BIGINT NOT NULL |  |
| `notification_subscription` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java` | Node-local | n/a | n/a | `id` VARCHAR(64) PRIMARY KEY, `address` VARCHAR(255), `txhash` VARCHAR(128), `tokenid` VARCHAR(128), `callbackurl` VARCHAR(2048) NOT NULL, `event` VARCHAR(64) NOT NULL, `finality` VARCHAR(16) NOT NULL, `active` BOOLEAN NOT NULL, `consecutivefailures` INTEGER NOT NULL, `createdtime` BIGINT NOT NULL, `lastsuccesstime` BIGINT, `lastscannedtime` BIGINT, `cursorchainlength` BIGINT NOT NULL, `cursorhash` VARCHAR(128), `pubkey` TEXT NOT NULL |  |
| `ordercancel` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash` | `orderblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | none |  |
| `orderresult` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Include | `blockhash` | `orderresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL | `inserttime` bigint NOT NULL (writer `record.getTime()`, `OrderPostgreSQLFullBlockStore.java:745`; no in-tree main producer proves block time, so excluded from root) |  |
| `orders` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash`, `collectinghash` | `offercoinvalue` __MONEY__ NOT NULL, `offertokenid` TEXT, `targetcoinvalue` __MONEY__, `targettokenid` TEXT, `side` varchar(255), `beneficiaryaddress` TEXT, `beneficiarypubkey` BYTEA, `validToTime` bigint, `validFromTime` bigint, `orderbasetoken` TEXT, `tokendecimals` int, `price` __MONEY__, `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | none | Order book state; spent-order pruning is Appendix B. |
| `outputs` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `hash`, `outputindex`, `blockhash` | `coinvalue` BYTEA NOT NULL, `scriptbytes` BYTEA NOT NULL, `toaddress` varchar(255), `addresstargetable` bigint, `coinbase` boolean, `tokenid` TEXT, `fromaddress` varchar(255), `memo` TEXT, `minimumsign` bigint NOT NULL, `time` bigint, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `confirmed` boolean NOT NULL | `spendpending` boolean NOT NULL, `spendpendingtime` bigint, `spendpendingtxhash` BYTEA (ALTER TABLE in OrderPostgreSQLFullBlockStore) | Consensus UTXO fields; pending-spend columns are node-local and excluded. |
| `outputsmulti` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `hash`, `outputindex`, `toaddress` | (key alone) | none | Multisig output index tied to UTXO state. |
| `paymultisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `orderid` | `tokenid` TEXT NOT NULL, `toaddress` varchar(255) NOT NULL, `blockhash` BYTEA NOT NULL, `amount` BYTEA, `minsignnumber` bigint, `outputHashHex` varchar(255), `outputindex` bigint | none |  |
| `paymultisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | ROW_HASH | `orderid` varchar(255) NOT NULL, `pubKey` TEXT, `sign` int NOT NULL, `signIndex` int NOT NULL, `signInputData` BYTEA | `id` SERIAL PRIMARY KEY |  |
| `pos_state` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `service`, `key` | `value` BYTEA | `id` SERIAL PRIMARY KEY, `service_key_md5` UUID NOT NULL | Container; only Include services (A.2) are copied; Node-local/Derived services are not in the root. |
| `security_entitlement` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Include | `actionid`, `addresshash` | `address` TEXT, `amount` BYTEA NOT NULL, `proof` TEXT, `claimed` boolean NOT NULL DEFAULT false, `claimblockhash` BYTEA, `claimtxhash` BYTEA | none |  |
| `security_snapshot` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Include | `actionid` | `tokenid` TEXT NOT NULL, `recordchainlength` BIGINT NOT NULL, `blockhash` BYTEA, `holdercount` BIGINT NOT NULL, `totalamount` BYTEA NOT NULL, `merkleroot` TEXT NOT NULL, `registrarsignature` TEXT | `createdtime` BIGINT NOT NULL | createdtime is System.currentTimeMillis()/1000 (node-local) and excluded. |
| `settings` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `name` varchar(32) NOT NULL, `settingvalue` BYTEA |  |
| `social_group_members` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java` | Include | `group_id`, `member_hash` | `member_did` TEXT NOT NULL, `role` VARCHAR(8) NOT NULL DEFAULT 'member', `status` VARCHAR(16) NOT NULL DEFAULT 'active' | none | Module state when social module is selected; Drop if module is declared unselected. |
| `social_groups` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java` | Include | `group_id` | `owner_did` TEXT NOT NULL, `policy` VARCHAR(8) NOT NULL DEFAULT 'open' | none | Module state when social module is selected; Drop if module is declared unselected. |
| `spend_index` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `hash`, `outputindex`, `blockhash`, `confirmingbeacon` | `spenderblockhash` BYTEA NOT NULL, `confirmedchainlength` bigint NOT NULL | none | Same prune predicate as outputs; proves spent/absence and no resurrection. |
| `stake_bond_burns` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash`, `txhash`, `outputindex`, `burned_by` | `burned_at` bigint NOT NULL | none |  |
| `stake_bonds` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash`, `txhash`, `outputindex` | `pubkey` BYTEA NOT NULL, `amount` bigint NOT NULL, `activated_epoch` bigint NOT NULL DEFAULT -1, `burned_at` bigint DEFAULT NULL, `burned_by` bytea DEFAULT NULL | none |  |
| `stake_deposits` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `pubkey` | `amount` BIGINT NOT NULL, `withdrawal_credentials` BYTEA, `activated_epoch` BIGINT DEFAULT -1, `slashed` BOOLEAN DEFAULT FALSE, `exiting` BOOLEAN DEFAULT FALSE, `withdrawable_epoch` BIGINT DEFAULT -1, `blockhash` BYTEA, `txhash` BYTEA, `refund_lock` BOOLEAN DEFAULT FALSE, `randao_commitment` BYTEA | `id` SERIAL PRIMARY KEY, `pubkey_md5` UUID NOT NULL | Validator deposit/activation/slash/exit state; id and md5 helper excluded. |
| `subtangle_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `pubkey` | `userdataPubkey` varchar(255) NOT NULL, `status` varchar(255) NOT NULL | none | Chain-created permission state. |
| `tokens` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash` | `confirmed` boolean NOT NULL, `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `amount` BYTEA, `tokenname` varchar(100), `description` varchar(5000), `domainname` varchar(100), `signnumber` bigint NOT NULL, `tokentype` int, `tokenstop` boolean, `prevblockhash` BYTEA, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `tokenkeyvalues` BYTEA, `revoked` boolean, `language` char(2), `classification` varchar(255), `domainpredblockhash` varchar(255) NOT NULL, `decimals` int | none |  |
| `transactionstatus` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | n/a | n/a | `txhash` BYTEA NOT NULL, `status` varchar(20) NOT NULL, `blockhash` BYTEA, `chainlength` bigint, `address` varchar(64), `createdtime` bigint NOT NULL, `updatedtime` bigint NOT NULL |  |
| `txreward` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `blockhash` | `confirmed` boolean NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `prevblockhash` BYTEA NOT NULL, `chainlength` bigint NOT NULL | none | Reward/confirmation chain ledger. |
| `userdata` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | ROW_HASH | `blockhash` BYTEA NOT NULL, `dataclassname` varchar(255) NOT NULL, `data` BYTEA NOT NULL, `pubKey` TEXT, `blocktype` bigint | `id` SERIAL PRIMARY KEY | Chain-created user data; serial id excluded and content-hash row key used. |
| `vault` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | `chainId`, `utxoBlockHash`, `utxoIndex` | `pegInBlockHash` varchar(255), `amount` bigint NOT NULL, `tokenIdHex` TEXT, `ownerAddress` varchar(255), `spent` boolean NOT NULL DEFAULT false | none | Bridge vault rows (peg-in/replay/peg-out state). |

**Drop and retired names.** `multisignby` and `tipsqueue` appear only in the
legacy `DROP TABLE` list (`DatabaseFullBlockStoreBase.java:102,123`), are not
created by current DDL, and are Drop if ever found. A module table on a chain
where that module is declared not selected is covered by the signed
module-selection manifest as Drop; no silent absence is allowed.


### A.3 `pos_state` services

| Service | Class | Key patterns | Value encoding | Notes |
|---|---|---|---|---|
| `ancckpt` | Derived-recompute | `idx_<beaconHex>`, `fold_<beaconHex>`, `osum_<beaconHex>` | UTF-8 text index/fold/outcome summary (`AncestryCheckpointIndex.java:39-41,79,87`) | Best-effort cache; write failures debug-skipped, cleared on unwind; never in root. Snapshot import MUST seed a deterministic floor terminator at `C` (`fold_<C>`/floor marker) derived from the imported signed lookback state; `walkFacts`/`finalityOnAncestry` terminate at the verified floor and never walk below `C` over missing bodies/brfact |
| `brfact` | Include | `b_<beaconHex>`, `a_<blockHex>`, `xn_<blockHex>`, `xi_<pubkeyHex>:<nonce>:<blockHex>`, `ti_<blockHex>`, `tx_<sha256(identity)>_<blockHex>` | fact/action/nonce text or 32-byte block hash bytes (`BranchFacts.java:42,92-95,101,384,387`) | Consensus branch facts and lifecycle facts |
| `postx` | Include | `x_<blockHex>`, `b_<beaconHex>_<blockHex>`, `p_<confirmingBeaconHex>_<blockHex>` | kind UTF-8 (`BLOCKTYPE[\|applyEpoch]`); pending = 89-byte binary 3×i64 + 2×32-byte hash + boolean byte (legacy 80 bytes) (`PosTransitionService.java:51,59,725,1103,1349`) | Pending/deferred transitions and `x_` applied markers |
| `valkey` | Include | `<hex160(sha256hash160(pubkey))>` | raw ML-DSA validator pubkey bytes (2592) (`ValidatorPubkeyStore.java:39-48`) | Compact-beacon pubkey lookup; rebuildable from included stake rows but carried for decode |
| `ordersettle` | Include | `<beaconHashHex>` (`beacon.toString()`) | concatenated sorted 32-byte reference hashes (`ServiceBaseOrder.java:82,151,200-213`) | Module: orders settlement references |
| `posslash_ev` | Include | `a_<evidenceHex>`, `a_b_<beaconHex>_<evidenceHex>`, `c_<evidenceHex>_<blockHash>`, `v_<pubkeyHex>_<blockHash>` | applied/candidate/validator marker = 32-byte block hash bytes (`StakeService.java:4606-4612,5591-5622,6115-6143`) | Slash evidence ownership/applied markers |
| `posslash` | Include | `<pubkeyHex>` | UTF-8 `<position>[:<generation>]` (`StakeService.java:2850,2859,2120`) | Earliest slash position ledger |
| `slashout` | Include | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 pipe-separated outcome fields (`StakeService.java:5343,5425-5445`) | Per-confirming-block slash outcome |
| `slashprogress` | Include | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 `seized\|penalty\|minted` (`StakeService.java:5979-5998,6032`) | Resume record for deferred slash mint |
| `slash` | Include | `attv_<pubkeyHex>_<slot>_<targetEpoch>_<targetCheckpoint>` | UTF-8 pipe-separated serialized AttestationData (`SlashingService.java:52,234-256,289`) | Persisted equivocation votes |
| `slotmap` | Include | `beacon_<slot>` | 32-byte beacon hash bytes (`ServiceVerifyReward.java:255,413,1293`) | Lookback-scoped per-slot confirmed beacon marker |
| `stakeact` | Include | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 activation epoch decimal (`StakeService.java:1356-1374,1524,1648-1650`) | Churn-adjusted activation fact |
| `stakeconf` | Include | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 confirming chainlength decimal (`StakeService.java:1347-1358,1583,1654`) | Per-branch confirmation ledger |
| `pospreimg` | Include | `<hex(blockHash)>` | UTF-8 `slashed\|exiting\|withdrawableEpoch` (`StakeService.java:7505-7547`) | Exact lifecycle pre-image for unwind |
| `withdraw` | Include | `cursor`, `rel_<epoch>`, `relb_<branchKey>_<epoch>`, `brel_<pubkeyHex>:<generationHex>:<anchorHash>`, `wrel_<beaconHex>_<pubkeyHex>`, `bondrel_<blockHash>_<txHash>_<index>`, `wep_<beaconHex>_<epoch>` | empty marker, UTF-8 epoch/CSV, `v2\|...` pipe fields, UTF-8 release epoch (`StakeService.java:95-106,2356,3137-3145,7790-8060,8840-8870`) | Lookback-scoped withdrawal/churn release state |
| `randao` | Include | `fseed`, `fsep`, `withheld_<010d boundaryEpoch>_<pubkeyHex>` | `fseed` 32-byte finalized checkpoint hash; `fsep` UTF-8 epoch; withholding marker UTF-8 `empty`/`invalid` (`RandaoService.java:100-101,143-150,532-534,620-635`) | Selection seed and withholding evidence |
| `stake_bonds` | Include | `seeded_at_epoch` | UTF-8 activation epoch marker (`StakeService.java:2141-2188`) | Bond-set seeding marker |
| `bridge_confirm` | Include | `c\|<beaconHex>`, `cs2\|<beaconHex>`, legacy `cs\|<beaconHex>` | binary framed int/count/32-byte hashes (`BridgeLightClientCommitments.java:54-69,285-305,405-432`) | Confirmed-reference delta and cumulative snapshot |
| `consensusinvalid` | Include | `<blockHash>\|<prevRewardHash>\|<chainlength>` | UTF-8 `wire=<artifactKey>;reason=<reason>` (`BlockStoreService.java:1196,1206-1230`) | Context-bound consensus-invalid verdict |
| `posexit` | Include | `<pubkeyHex>` | UTF-8 `<position>[:<generation>]` (`StakeService.java:2900,2907-2916,2120`) | Earliest exit position ledger |
| `exitnonce` | Include | `<pubkeyHex>:<nonce>` | 32-byte block hash bytes (`StakeService.java:295,7608,7704`) | Per-validator exit nonce binding |
| `casper` | Include | `ckpt_<epoch>`, `vote_<vkey>`, `src_<vkey>`, `tgt_<vkey>`, `beacon_<vkey>`, `evotes_<vkey>`, `eq_<010d epoch>_<vkey>`, `ceq_<010d epoch>_[<anchor>_]<vkey>`, `jstate_<epoch>_<freeze>` | UTF-8 checkpoint `hash,justified,finalized`; BigInteger slot bytes; 32-byte hashes; UTF-8 `epoch:target:source;...`; UTF-8 `chain` marker; UTF-8 justification `freeze,csv` (`CasperService.java:752,1993-2002,2272,2315-2331,5580-5595`) | Finality/justification lookback and equivocation markers |
| `leak` | Include | `pending_<epoch>`, `leakb_<epoch>`, `owner_<boundaryHash>`, `delta_<epoch>_<pubkey>`, `done_<epoch>_<pubkey>`, `revert_<...>`, `brevert_<epoch>_<pubkey>`, `base_<epoch>_<boundaryHash>`, `baseupto_<epoch>_<boundaryHash>`, `applied_epoch_<epoch>`, `cover_<epoch>`, `fstate_<epoch>_<freeze>`, `leakburn_<blockHash>_<txHash>_<index>` | boundary hash 32 bytes; markers `{1}`; UTF-8 epochs/fields; leak record binary `encodeLeakRecord`; UTF-8 `pubkey\|amount\|position` (`CasperService.java:3605-3650,3776-3985,4005-4085,4495-4505,6483-6492`) | In-flight inactivity leak state; hard-forked at the cut |
| `refout` | Include | `sum\|<beaconHex>`, `<beaconHex>\|<W\|L>\|<keyHash>\|<blockHash>` | framed UTF-8 summary `B\|1\n...E\|<sha256>\n`; 32-byte block hash (`ReferenceVerdicts.java:617-627,940-970,1018-1026`) | Branch-indexed deterministic reference outcomes |
| `payoutscan` | Derived-recompute | `<chainId>:<startResultHash>:<contractid>:<beneficiaryLower>` | 32-byte cursor hash (ZERO_HASH = complete) or absent (`PredictionContractExecutor.java:1611-1636`) | Payout scan progress cursor; rebuildable from included contract events; never in root |
| `reject` | Node-local | `<hex(sha256.twice(wireBytes))>` | UTF-8 reason (`BlockStoreService.java:1191,1198,1346-1373`) | Exact-wire admission rejection cache; deterministic revalidation still rejects |
| `genseed` | Include | `<stakeBlockHash>`, `p_<pubkeyHex>` | UTF-8 seed amount; UTF-8 `<amount>\|<stakeBlockHash>` (`StakeService.java:453-467`) | Genesis seed replacement state |
| `duty` | Include | `proposed_slot`, `attested`, `attestation_guard_<sha256(pubkey)>`, `bridge_sidecar_<sha256(pubkey)>_<chainIdHex>_<targetEpoch>` | UTF-8 slot/text; JSON AttestationData; UTF-8 bridge digest (`ValidatorDutyService.java:215-295,562,604-686,1217-1232`) | Slashing-protection / duty guard; must be carried |
| `posvalidators` | Include | `validators_<epoch>`, `validators_<epoch>_<boundaryBeacon>_chain`, legacy `validators_<epoch>_<boundaryBeacon>` | UTF-8 `;`-joined `pubkeyHex:amount:blockHashHex:randaoCommitmentHex:leaseEndEpoch` (`SlotService.java:982-988,1056-1075,1182-1191`) | Lookback-scoped election validator snapshots |
| `pos` | Include | `slotsight_<slot>`, `usedslot_<slot>` (legacy/pruned range) | UTF-8 comma-joined block hash hex sightings (`StakeService.java:4947-4970`; `SlotService.java:2303-2304`) | Lookback-scoped proposal sighting/slot bindings |
| `attestation` | Include | `att_<020d slot>_<pubkeyHex>` | JSON AttestationData (`CasperService.java:2691-2720`) | Full signed attestations for lookback/embedding |
| `fee` | Include | `<chainId>` | BigInteger.toByteArray() of chain fee surplus (`BlockSaveService.java:500-505`) | Consensus fee accounting state |
| `genesis` | Derived-recompute | `validators_digest` | UTF-8 genesis-validator-set digest (`GenesisValidatorSeeds.java:157,190,242`) | Validated against configured seeds at startup |
| `chainlen` | Derived-recompute | `cl_<chainlength>` | 32-byte beacon hash marker (`ServiceVerifyReward.java:538-541,1301-1302`) | One-confirmed-beacon-per-chainlength marker; rebuilt from headers/lookback |
| `prune` | Node-local | `blocks` | 8-byte big-endian chainlength floor (`BlockPruneService.java:34-35,146,188-191`) | Floor carried in snapshot header, not in state root |

### A.4 Deterministic root window at checkpoint C (R15)

All constants are protocol constants derived from chain parameters and the
`slotsPerEpoch` of the network, never from node-local retention config or the
wall clock (local retention may keep more rows, but the root filter ignores
them):

If `FINALITY_WALK_STEPS` or `PRUNE_KEEP_MARGIN` remain server configuration in
the implementation, Phase 1 MUST move their values into chain parameters or
fix them in `snapshotRuleVersion` so every node computes the same root
predicate; a per-node retention config must never alter the root.

- `W_confirmed = FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN`
  (= 4688 chainlengths at production 8 slots).
- `W_epoch = ATTESTATION_LOOKBACK_EPOCHS + BOOTSTRAP_FINALITY_LAG_EPOCHS + 1`
  (= 15).
- `W_slot = W_epoch * slotsPerEpoch` (= 120 slots at 8 slots).
- `E_chain(C) = C.checkpointEpoch`; `E_slot(C) = C.checkpointSlot / slotsPerEpoch`.
- `C.cl = C.checkpointChainlength`, `C.slot = C.checkpointSlot`.

For a windowed row, `position(row)` is computed from the key or from the
confirmed block header referenced by the key (`blocks` header retained;
missing/unreadable header = defer, never a guessed filter). The root at `C`
includes the row iff its window predicate below is true; cleanup deletes only
rows for which the same predicate is false (and never unspent/full-state
rows). Every Include table/service not listed here is full-state.

| Table / service | Position function | Root window at C | Cleanup bound / exception |
|---|---|---|---|
| `outputs` | unspent rows: full-state; spent rows: spender block chainlength (`spenderblockhash` header) | unspent always included; spent included iff `spender.cl >= C.cl - W_confirmed` | delete spent rows only with `spender.cl < C.cl - W_confirmed` (same predicate as `spend_index`); never delete unspent |
| `spend_index` | spender block chainlength / `confirmedchainlength` | `confirmedchainlength >= C.cl - W_confirmed` (and spender header in the same range) | delete with the same predicate as spent `outputs`; one transaction with `outputs` (B3) |
| `orders` (spent rows only) | spender block chainlength (`spenderblockhash`) | unspent always included; spent included iff `spender.cl >= C.cl - W_confirmed` | delete spent orders below `C.cl - W_confirmed`; never unspent; no block-time-only predicate |
| `posvalidators` | wall-clock epoch parsed from `validators_<epoch>[_...]` | `epoch >= E_slot(C) - W_epoch` | delete `< E_slot(C) - W_epoch` |
| `pos` | slot parsed from `usedslot_<slot>` / `slotsight_<slot>` | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot` |
| `slotmap` | slot parsed from `beacon_<slot>` | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot` |
| `attestation` | slot parsed from `att_<020d slot>_<pubkey>` | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot`; current wall-clock `getCurrentSlot()` is replaced by `C.slot` |
| `casper` epoch-keyed prefixes (`ckpt_`, `eq_`, `ceq_`, `jstate_`) | chain epoch parsed from key | `epoch >= E_chain(C) - W_epoch` | delete `< E_chain(C) - W_epoch`; other `casper` keys full-state |
| `withdraw` epoch-keyed keys (`rel_`, `relb_`, `wep_`) and block-keyed keys (`brel_`, `wrel_`, `bondrel_`) | chain epoch from key or block chainlength via `blocks` | epoch `>= E_chain(C) - W_epoch` or block chainlength `>= C.cl - W_confirmed`; `cursor` full-state | delete below the same boundary; never delete `cursor` |
| `leak` epoch-keyed keys (`pending_`, `leakb_`, `delta_`, `done_`, `revert_`, `brevert_`, `base_`, `baseupto_`, `applied_epoch_`, `cover_`, `fstate_`) and block-keyed `owner_`/`leakburn_` | chain epoch from key or block chainlength via `blocks` | epoch `>= E_chain(C) - W_epoch` or block chainlength `>= C.cl - W_confirmed` | delete below the same boundary EXCEPT `delta_*` (always retained while reachable) and `pending_<epoch>` plus its basis rows while the pending marker exists (SlotService.pruneLeakKeys exceptions, B15) |

All other Include tables/services (including `blocks`, `stake_deposits`,
`stake_bonds`, `stake_bond_burns`, `tokens`, `vault`, `anchor`, `txreward`,
`brfact`, `matching` while `prunedPriceTicker` stays disabled, contract/order/
security/social state, and non-pruned `pos_state` services) are full-state:
the root includes every row and no cleanup path may delete them.


## Appendix B. Cleanup and retention matrix

Every delete/prune/update path in `BlockStoreService`,
`DatabaseFullBlockStore` and `BlockPruneService`, plus the other history
pruners found in the tree. Rule R7 applies: either a finalized-checkpoint
bound (using the R15 window at the finalized `C`) or an explicit exception.
The code currently uses the **confirmed tip** (`cleanUp` passes
`getMaxConfirmedReward`) and the confirmed tip block's time and
`lastMiningRewardBlock - 500`; both are confirmed-tip-relative, not wall-clock
and not finality-bounded.

| # | Method / path | Location | Current predicate/bound | Required bound or exception | Transaction / crash / concurrency rule |
|---|---|---|---|---|---|
| B1 | `BlockStoreService.cleanUpDo` | `BlockStoreService.java:4467-4479` | `cleanUp` passes `getMaxConfirmedReward` (confirmed tip, `:4462-4464`); calls `prunedClosedOrders(rewardblock.getTimeSeconds())` (confirmed tip block time, `:4471`) and `prunedHistoryUTXO(rewardblock.getLastMiningRewardBlock() - 500)` (`:4474-4476`); no finality bound; `prunedPriceTicker` call commented (`:4477-4478`) | Replace both arguments with the R15 finalized-`C` window (`C.cl - W_confirmed` for spent outputs/spend_index/orders); never use the confirmed tip or block time. Exception: none | Batched `LIMIT`; each batch a transaction; idempotent on retry; never delete at/above the R15 window boundary; run under the existing chain lock or a dedicated prune lock so readers never observe a floor ahead of deletions |
| B2 | `DatabaseFullBlockStore.prunedClosedOrders` | `DatabaseFullBlockStore.java:1644-1657` | `DELETE FROM orders WHERE blockhash IN (SELECT ... WHERE spent = true AND validToTime < beforetime - 100 * ORDER_TIMEOUT_MAX LIMIT 1000)`; `beforetime` is the confirmed tip block's time (not wall-clock) | Bound by finalized checkpoint/R15 window (`spender.cl < C.cl - W_confirmed`); block time may not be the primary bound. Exception: none | Batch limit 1000, retry idempotent; do not delete unspent orders; floor/order deletion ordering follows R7 |
| B3 | `DatabaseFullBlockStore.prunedHistoryUTXO` | `DatabaseFullBlockStore.java:1694-1720` | Deletes spent `outputs` first (`:1696-1703`) then matching `spend_index` (`:1707-1714`) for `spenderblockhash` chainlength < `maxRewardblock` (currently confirmed tip `lastMiningRewardBlock - 500`) | `maxRewardblock` = `C.cl - W_confirmed` (R15), never above finalized `C`; same predicate on both tables so they never diverge. Exception: none | Both deletes in **one PostgreSQL transaction** (same connection, `autoCommit=false`, delete outputs then spend_index, commit). If a split retry is unavoidable, the floor must not advance between the two deletes and the retry must complete both with the same predicate; a crash after the outputs delete leaves an orphan `spend_index` row (the retry removes it), never a spent `outputs` row missing its `spend_index`. Idempotent |
| B4 | `DatabaseFullBlockStore.prunedPriceTicker` | `DatabaseFullBlockStore.java:1722-1750` | `DELETE FROM matching WHERE inserttime < min(beforetime, now - 60 days) LIMIT 1000`; currently disabled (call commented at `BlockStoreService.java:4477-4478`); `matching` is full-state in the root | Keep **disabled**; enabling it requires a deterministic root filter first (explicit exception not permitted on snapshot/root nodes). Exception: disabled legacy analytics path | If ever enabled outside root nodes, batch limit 1000 and same crash/retry rules as B2; never on a node that computes/verifies snapshot roots |
| B5 | `DatabaseFullBlockStore.pruneBlockBytes` | `DatabaseFullBlockStore.java:1663-1675` | `UPDATE blocks SET block = '' WHERE chainlength >= ? AND chainlength < ? AND confirmed = true AND blocktype IN (TRANSFER, BEACON) AND octet_length(block) > 0` | Floor-bound by finalized checkpoint minus keep window; extend body types only after each reader is proven floor-aware (Phase 3b). Exception: headers/metadata are never blanked | Update only rows below the target floor; idempotent via `octet_length(block) > 0`; must commit with floor ordering per B6 |
| B6 | `BlockPruneService.pruneStep` / floor persist | `BlockPruneService.java:126-149` (`STEP=100` at `:52`, floor key `prune/blocks` at `:34-35`) | `target = finalizedChainLength - keep`; pending leak cap (`:138`); `from = prunedChainLength` (`:140`); `to = min(target, from + STEP)`; calls `pruneBlockBytes` (`:145`) then `savePosState` (`:146`) in separate statements | Keep finalized target/leak cap; fix so floor is persisted in the same transaction as the byte update or **before** the byte blanking. Exception: none | Floor semantics: "below floor may be absent". A crash after floor persist and before bytes only over-advertises absence (conservative, retry prunes bytes). A crash after bytes and before floor is forbidden. Concurrent readers must re-check the floor and handle `PrunedAncestryException`; never move floor backwards |
| B7 | `SlotService.prunePosState` | `SlotService.java:2287-2324` | Wall-clock floor (`getCurrentEpoch() - ATTESTATION_LOOKBACK_EPOCHS`) for `posvalidators`, `pos`, `slotmap`; chain floor (finalized epoch minus 1) for `chainlen`, `casper`, `withdraw`, `leak`; plus `attestation` prune (`:2339`) | Replace wall floor with R15 C-derived windows (`E_slot(C)` for `posvalidators`, `C.slot - W_slot` for `pos`/`slotmap`, `C.cl`/`E_chain(C)` for chain-domain rows); `posvalidators`, `slotmap` and `pos` are Include, so their prune floor is the R15 boundary and deletion must use the same predicate as Appendix A.4. Exception: none for Include rows | Floor monotonic; deletion by key range; must not delete rows inside the R15 window needed by `AncestryFold`, election lag, finality or leak |
| B7a | `SlotService.pruneAttestationKeys` | `SlotService.java:2339-...` | Uses wall-clock `getCurrentSlot()` (`:2340`) minus `attestationLookbackSlots`; `attestation` is Include; optional bridge `retainFromSlot` may lower floor conservatively | Bound by `C.slot - W_slot` derived from the finalized checkpoint, not `getCurrentSlot()`; bridge retention hook may conservatively lower the floor (keep more), never raise it. Exception: none for Include rows | Delete only below the floor; never delete rows in the lookback needed by finality/embedding; idempotent key-range delete; floor monotonic |
| B8 | `CasperService.pruneEquivocationState` / `pruneCheckpointsBelow` | `CasperService.java:2612-2630,1093-1098` | Removes in-memory and `casper` equivocator keys below floor; checkpoints map below floor | Floor must be <= finalized epoch minus one epoch slack; exception: none | In-memory map and pos_state rows kept consistent; never prune a checkpoint needed for justification lookback |
| B9 | `NotificationStore.pruneNonces` / subscription delete | `NotificationStore.java:439-447,276` | Deletes nonces by wall time; subscription delete by user action | Node-local explicit exception (external notification state, excluded from root) | No consensus impact; reinitialize on import |
| B10 | Unwind/unconfirm rollback deletes | `DatabaseFullBlockStoreBase.java:395,547,2864,3036,3069`; `DatabaseFullBlockStore.java:2087,2139,3513,3835,3855,3937,3950,3963,5144,5145,5489-5520`; `OrderPostgreSQLFullBlockStore.java:250`; `AncestryCheckpointIndex.java:389-399`; `ReferenceVerdicts.java:1356-1362`; `BridgeLightClientCommitments.java:318-322`; `PosTransitionService.java:309,632,668,762,814`; `StakeService.java:1707-1708,4114,4165,6195-6207,7565,7706,8754` | Rollback/unconfirm of an unfinalized branch: deletes outputs/spend_index/vault/stake/pos_state rows at or above the branch being unwound | Explicit exception: branch rollback only. Finality rule must refuse to unwind at or below the finalized checkpoint | Transactional with the unconfirm batch; idempotent; never reaches below finalized `C` |
| B11 | `PostgreSQLFullBlockStore.DEDUPE_OUTPUTS_SQL` | `PostgreSQLFullBlockStore.java:486` | Dedupe duplicate output rows during save | Explicit exception: idempotent write cleanup, not history pruning | Must not delete a distinct outpoint; deterministic survivor selection; never below finalized checkpoint semantics affected |
| B12 | Kafka purge / retention | `helper/prod/kafka/prod-kafka.sh:627-648` (purge), `:95-97,519,528-532` (3-day default), `:553-560` (`cmd_check`); reset callers `prod-order.sh`/`prod-social.sh`/`prod.sh` | `kafka-topics --delete` + recreate on operator reset; runtime retention 259200000 ms | Operator reset is legacy/emergency explicit exception (R9). Runtime pruning must not rely on Kafka as archive; node floor/offset bootstrap at `prune/blocks` per R9 | Purge is fail-closed (broker/controller check in `cmd_check`); never run on a live node as routine pruning; record offsets/floor mapping in the operator evidence |
| B13 | `prod-order-reset.sh` / `prod.sh reset` destructive reset | `helper/prod/prod-order.sh`, `helper/prod/prod.sh` | Stops containers, drops DB, purges Kafka, recreates tokens with issuer keys | Explicit exception: legacy/emergency only; retire after A replacement runbooks pass | Requires explicit operator approval and go/no-go gates; not part of runtime history reduction |
| B14 | `CasperService.pruneJustificationStatesBelow` | `CasperService.java:5639-5665` (called at `:5404` from vote-fold finality state) | Deletes `casper` `jstate_<epoch>_<freeze>` rows below `pruneFloor = min(frozenEpoch, finalizedEpoch - JUSTIFICATION_INCLUSION_WINDOW_EPOCHS - 1)`; `finalizedEpoch` comes from `highestPersistedFinalizedEpoch` (node-local persisted rows) | Bound by finalized `C`: use `E_chain(C)`/`C.epoch` (not a node-local highest-persisted scan), floor `<= E_chain(C) - W_epoch` consistent with Appendix A.4; malformed keys left for reader ignore. Exception: none for Include rows | Delete by key prefix; idempotent; never delete a justification state needed for inclusion lookback; keep `jstate_` inside the R15 window |
| B15 | `SlotService.pruneLeakKeys` | `SlotService.java:2436-...` (called at `:2322`) | Deletes `leak` epoch rows below `chainFloor`; **explicitly skips** `delta_*` and retains `pending_<epoch>` plus its basis rows while pending | Bound by `E_chain(C) - W_epoch` (Appendix A.4), not a local floor. Explicit exceptions: never delete `delta_*` (still subtracted by every reachable anchor at/after its epoch), never delete `pending_*` or a basis snapshot for an epoch with a pending marker. Exception: none otherwise | Key-by-key check for pending marker; idempotent; deletion only below the R15 boundary; retry converges; never prune inside the lookback/leak window |
