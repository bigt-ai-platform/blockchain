# Consensus state snapshots, history compaction and prod-reset integration

**Status: plan only. No code, no running-chain change.**
Date: 2026-12-23. Revised: 2026-12-27 (second review pass).
Review baseline: `plan/consensus-state-snapshot-history-compaction-review.md` inspected
`3dfe81826` (2026-12-23). This revision is fact-checked against
`bfa404d11` (2026-12-27) and the cited constants were re-checked at
`3dfe81826`; the evidence is in
`plan/verification/2026-12-27-plan-review/README.md`.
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
| R3 | **Anchor validity and freshness.** Valid iff `chainId`, `eraId`, `genesisHash`, `parametersDigest` match; anchor checkpoint is finalized; snapshot checkpoint `C >= anchor A`; `anchor.checkpointEpoch <= C.checkpointEpoch`; and `currentSlot - anchor.checkpointSlot <= WITHDRAWAL_DELAY_SLOTS` (8192 slots, `StakeService.java:69`, equal to `WITHDRAWAL_DELAY_SLOTS / slotsPerEpoch` = **1024 epochs** at 8 slots/epoch, `MainNetParams.java:67`). `C == A` verifies the snapshot QC directly against the anchor's pinned validator set. `C > A` requires a verified header/QC chain from `A` to `C` and a QC at `C` verified against the validator set derived at `C`. `C < A` is refused. |
| R4 | **Checkpoint selector.** At an epoch-boundary beacon `B` (slot-based `SlotService.isEpochStartBeacon`, `SlotService.java:679`) with chain epoch `e`, the committed checkpoint `C` is the latest finalized checkpoint strictly below `e` on `B`'s own reward ancestry, computed by `CasperService.finalizedAnchorOnAncestry` (`CasperService.java:3190`) and `finalityOnAncestry` (`CasperService.java:3236`), never from the node-local checkpoint map (`getLastFinalizedCheckpoint()` at `CasperService.java:1158`). Before the first finalized epoch the commitment is `ZERO_HASH`. During a finality stall the selector repeats the same `C` and the same commitment. Incomplete/unreadable ancestry defers the read. |
| R5 | **Invalid vs defer.** Wrong commitment, wrong `stateRoot`, wrong `checkpointHash`, missing or invalid QC, validator set mismatch, wrong chain/era/genesis/parameters, unknown schema/rule version or `snapshotRuleVersion` is **Invalid or refused with no writes**. Missing or unreadable local state (store error, missing parent header, incomplete ancestry) is **defer/retry**. A wrong root is never deferred. |
| R6 | **Coverage rule.** Every table created by a store and every `pos_state` service is classified exactly once in Appendix A as **Include**, **Derived-recompute**, **Node-local**, or **Drop**. `ancckpt` is Derived-recompute (best-effort cache, debug-skipped at `AncestryCheckpointIndex.java:253-256`, cleared on unwind, readers fall back to a bounded walk). `brfact` and `spend_index` are Include. `settings` is Node-local metadata and is validated separately against `schemaVersion`. Any unknown table, service, column or schema version fails closed. |
| R7 | **Cleanup and retention rule.** Every delete or prune path in `BlockStoreService`, `DatabaseFullBlockStore` and `BlockPruneService` is bounded by the finalized checkpoint or listed as an explicit exception in Appendix B. The prune floor is persisted no later than the deletions it advertises. `p2p.prunedBelow` is derived dynamically from the persisted floor, not from a static env value. |
| R8 | **Option B is deferred and out of scope of this plan.** Option B (consensus era rebase) is kept as a separate design only in `plan/consensus-era-rebase.md`, with explicit entry criteria (A proven, a need beyond history size, separate approved design, explicit operator approval and fresh genesis). No B work starts from this plan. |
| R9 | **Kafka retention and replay.** The deployed default is **3 days**: `KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS:-259200000}"` (`helper/prod/kafka/prod-kafka.sh:95-97`, applied at `:519` and `:528-532`; `helper/prod/prod.md:155,613,993`). Helper comments still claiming a negative retention or unbounded retention (`helper/prod/l0-reset.md:52`, `helper/prod/prod-order.sh:414,2577,2588`, `helper/prod/prod-social.sh:1535`) are stale documentation, not the deployed configuration. Kafka is a bounded transport, not the archive. DB floor and consumer-group offsets must be aligned, and pre-floor replay is impossible or explicitly suppressed. |
| R10 | **Preflight after pruning.** `ConsensusHistoryPreflight` audits retained bodies only; it skips blanked bodies (`ConsensusHistoryPreflight.java:51-54,75-76`). A pruned or snapshot-synced node must either present an archive preflight artifact covering blocks below its floor or record an explicit operator-approved downgrade with a prominent startup warning and metric. Silence is not allowed. |
| R11 | **State at checkpoint C.** Every committed root describes state at the selected finalized checkpoint `C`, not at the confirmed tip. The mechanism is chosen in Phase 0 (incremental authenticated state tree preferred, or checkpoint-scoped copy with bounded undo). A root must not depend on the tip, node-local columns, or cleanup progress. |
| R12 | **Boundary beacon commitment and wire version.** `SlotData` gains a 32-byte `snapshotCommitment` field (ZERO on non-boundary beacons). `SlotDataCodec` moves from `SlotData2` v5 (`SlotDataCodec.java:21`) to v6; the v5 decoder is removed (no legacy path). The field enters `SlotData.getMessageHash()` (`SlotData.java:38`) and therefore `BeaconCommitment` (whole-beacon signing). A new `snapshotRuleVersion` parameter enters the `rule-activation-and-block-rules` group so `NetworkParameters.consensusDigest()` (`NetworkParameters.java:1355`) and the P2P handshake digest change. This requires a fresh genesis and one coordinated image. |
| R13 | **Snapshot artifact identity.** `snapshotBodyHash = SHA256("BIGT-FSS-BODY-V1" \|\| canonical(body without QC))`. The QC signs `snapshotBodyHash`, not a hash containing the QC. `snapshotId = SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash \|\| canonical(QC))`. `prevCheckpoint` is the `snapshotId` of the previous FSS on the same ancestry, or `ZERO_HASH` for the first. `validatorSetRoot` and `lookbackRoot` are module roots committed inside the body hash (not children of `stateRoot`), so they are not circular. |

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
2. **`BlockStoreService.cleanUpDo` is not finality-bounded.** At
   `BlockStoreService.java:4467-4479` it calls
   `prunedClosedOrders(rewardblock.getTimeSeconds())` (wall time) and
   `prunedHistoryUTXO(rewardblock.getLastMiningRewardBlock() - 500)`
   (the confirmed reward block's `lastMiningRewardBlock - 500`, not the tip
   and not the finalized checkpoint). The historical wording that used the
   confirmed tip as the reference was imprecise and is removed. If finality stalls
   longer than the gap, the state at a finalized checkpoint cannot be
   rebuilt by undoing blocks. `prunedPriceTicker` exists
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
   pinned `TrustAnchor` bundle and, for `C > A`, a verified chain from anchor
   to snapshot (R2, R3, §5.1).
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
   Appendix A lists every `pos_state` service (`casper`, `randao`, `duty`,
   `attestation_guard_*` keys under `duty`, `stakeact`, `stakeconf`,
   `posexit`, `posslash`, `leak`, `ancckpt`, `brfact`, `genesis`,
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
| `prevCheckpoint` | 32 bytes | fixed | yes | `snapshotId` of previous FSS on the same ancestry, or `ZERO_HASH` (R13) |
| `validatorSetRoot` | 32 bytes | fixed | yes | `module("validator").root`, also covered by `stateRoot` as a module root |
| `lookbackRoot` | 32 bytes | fixed | yes | `module("lookback").root`, also covered by `stateRoot` as a module root |
| `modules` | ordered map | u32 count + entries sorted by UTF-8 name: name (u32 len + bytes), `{version u32, root 32, chunkManifestRoot 32, leafCount u64}` | yes | deterministic order |
| `quorumCertificate` | variable | canonical QC (below) | **no** | signs `snapshotBodyHash` (R13) |

`snapshotBodyHash` and `snapshotId` are defined in R13. The QC signs
`snapshotBodyHash`; `snapshotId` is used for `prevCheckpoint` chaining and for
artifact addressing. `stateRoot` is
`SHA256("BIGT-STATE-V1" || canonical(ordered (moduleName, module.root)))`
where the module order is UTF-8 byte order. `validatorSetRoot` and
`lookbackRoot` are independent module roots committed by the body hash, not
children of `stateRoot` to avoid a circular validator-set commitment. Because
they are also listed in `modules`, they are covered by `stateRoot` too.

State namespaces included (classifications in Appendix A):

- **Core UTXO state:** all confirmed unspent outputs keyed by outpoint
  (tx hash + index), script, token id, amount, confirmation position. Spent
  outputs must be provably absent from `outputs` and present in `spend_index`
  (no resurrection). Include the confirmation ledger, `spend_index`,
  `txreward` and confirmation records needed at the floor.
  Included `outputs` columns: `blockhash, hash, outputindex, coinvalue,
  scriptbytes, toaddress, addresstargetable, coinbase, tokenid, fromaddress,
  memo, minimumsign, time, spent, spenderblockhash, confirmed`. Excluded
  node-local columns: `spendpending, spendpendingtime`
  (`PostgreSQLFullBlockStore.java:60-84`).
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
  `posslash_ev`, `slashout`, `slashprogress`, `slash`, `genseed`, `genesis`,
  `withdraw`, `stake_bonds`, `postx`, `brfact`, `refout`, `consensusinvalid`,
  `reject`, `fee`, `valkey`. A restored validator must not lose the guard
  that prevents conflicting signatures.
- **Lookback state:** the epoch/checkpoint window required by §12 (election
  snapshot lag, attestation/finality lookback, bootstrap finality lag, leak
  window, churn, withdrawal/challenge and confirmation ledgers). Carried in
  `lookbackRoot` or retained as blocks below the cut. Includes `casper`,
  `posvalidators`, `slotmap`, `pos`, `attestation`, `chainlen`, `leak`,
  `withdraw` rows inside the window (§4.4).
- **Module state:** orders/matching (`orders`, `matching*`, `ordercancel`,
  `orderresult`, `ordersettle`), predictions (`payoutscan`), contract/EVM
  (`contractevent`, `contracteventcancel`, `contractresult`, `evm_receipt`),
  security (`security_snapshot`, `security_entitlement`), DID/social
  (`social_groups`, `social_group_members`), payment (`paymultisign*`,
  `multisign*`, `userdata`, `accountBalance`, `outputsmulti`). Each module
  exports a versioned codec from its own store.

### 4.0 State at checkpoint C, not at the tip

The current store holds `outputs`, `pos_state`, `vault` and module tables at
the confirmed tip. `cleanUpDo` may already have deleted spent history below
the finalized checkpoint once the `A-local-pre` bound lands, and before that
it deletes by `lastMiningRewardBlock - 500` (`BlockStoreService.java:4474-4476`).
A root computed from those tables would describe the tip, not checkpoint C,
and two nodes with different confirmation progress would disagree.

Decision criteria for the Phase 0 mechanism (open decision until approved):

- root at C is a pure function of the committed ancestry and the included
  state set, independent of the confirmed tip and of `cleanUpDo` progress;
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
`spendpendingtime`, mempool/batch queues (`batchblock`), `chainblockqueue`,
`lockobject`, `myserverblocks`, `transactionstatus`, notification delivery
and nonce tables (`notification_*`), access/runtime tables (`access_grant`,
`access_permission`, `subtangle_permission`), `settings` schema-version rows,
`pos_state` service `prune`, and unordered/order-by-map artifacts (`matching*`
analytics are recomputed, see Appendix A). The canonical encoding lists every
included column and its type; unknown extra columns or schema versions fail
closed.

### 4.1 Commitment rule

**Checkpoint selector (R4).** Implement as a pure function of the boundary
beacon's confirmed ancestry:

```
selectSnapshotCheckpoint(B, ri, store, params):
  require B.blockType == BEACON
  slots = params.getSlotsPerEpoch()
  e = ri.getChainlength() / slots
  if !SlotService.isEpochStartBeacon(B, ri, slots): return NONE   # SlotService.java:679
  if e < 1: return NONE                                           # epoch 0 is the shared floor
  fin = CasperService.finalityOnAncestry(B.hash, ri.getChainlength(),
                                         store, slots, e)           # CasperService.java:3236
  if !fin.complete: throw TransientCheckException                  # missing state defers
  if fin.highestFinalizedEpoch < 1: return NONE                    # before first finality
  # reuse the chain-derived anchor for the highest finalized epoch < e
  anchor = CasperService.finalizedAnchorOnAncestry(B.hash, ri.getChainlength(),
                                                   store, slots)   # CasperService.java:3190
  if anchor == null: return NONE
  return C = {checkpointHash=anchor.blockHash,
              checkpointChainlength=anchor.chainlength,
              checkpointEpoch=anchor.epoch,
              checkpointSlot=slotOf(anchor.blockHash)}
```

Rules:

- Non-epoch-start beacons carry `snapshotCommitment = ZERO_HASH` (R12). A
  non-zero value there is Invalid.
- Before the first finalized epoch `selectSnapshotCheckpoint` returns NONE and
  the commitment is `ZERO_HASH`. Validation expects `ZERO_HASH`.
- During a finality stall the selector returns the same finalized checkpoint
  `C` and the same commitment; it never falls back to the node-local
  checkpoint map (`getLastFinalizedCheckpoint()`, `CasperService.java:1158`).
- Incomplete or unreadable ancestry throws `TransientCheckException` (defer),
  not a guessed root (R5).
- The boundary beacon maps to snapshot checkpoint `C` by exact equality of
  `(checkpointHash, checkpointChainlength, checkpointEpoch)`. A snapshot with
  any other checkpoint fields is not the commitment certified by that beacon.
- The commitment hash is
  `snapshotCommitment = SHA256("BIGT-FSS-COMMIT-V1" || checkpointHash ||
  checkpointChainlength || checkpointEpoch || stateRoot || stateCoverageDigest ||
  validatorSetRoot || lookbackRoot || snapshotRuleVersion)`, all integers
  big-endian fixed width and hashes fixed 32 bytes.

**Wire shape (R12).**

- Add `Sha256Hash snapshotCommitment` to `SlotData` adjacent to
  `dagStateRoot` (`SlotData.java:14`). It is distinct from `dagStateRoot`
  (the fork-choice GHOST root captured at proposal time) and from the existing
  `attestationRoot`.
- `SlotData.getMessageHash()` (`SlotData.java:38-61`) serializes the 32-byte
  commitment immediately after `attestationRoot` and before `proposerReveal`.
  `SlotDataCodec.encodeCompact`/decode serialize it in the same position,
  immediately after `attestationRoot` and before the `attestationRoots`
  count. `BeaconCommitment` signs the whole
  beacon including the SlotData transaction (`BeaconCommitment.java:140-175`),
  so existing attestations over beacon hashes certify the commitment once the
  beacon is finalized.
- `SlotDataCodec` bumps `VERSION` from 5 to 6 (`SlotDataCodec.java:21`). Both
  `encodeCompact` (`:337`) and `decodeCompact`/structural readers (`:87,:155,:247,:388`)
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

**Quorum certificate format and size budget.**

Canonical QC encoding:

```
QuorumCertificate {
  version            u16            # 1
  checkpointHash     32 bytes
  checkpointChainlength i64
  checkpointEpoch     i64
  snapshotBodyHash   32 bytes       # QC signs this, not snapshotId (R13)
  validatorSetRoot   32 bytes
  signatureCount     u32            # must equal popcount(signerBitmap)
  signerBitmap       bytes          # ceil(N/8), bit i = validator i signed
  signatures         count * 4627 bytes  # ML-DSA-87 signatures, PQConstants.java:48
}
```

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
  `qcBytes = 2 + 32 + 8 + 8 + 32 + 32 + 4 + ceil(N/8) + S * 4627`,
  where `N <= 1024` and `S <= N` is the signer count.
  Worst case `N = S = 1024`: `2+32+8+8+32+32+4+128+1024*4627 = 4,738,294`
  bytes (about 4.52 MiB). Default cap `snapshot.maxQcBytes = 8 MiB`; reject a
  QC above the cap. This stays below the P2P default message limit of 32 MiB
  (`P2PNodeConfig.java:34-35`, `P2PRelayService.java:79-80`). Snapshot chunk
  messages additionally cap each chunk at 1 MiB and may carry the QC in its
  own manifest chunk.
- Failure behavior: `N > 1024`, bitmap/signature count mismatch, invalid
  signature, insufficient weight, wrong `snapshotBodyHash` or wrong
  `validatorSetRoot` is Invalid/refused. A locally missing validator key or
  unreadable store is defer/retry. Never treat a wrong root as defer forever
  (R5).

**Failure matrix.**

| Condition | Verdict |
|---|---|
| Computed root differs from committed root | Invalid |
| Commitment present but selector expected NONE, or vice versa | Invalid |
| Non-zero commitment on non-boundary beacon | Invalid |
| Wrong/unknown codec version, `snapshotRuleVersion`, `parametersDigest` | Invalid/refused |
| Missing/invalid QC, insufficient weight, forged validator set | Refused (no writes) |
| Wrong anchor, stale anchor, `C < A`, missing A->C evidence | Refused (fallback to full sync) |
| Missing/unreadable local state, incomplete ancestry | Defer/retry |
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
- Every leaf lists its exact included columns and types. Unknown columns or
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
  spent outputs absent from `outputs` and present in `spend_index`,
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
  the QC over `snapshotBodyHash` authenticates the manifest.
- Light-client chunk verification: given a trusted `snapshotBodyHash` and
  `modules` header, verify the module `chunkManifestRoot`; fetch chunk `i`;
  check `chunkHash` and `rawBytes`/`leafCount` against manifest entry `i`;
  verify the chunk's leaf membership proofs (batch of deduplicated SMT
  siblings sorted by node) against `module.root`; for an absence query verify
  the absence proof against `module.root`. A missing, truncated, extra or
  hash-mismatched chunk aborts import with no writes.

State-at-C eligibility: a snapshot is valid only when `C` is finalized, the
root was computed for `C`'s state (not the tip), all included namespaces are
present, and every coverage entry matches Appendix A and `schemaVersion`.

### 4.3 State coverage classification

The complete per-table and per-service manifest is **Appendix A** (and
`plan/verification/2026-12-27-plan-review/coverage-manifest.md`). The class
rule is R6. Table summary:

| Class | Meaning | Rule |
|---|---|---|
| **Include** | Consensus or module state carried in the root and imported | Canonical root and snapshot import; lookback-scoped rows are included for the retained window |
| **Derived-recompute** | Rebuildable from included state or retained headers | Rebuilt after import before serving or accepting duties; never part of the immutable root |
| **Node-local** | Runtime/cache/metadata with no consensus meaning | Not in root; reset or reinitialize on import; validated separately if security/version relevant |
| **Drop** | Intentionally not carried | Explicitly listed in the signed coverage manifest; never silently absent |

Resolved duplication from the earlier draft: `ancckpt` is Derived-recompute,
`brfact` and `spend_index` are Include, and `settings` is Node-local metadata.
The first implementation must include bridge/`vault` and safety-critical
`pos_state` rows. A minimal snapshot cannot be called safe if it omits either.

### 4.4 Lookback window at the floor

The snapshot at `C` carries `lookbackRoot` (namespace `lookback`) containing
the facts the readers need below `C`, or the retention window keeps the
corresponding blocks. At minimum:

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
  chainId            UTF-8 string
  eraId              u64                  # 0 in A
  genesisHash        32 bytes
  parametersDigest   32 bytes
  checkpointHash     32 bytes             # finalized checkpoint A
  checkpointChainlength i64
  checkpointSlot     i64
  checkpointEpoch    i64
  validatorSetRoot   32 bytes
  validatorSet       ordered entries { pubkey (2592 bytes), weight (big-endian), activationIndex u64 }
}
```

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
  all identity fields match, the anchor checkpoint is finalized, and
  `currentSlot - anchor.checkpointSlot <= WITHDRAWAL_DELAY_SLOTS`
  (`StakeService.java:69`, 8192 slots = 1024 epochs at the production 8
  slots/epoch, `MainNetParams.java:67`). `currentSlot` is the node's
  configured slot clock at sync time; a negative difference (anchor ahead of
  clock) is refused. A snapshot older than the unbonding window without a
  fresh anchor is not accepted.
- **Verification chain from anchor to snapshot:**
  - If `C == A`: require exact equality of `checkpointHash`,
    `checkpointChainlength`, `checkpointEpoch`, `validatorSetRoot`, then verify
    the snapshot QC (`snapshotBodyHash` signature threshold) against the
    anchor's pinned `validatorSet`.
  - If `C > A`: request the ordered header/QC chain from `A` to `C`. Verify
    each epoch/checkpoint transition using the previously verified validator
    set (including rotation proofs and finality), enforce that each next
    checkpoint descends from the previous one on the canonical ancestry, and
    then verify the `C` QC against the validator set derived at `C`. Any
    missing link, stale validator-set proof, non-finalized checkpoint or
    ancestry mismatch aborts.
  - If `C < A`: refuse. The old rule that searched for an FSS below the anchor
    is removed. A snapshot below the anchor cannot be verified against the
    anchor's validator set and is not on the trusted suffix.

Sync procedure:

1. Load and validate the pinned `TrustAnchor` first (R2). Missing, stale,
   malformed, wrong chain/era/genesis/parameters anchor refuses snapshot sync
   and falls back to full sync. A node never starts by trusting a snapshot's
   own validator set.
2. Ask peers for the FSS whose checkpoint is exactly `A` (fast path) or for
   the header/QC chain from `A` to a higher finalized `C` plus the FSS at `C`.
   Refuse any snapshot whose genesis, era, chain parameters, schema/rule
   version, `snapshotRuleVersion` or anchor binding does not match.
3. Verify `snapshotBodyHash`/`snapshotId`, the QC, the coverage digest, the
   chunk manifest and every content-addressed chunk, and every membership
   proof needed for import. A forged validator set, wrong root, missing QC,
   partial chunk or conflicting checkpoint aborts with no writes.
4. Import into a staging area (never directly into the live store), then
   atomically swap into every module store. Record the snapshot floor
   `(checkpointHash, checkpointChainlength, checkpointEpoch, stateRoot,
   snapshotId, coverage digest)`.
5. Remain read-only and accept no validator duty until state is verified and
   the node has caught up to the live tip. Start block sync at
   `checkpointChainlength + 1`; reject peer ranges above the retained floor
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

The existing `MAX_CONFIRMED_BLOCKS = 200_000` full-list fold must be replaced
or bounded by this compact floor before any deeper pruning. Phase 3b accepts
a locally derived floor that satisfies the same deterministic checks; A-sync
also verifies the committed `stateRoot`/coverage. Requests for positions below
the floor return a deterministic pruned/deferred result, never a node-local
fallback. A finalized checkpoint below the floor cannot be reorged; the
finality rule must enforce that sibling branches below it are never adopted.

### 5.3 Pruning, retention, Kafka and preflight

- First fix `BlockStoreService.cleanUpDo` so spent-output, `spend_index` and
  spent-order deletion is bounded by the finalized checkpoint, not by
  `lastMiningRewardBlock - 500` reward blocks or wall time
  (`BlockStoreService.java:4467-4479`). Appendix B maps every path.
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
| **0. Decisions and specification** (no code) | Plan approved for design work only | Decision record separating (a) closed decisions (R1-R13, Appendices A/B signed as implementation baseline, ORDER-first scope) from (b) the §9 open decisions with owner and date (state-at-C mechanism, root algorithm/budget, anchor operational procedure, retention/archive policy, minimal vs full module carry, L0/go-live). B disposition recorded in `plan/consensus-era-rebase.md` | `git rev-parse HEAD`; review of `plan/verification/2026-12-27-plan-review/` | Every §9 open decision has an owner and a recorded choice or an explicit deferral; no code started | `plan/verification/<date>-phase0/README.md` | 0 unresolved blockers for Phase 0.5/1; manifest has 0 unclassified tables/services |
| **0.5. A-local-pre and baseline** (no consensus change) | Phase 0 decisions for the operational items; operator confirmation for any L0 deployment change | Baseline artifact: per-table bytes/row counts, Kafka topic bytes, `fullpruned` before/after size, startup time with/without preflight, root/sync metrics (if benchmark harness present); fix `p2p.prunedBelow` dynamic floor; bound `cleanUpDo` by finalized checkpoint; Kafka helper-doc corrections; preflight archive-report/downgrade policy; tests showing `pruneBlockBytes` coverage | `mvn -q -DskipTests package`; `mvn -B verify`; `helper/check-layer-deps.sh`; baseline SQL/Kafka/time commands below; `helper/fulltest/run-tests.sh` | Baseline artifact committed; unit/DB tests green; no consensus verdict changed | `plan/verification/<date>-phase0.5/` (`baseline.sql`, `baseline-kafka.txt`, `baseline-timing.txt`, `mvn-verify.exit`, `layer-deps.log`) | Baseline recorded with date and commit; `p2p.prunedBelow` equals `BlockPruneService.prunedChainLength` after a prune pass; cleanup predicate uses finalized checkpoint; keep window unchanged at 4688 |
| **1. Canonical encoding, state at C, root** (no consensus wire change yet) | Phase 0.5 green + state-at-C mechanism chosen | Deterministic codecs and SMT roots for core/UTXO, tokens/stablecoins, stake/validator/leak/duty-guard/lookback, bridge/vault and selected modules; golden vectors; proof/chunk generators; state-at-C implementation with tests across pruned/unpruned, unconfirm/reconfirm, restart and two independent stores; negative tests for tampered/missing/duplicate rows, absent rows, spent outputs, unknown schema/column, node-local fields | `mvn -B verify`; DB integration tests in `bigt-ai-servercore`/`l1-order-server`; `helper/check-layer-deps.sh` | Identical root on two independent PostgreSQL stores, across restart/replay/unconfirm/reconfirm, pruned vs unpruned; unknown schema fails closed | `plan/verification/<date>-phase1/` | Root time targets: incremental confirm/unconfirm update p95 <= 5 ms; epoch-boundary emission p95 <= 250 ms; full root recompute <= 60 s on the recorded ORDER baseline; 0 nondeterministic roots across 10 runs |
| **2. Consensus commitment/validation** (fresh genesis, explicit approval) | Phase 1 green; approval for consensus change; fresh-genesis plan | `SlotData.snapshotCommitment`, codec v6 (v5 removed), `snapshotRuleVersion` in parameter digest, `ServiceBaseCheck`/`ServiceVerifyReward` validation, QC encode/verify/bitmap/size caps, Invalid-vs-defer matrix, forged-set and stale-anchor negative tests, two-node equivalence, reorg/finality-boundary tests | `mvn -B verify`; targeted tests; one coordinated fresh-genesis test mesh | Wrong root/commitment/QC/anchor/schema rejects as Invalid or refuses; missing local state defers; no partial writes; old v5 codec rejected | `plan/verification/<date>-phase2/` | 100% of failure-matrix rows covered by a named test; QC worst-case <= 4,738,294 bytes and below configured cap; no activation height/toggle |
| **3a. A-local-pre operational hardening** | Phase 0 decisions; any consensus change still gated | `p2p.prunedBelow` dynamic update path (re-advertise/reconnect), finality-bounded `cleanUpDo` with `prunedPriceTicker` decision, deterministic RPC/API errors for pruned history, preflight report/downgrade policy, Kafka offset bootstrap/pre-floor replay suppression, archive policy, helper doc corrections | `mvn -B verify`; `helper/check-layer-deps.sh`; `helper/fulltest/run-tests.sh`; `helper/fulltest/fault-drill-5.sh`; `helper/fulltest/seed-outage-drill.sh`; `helper/fulltest/leak-drill-5.sh` | All suites/drills pass; no consensus verdict change; P2P floor matches persisted floor; pre-floor Kafka replay impossible | `plan/verification/<date>-phase3a/` (`run-tests.log`, `fault-drill-5/final-snapshot.txt`, `seed-outage-drill/final-snapshot.txt`, `leak-drill-5/final-snapshot.txt`, `mvn-verify.log.gz`) | Drills exit 0; cleanup never deletes above finalized checkpoint; `pruneBlockBytes` coverage tests name every body type; snapshot floor monotonic |
| **3b. A-local-consensus: compact floor + deeper pruning** (fresh genesis, explicit approval) | Phase 1/2 green; approval for consensus-read fold replacement; Phase 3a green | Compact active-set/lifecycle floor replacing `MAX_CONFIRMED_BLOCKS`; regression past the cap for validation and `AncestryCheckpointIndex`; floor-aware readers; expanded `pruneBlockBytes` coverage per approved policy; deterministic pruned/deferred errors; `AncestryCheckpointIndex` remains derived; two-store/pruned-node equivalence | `mvn -B verify`; DB parity tests (`FoldFirstActiveSetDbTest`, `FoldLedgerEquivalenceTwoStoreDbTest`, `PrunedAnchorSeedParityDbTest`, `SlashingBoundaryPrunedParityDbTest` patterns); `helper/check-layer-deps.sh`; fresh-genesis mesh | Validation and checkpoint writes work past 200,000 confirmed blocks; pruned node agrees with full node in the retention window; old ranges return deterministic results; no state lost | `plan/verification/<date>-phase3b/` | Regression at cap passes with lowered test cap and >200k simulation; root/ancestry equality 100% on fixture chains; prune keep window >= 4688 until floor tests pass; prune throughput >= 100 chainlengths per scheduled pass (`STEP`) and >= 10,000 rows/min on baseline; >= 95% eligible bodies blanked within one sweep |
| **3c. A-sync: root/QC + snapshot sync + archive serving** (fresh genesis, explicit approval) | Phases 2 and 3b green; mandatory anchor policy and negative tests; Phase 3a Kafka/preflight policy | Snapshot export/import with staging atomic swap, pinned `TrustAnchor` (C==A and C>A chain verification, C<A refusal), chunk manifest/proofs, snapshot serving limits/age policy, readiness/read-only/inactive duty rules, Kafka/derived-index floor bootstrap, archive preflight report, fallback to full sync; full-state vs incremental harness | `mvn -B verify`; `helper/check-layer-deps.sh`; `helper/fulltest/run-tests.sh`; `helper/fulltest/fault-drill-5.sh`; `helper/fulltest/seed-outage-drill.sh`; `helper/fulltest/leak-drill-5.sh`; snapshot tamper/missing-QC/wrong-anchor/crash tests | Fresh node from verified FSS + tail reaches the same state root and tip as full replay; forged validator set/wrong anchor/partial chunk rejects with no writes; all drills pass | `plan/verification/<date>-phase3c/` (`snapshot-sync.log`, `memory-only-node.json`, drill final snapshots, disk/Kafka measurements) | Snapshot artifact <= 25% of baseline full-history DB bytes at same checkpoint; chunk <= 1 MiB; wire bytes <= 1.5x artifact; snapshot sync time <= 25% of full replay; DB growth reduction >= 50% over a 14-day simulated baseline |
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
  anchor, forged validator set, wrong root, missing QC, wrong chain/era,
  partial chunk or crash during import leaves no partial writes; baseline
  targets in the Phase 0.5/3c rows are met or the deviation is explicitly
  ratified.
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
| History cleanup window | `BlockStoreService.cleanUpDo` calls `prunedClosedOrders(rewardblock.getTimeSeconds())` and `prunedHistoryUTXO(rewardblock.getLastMiningRewardBlock() - 500)` (`BlockStoreService.java:4467-4479`), not tied to finality; `prunedPriceTicker` exists (`DatabaseFullBlockStore.java:1722`) with its call commented out (`BlockStoreService.java:4477-4478`) | **Urgent (R7):** bound by finalized checkpoint; wall-time and tip-relative wording is wrong; see Appendix B |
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
      missing/stale anchor refuses sync; `C == A` or verified `A -> C` chain
      is required; `C < A` is refused. A forged-set and stale-anchor test
      exists.
- [ ] The snapshot root is reproducible by at least two independent nodes
      (and by a full replay on a test store); manifests/chunks match; no
      tampered/missing rows.
- [ ] Every consensus reader (`AncestryFold`, finality/justification,
      election, leak, fork-choice) is snapshot-floor-aware and tested on a
      pruned store before any pruning job is enabled; the 200k confirmed-list
      cap and `cleanUpDo` finality bound are fixed (R1).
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
| Long-range / weak-subjectivity attack on snapshot sync | High | Medium | Mandatory pinned `TrustAnchor` (R2) with freshness `<= WITHDRAWAL_DELAY_SLOTS` (R3); `C < A` refused; `C > A` needs verified chain; forged-set/stale-anchor tests; quorum QC over state root |
| Pruning causes consensus divergence between nodes with different local retention | High | High if shipped early | Snapshot floor is consensus fact; all readers seeded at floor; two-store/pruned-node equivalence tests; default full mode until gate passes |
| State-root non-determinism/implementation bug | High | Medium | Canonical codecs + golden vectors + cross-store/cross-JVM tests; independent replay verifier; staged rollout |
| Finality stall / 3-of-5 host topology during reset | High | Medium/High with current topology | Snapshot only at certified finalized checkpoint; harden topology or define approved certificate before L0 use; abort on missing QC |
| Partial/broken state coverage silently losing orders/contract/stablecoin/etc. | Medium/High | Medium | Versioned per-module manifest; Appendix A explicit classes; unknown table/service/schema fails closed; migration tests and post-cut multisets |
| Snapshot/QC publication and peer trust | High | Medium | Quorum certificate, chain/era binding, chunk/manifest hash checks, multi-peer, rate limits, mandatory pinned anchor, forged-validator-set negative test |
| Wrong root vs missing local state handling | High | Medium | R5 table: wrong root/QC/anchor = Invalid/refuse; missing/unreadable local state = defer/retry; no partial writes; test both |
| State at old checkpoint C unavailable/divergent | High | High if root uses tip tables | Incremental authenticated tree or checkpoint copy; bound `cleanUpDo`/pruning by finality; test after cleanup and on pruned stores |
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
order (R8). ORDER L1 is the safer first proving ground; L0 requires explicit
approval and a fresh L0 genesis.

## 16. Review findings resolution (2026-12-27)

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
| C2: trust anchor under-defined/inconsistent ("at or before anchor", conditional wording) | resolved (artifact) | R2, R3, §5.1, §11, §12, §15 | `README.md`; anchor bundle, rotation, freshness, `A -> C` verification, `C < A` refused |
| C3: commitment selector, QC sizing, codec and digest unspecified | resolved (artifact) | R4, R5, R12, §4.1 | `README.md`; selector algorithm, boundary mapping, v6 codec no v5 path, QC size formula |
| C4: FSS commitment/proof format missing | resolved (artifact) | R13, §4, §4.2 | `README.md`; body/id hashes, `prevCheckpoint`, SMT leaf/absence proofs, chunk manifest |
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
  service, column or schema version fails closed;
- stale/forged parameters digest, schema version and `snapshotRuleVersion`
  are refused;
- snapshot age beyond `WITHDRAWAL_DELAY_SLOTS`, missing anchor, stale anchor,
  forged validator set and `C < A` are refused;
- crash/disk-full during snapshot staging import and during prune leaves the
  live store retryable and the floor never ahead of deletions;
- `AncestryFold` regression past `MAX_CONFIRMED_BLOCKS` for validation and
  `AncestryCheckpointIndex` writes;
- pruned-vs-full node parity for ancestry, finality, election, leak and
  fork-choice in the retention window;
- preflight archive report present/downgrade warning and metric;
- deterministic pruned/deferred RPC/API errors below the floor;
- `SlotDataCodec` v5 is rejected and `SlotData.snapshotCommitment` is bound
  into `getMessageHash`/`BeaconCommitment`.

## Appendix A. Complete state coverage manifest

Generated from every `CREATE TABLE` in the main store modules (47 distinct
tables) and every `pos_state` service name used in main code (35 services).
Every name appears exactly once. Classes follow R6. `stateCoverageDigest`
commits this class map plus `schemaVersion`; an unknown table, service,
column or schema version fails closed. Looks at source:
`PostgreSQLFullBlockStore.java`, `OrderPostgreSQLFullBlockStore.java`,
`ContractStoreBase.java`, `SocialGroupStore.java`, `NotificationStore.java`,
plus the service constants in `bigt-ai-servercore` and `l1-order-server`.

### A.1 SQL tables

| Table | Defined at | Class | Scope / columns / notes |
|---|---|---|---|
| `access_grant` | `PostgreSQLFullBlockStore.java:419` | Node-local | Access-control runtime rows; reset on import |
| `access_permission` | `PostgreSQLFullBlockStore.java:412` | Node-local | Access-control runtime rows; reset on import |
| `accountBalance` | `PostgreSQLFullBlockStore.java:261` | Include | Module: payment/ledger current balance state |
| `actionadmission` | `OrderPostgreSQLFullBlockStore.java:142` | Include | Module: order duplicate-action admission state |
| `anchor` | `PostgreSQLFullBlockStore.java:441` | Include | Bridge anchors (`chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signatures, burnJson, blockHash, confirmed`) |
| `attestation_votes` | `PostgreSQLFullBlockStore.java:292` | Include | Persisted vote weights/slots used by finality lookback |
| `batchblock` | `PostgreSQLFullBlockStore.java:375` | Node-local | Mempool/batch queue |
| `blocks` | `PostgreSQLFullBlockStore.java:40` | Include | Headers, reward chainlength, prev links, confirmed/solid, confirming beacon; body bytes optional (pruned body represented as absence) |
| `chainblockqueue` | `PostgreSQLFullBlockStore.java:426` | Node-local | Sync/runtime queue |
| `contractevent` | `ContractStoreBase.java:583` | Include | Module: contract event state |
| `contracteventcancel` | `ContractStoreBase.java:601` | Include | Module: contract cancel state |
| `contractresult` | `ContractStoreBase.java:611` | Include | Module: contract execution result/EVM world state blob |
| `evm_receipt` | `ContractStoreBase.java:626` | Include | Module: EVM receipt per EVM transaction |
| `lockobject` | `PostgreSQLFullBlockStore.java:436` | Node-local | Runtime lock object |
| `matching` | `PostgreSQLFullBlockStore.java:149` | Include | Module: order matching execution events needed at floor |
| `matchingdaily` | `PostgreSQLFullBlockStore.java:160` | Derived-recompute | Analytics OHLC derived from matching/order events |
| `matchinglast` | `PostgreSQLFullBlockStore.java:176` | Derived-recompute | Latest price summary derived from matching events |
| `matchinglastday` | `PostgreSQLFullBlockStore.java:187` | Derived-recompute | Daily price summary derived from matching events |
| `multisign` | `PostgreSQLFullBlockStore.java:233` | Include | Token multisign/domain-authority state |
| `multisignaddress` | `PostgreSQLFullBlockStore.java:220` | Include | Token multisign address state |
| `myserverblocks` | `PostgreSQLFullBlockStore.java:402` | Node-local | Node-local seen-block cache |
| `notification_delivery` | `NotificationStore.java:73` | Node-local | External notification delivery state |
| `notification_nonce` | `NotificationStore.java:99` | Node-local | External notification nonce cache |
| `notification_subscription` | `NotificationStore.java:44` | Node-local | External notification subscriptions |
| `ordercancel` | `PostgreSQLFullBlockStore.java:140` | Include | Module: order cancel state |
| `orderresult` | `OrderPostgreSQLFullBlockStore.java:56` | Include | Module: order result state |
| `orders` | `PostgreSQLFullBlockStore.java:104` | Include | Module: order book state (spent history deletion is Appendix B) |
| `outputs` | `PostgreSQLFullBlockStore.java:60` | Include | UTXO state. Included columns: `blockhash, hash, outputindex, coinvalue, scriptbytes, toaddress, addresstargetable, coinbase, tokenid, fromaddress, memo, minimumsign, time, spent, spenderblockhash, confirmed`. Excluded node-local columns: `spendpending, spendpendingtime` |
| `outputsmulti` | `PostgreSQLFullBlockStore.java:87` | Include | Multi-sign output index tied to UTXO state |
| `paymultisign` | `PostgreSQLFullBlockStore.java:242` | Include | Payment/token multi-sign state |
| `paymultisignaddress` | `PostgreSQLFullBlockStore.java:252` | Include | Payment/token multi-sign signer state |
| `pos_state` | `PostgreSQLFullBlockStore.java:283` | Include | Container governed by A.2 service classes; no bulk SQL copy of Node-local/Derived services |
| `security_entitlement` | `OrderPostgreSQLFullBlockStore.java:80` | Include | Module: security entitlement/claim state |
| `security_snapshot` | `OrderPostgreSQLFullBlockStore.java:68` | Include | Module: security holder snapshot/action state |
| `settings` | `PostgreSQLFullBlockStore.java:33` | Node-local | Schema/version metadata; validated against snapshot `schemaVersion`, not in root |
| `social_group_members` | `SocialGroupStore.java:44` | Include | Module: social group membership (when social module is in scope) |
| `social_groups` | `SocialGroupStore.java:38,52` | Include | Module: social group state (when social module is in scope) |
| `spend_index` | `PostgreSQLFullBlockStore.java:348` | Include | Durable spend index; proves spent/absence and supports pruned reads; same predicate as `outputs` prune |
| `stake_bond_burns` | `PostgreSQLFullBlockStore.java:366` | Include | Per-branch bond burns |
| `stake_bonds` | `PostgreSQLFullBlockStore.java:325` | Include | Bonded output/validator stake state |
| `stake_deposits` | `PostgreSQLFullBlockStore.java:303` | Include | Validator deposit/activation/slash/exit/withdrawal state |
| `subtangle_permission` | `PostgreSQLFullBlockStore.java:391` | Include | Chain-created permission state (`pubkey, userdataPubkey, status`) |
| `tokens` | `PostgreSQLFullBlockStore.java:197` | Include | Token metadata, supply, stop/decimals/classification, domain authority |
| `transactionstatus` | `PostgreSQLFullBlockStore.java:381` | Node-local | Runtime transaction status cache |
| `txreward` | `PostgreSQLFullBlockStore.java:95` | Include | Reward/confirmation chain ledger |
| `userdata` | `PostgreSQLFullBlockStore.java:273` | Include | Chain-created user data |
| `vault` | `PostgreSQLFullBlockStore.java:455` | Include | Bridge peg-in/replay/peg-out state (`chainId, utxoBlockHash, utxoIndex, pegInBlockHash, amount, tokenIdHex, ownerAddress, spent`) |

**Drop and retired names.** `multisignby` and `tipsqueue` appear only in the
legacy `DROP TABLE` list (`DatabaseFullBlockStoreBase.java:102,123`), are not
created by current DDL, and are Drop if ever found. A module table on a chain
where that module is explicitly declared not selected (for example social on
an ORDER-only chain) is covered by the signed module-selection manifest as
Drop. No silent absence is allowed.

### A.2 `pos_state` services

| Service | Primary users / purpose | Class | Notes |
|---|---|---|---|
| `ancckpt` | `AncestryCheckpointIndex` fold/index/outcome cache | Derived-recompute | Best-effort, debug-skipped (`AncestryCheckpointIndex.java:253-256`), cleared on unwind (`:389-399`), readers fall back to bounded walk; never in root |
| `brfact` | `BranchFacts` immutable branch facts/lifecycle events | Include | Consensus branch facts |
| `postx` | `PosTransitionService` pending/deferred transitions and `x_` markers | Include | Cuts must commit or drain pending transitions |
| `valkey` | `ValidatorPubkeyStore` hash160 to validator pubkey | Include | Needed to decode compact beacons after withdrawal; also rebuildable from included stake rows |
| `ordersettle` | `ServiceBaseOrder` settlement references | Include | Module: orders |
| `posslash_ev` | `StakeService` slash evidence | Include | Safety state |
| `posslash` | `StakeService` slash ledger | Include | Safety state |
| `slashout` | slash outcome records | Include | Safety state |
| `slashprogress` | slash progress records | Include | Safety state |
| `slash` | `SlashingService` vote records | Include | Safety state |
| `slotmap` | `SlotService` beacon slot map (`beacon_`) | Include | Lookback-scoped |
| `stakeact` | `StakeService` activation records | Include | Consensus state |
| `stakeconf` | `StakeService` confirmation records | Include | Consensus state |
| `pospreimg` | `StakeService` stake preimage cache | Include | Needed for bond release |
| `withdraw` | `StakeService` per-epoch release set (`rel_`) | Include | Lookback-scoped |
| `randao` | `RandaoService`/`CasperService` finalized seed (`fseed`/`fsep`) and withholding | Include | Selection/reveal state |
| `stake_bonds` | `StakeService` bond set | Include | Consensus/stake state |
| `bridge_confirm` | `BridgeLightClientCommitments` confirmations/deltas | Include | Bridge replay/peg state |
| `consensusinvalid` | `BlockStoreService` consensus-invalid evidence | Include | Branch invalidity evidence |
| `posexit` | `StakeService` exit ledger | Include | Consensus state |
| `exitnonce` | `StakeService` exit nonces | Include | Consensus state |
| `casper` | `CasperService` checkpoints/votes/equivocator rows | Include | Finality/justification lookback |
| `leak` | `CasperService`/`PosTransitionService` pending leak and owner/delta rows | Include | In-flight leak state |
| `refout` | `ReferenceVerdicts` branch-indexed outcomes | Include | Deterministic verdict state |
| `payoutscan` | `PredictionContractExecutor` payout scan cursor | Include | Module: prediction; module-level Drop only if prediction module is declared unselected |
| `reject` | `BlockStoreService` rejected wire-payload cache | Node-local | Deterministic revalidation still rejects; not in root |
| `genseed` | `StakeService` seed replacement records | Include | Seed/reveal safety state |
| `duty` | `ValidatorDutyService` `proposed_slot`, `attested`, `attestation_guard_*` | Include | Slashing-protection/duty guard; must be carried |
| `posvalidators` | `SlotService` epoch validator snapshots (`validators_`, boundary snapshots) | Include | Lookback-scoped; election lag |
| `pos` | `StakeService`/`SlotService` used-slot bindings and proposer-boost sightings (`usedslot_`, `slotsight_`) | Include | Lookback-scoped |
| `attestation` | `CasperService` full signed attestations per slot | Include | Lookback-scoped |
| `fee` | `BlockSaveService` per-chain fee surplus accumulator | Include | Consensus fee accounting state |
| `genesis` | `GenesisValidatorSeeds` `validators_digest` | Derived-recompute | Must equal digest of configured genesis seeds before start |
| `chainlen` | `SlotService` one-confirmed-beacon-per-chainlength markers (`cl_`) | Derived-recompute | Rebuilt from retained headers/lookback |
| `prune` | `BlockPruneService` persisted floor (`blocks`) | Node-local | Floor is carried in the snapshot header, not in the state root |

## Appendix B. Cleanup and retention matrix

Every delete/prune/update path in `BlockStoreService`,
`DatabaseFullBlockStore` and `BlockPruneService`, plus the other history
pruners found in the tree. Rule R7 applies: either a finalized-checkpoint
bound or an explicit exception. The earlier tip-relative wording is removed:
the code uses `rewardblock.getLastMiningRewardBlock() - 500`.

| # | Method / path | Location | Current predicate/bound | Required bound or exception | Transaction / crash / concurrency rule |
|---|---|---|---|---|---|
| B1 | `BlockStoreService.cleanUpDo` | `BlockStoreService.java:4467-4479` | Calls `prunedClosedOrders(rewardblock.getTimeSeconds())` (`:4471`) and `prunedHistoryUTXO(rewardblock.getLastMiningRewardBlock() - 500)` (`:4474-4476`); no finality bound; `prunedPriceTicker` call commented (`:4477-4478`) | Replace both arguments with a finalized checkpoint bound: only rows whose confirmation/validity lies below finalized checkpoint `C` minus the retention margin. Exception: none | Batched `LIMIT`; each batch a transaction; idempotent on retry; never delete at/above finalized `C`; run under the existing chain lock or a dedicated prune lock so readers never observe a floor ahead of deletions |
| B2 | `DatabaseFullBlockStore.prunedClosedOrders` | `DatabaseFullBlockStore.java:1644-1657` | `DELETE FROM orders WHERE blockhash IN (SELECT ... WHERE spent = true AND validToTime < beforetime - 100 * ORDER_TIMEOUT_MAX LIMIT 1000)`; wall time based | Bound by finalized checkpoint of the order confirmation plus retention; wall time may be a secondary guard only. Exception: none | Batch limit 1000, retry idempotent; do not delete unspent orders; floor/order deletion ordering follows R7 |
| B3 | `DatabaseFullBlockStore.prunedHistoryUTXO` | `DatabaseFullBlockStore.java:1694-1720` | Deletes spent `outputs` and matching `spend_index` for `spenderblockhash` chainlength < `maxRewardblock` (currently `lastMiningRewardBlock - 500`) | `maxRewardblock` = finalized checkpoint chainlength minus retention margin, never above finalized `C`; same predicate on both tables so they never diverge. Exception: none | Both deletes in one transaction (or outputs first then index with retry); a crash before index delete leaves a spent output row, never an orphan spend index; idempotent |
| B4 | `DatabaseFullBlockStore.prunedPriceTicker` | `DatabaseFullBlockStore.java:1722-1750` | `DELETE FROM matching WHERE inserttime < min(beforetime, now - 60 days) LIMIT 1000`; currently disabled (call commented at `BlockStoreService.java:4477-4478`) | Keep disabled or explicit exception: analytics/history-only rows, allowed only below finalized checkpoint plus retention; never needed to rebuild state at `C` | Batch limit 1000; if enabled, same crash/retry rules as B2 |
| B5 | `DatabaseFullBlockStore.pruneBlockBytes` | `DatabaseFullBlockStore.java:1663-1675` | `UPDATE blocks SET block = '' WHERE chainlength >= ? AND chainlength < ? AND confirmed = true AND blocktype IN (TRANSFER, BEACON) AND octet_length(block) > 0` | Floor-bound by finalized checkpoint minus keep window; extend body types only after each reader is proven floor-aware (Phase 3b). Exception: headers/metadata are never blanked | Update only rows below the target floor; idempotent via `octet_length(block) > 0`; must commit with floor ordering per B6 |
| B6 | `BlockPruneService.pruneStep` / floor persist | `BlockPruneService.java:126-149` (`STEP=100` at `:52`, floor key `prune/blocks` at `:34-35`) | `target = finalizedChainLength - keep`; pending leak cap (`:138`); `from = prunedChainLength` (`:140`); `to = min(target, from + STEP)`; calls `pruneBlockBytes` (`:145`) then `savePosState` (`:146`) in separate statements | Keep finalized target/leak cap; fix so floor is persisted in the same transaction as the byte update or **before** the byte blanking. Exception: none | Floor semantics: "below floor may be absent". A crash after floor persist and before bytes only over-advertises absence (conservative, retry prunes bytes). A crash after bytes and before floor is forbidden. Concurrent readers must re-check the floor and handle `PrunedAncestryException`; never move floor backwards |
| B7 | `SlotService.prunePosState` | `SlotService.java:2287-2324` | Wall-clock floor (`getCurrentEpoch() - ATTESTATION_LOOKBACK_EPOCHS`) for `posvalidators`, `pos`, `slotmap`; chain floor (finalized epoch minus 1) for `chainlen`, `casper`, `withdraw`, `leak`; plus `attestation` prune (`:2339`) | Chain-domain rows: bound by finalized checkpoint. `posvalidators`, `slotmap` and `pos` are Include (lookback), so their prune floor must also be derived from the finalized checkpoint (or they must be reclassified as Derived caches, which is not current classification). Exception: none for Include rows | Floor monotonic; deletion by key range; must not delete rows inside the lookback window needed by `AncestryFold`, election lag, finality or leak |
| B8 | `CasperService.pruneEquivocationState` / `pruneCheckpointsBelow` | `CasperService.java:2612-2630,1093-1098` | Removes in-memory and `casper` equivocator keys below floor; checkpoints map below floor | Floor must be <= finalized epoch minus one epoch slack; exception: none | In-memory map and pos_state rows kept consistent; never prune a checkpoint needed for justification lookback |
| B9 | `NotificationStore.pruneNonces` / subscription delete | `NotificationStore.java:439-447,276` | Deletes nonces by wall time; subscription delete by user action | Node-local explicit exception (external notification state, excluded from root) | No consensus impact; reinitialize on import |
| B10 | Unwind/unconfirm rollback deletes | `DatabaseFullBlockStoreBase.java:395,547,2864,3036,3069`; `DatabaseFullBlockStore.java:2087,2139,3513,3835,3855,3937,3950,3963,5144,5145,5489-5520`; `OrderPostgreSQLFullBlockStore.java:250`; `AncestryCheckpointIndex.java:389-399`; `ReferenceVerdicts.java:1356-1362`; `BridgeLightClientCommitments.java:318-322`; `PosTransitionService.java:309,632,668,762,814`; `StakeService.java:1707-1708,4114,4165,6195-6207,7565,7706,8754` | Rollback/unconfirm of an unfinalized branch: deletes outputs/spend_index/vault/stake/pos_state rows at or above the branch being unwound | Explicit exception: branch rollback only. Finality rule must refuse to unwind at or below the finalized checkpoint | Transactional with the unconfirm batch; idempotent; never reaches below finalized `C` |
| B11 | `PostgreSQLFullBlockStore.DEDUPE_OUTPUTS_SQL` | `PostgreSQLFullBlockStore.java:486` | Dedupe duplicate output rows during save | Explicit exception: idempotent write cleanup, not history pruning | Must not delete a distinct outpoint; deterministic survivor selection; never below finalized checkpoint semantics affected |
| B12 | Kafka purge / retention | `helper/prod/kafka/prod-kafka.sh:627-648` (purge), `:95-97,519,528-532` (3-day default), `:553-560` (`cmd_check`); reset callers `prod-order.sh`/`prod-social.sh`/`prod.sh` | `kafka-topics --delete` + recreate on operator reset; runtime retention 259200000 ms | Operator reset is legacy/emergency explicit exception (R9). Runtime pruning must not rely on Kafka as archive; node floor/offset bootstrap at `prune/blocks` per R9 | Purge is fail-closed (broker/controller check in `cmd_check`); never run on a live node as routine pruning; record offsets/floor mapping in the operator evidence |
| B13 | `prod-order-reset.sh` / `prod.sh reset` destructive reset | `helper/prod/prod-order.sh`, `helper/prod/prod.sh` | Stops containers, drops DB, purges Kafka, recreates tokens with issuer keys | Explicit exception: legacy/emergency only; retire after A replacement runbooks pass | Requires explicit operator approval and go/no-go gates; not part of runtime history reduction |
