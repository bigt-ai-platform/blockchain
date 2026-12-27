# Consensus state snapshots, history compaction and prod-reset integration

**Status: plan only. No code, no running-chain change.**
Date: 2026-12-23. Revised: 2026-12-27.
Related: `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`,
`plan/fresh-reset-l0-order.md`, `plan/branch-derived-state-design-2026-12-13.md`,
`plan/consensus-state-snapshot-history-compaction-review.md`, `AGENTS.md`.

**Working direction (2026-12-27): target A+B.** Option A (finalized state
snapshot + snapshot sync + pruning) is the required base. Option B (consensus
era rebase) is the preferred long-term history compaction because it can make
a periodic cut a chain rule rather than an operator reset. B is not safe
without A's deterministic state root and quorum certificate. Production use
still requires explicit operator approval and a fresh genesis where consensus
changes (`AGENTS.md`). The review findings are folded into this revision and
mapped in §16.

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
  together and every external reference to old block/tx hashes is affected;
- the complete block/transaction history is removed by `DROP DATABASE`, which
  is the only current way to stop the database growing with full history.

The goal is to make history reduction a **consensus-verifiable operation**
instead of an operator convention, and to determine whether the reset itself
can become a protocol feature.

## 2. Feasibility verdict

Yes, in two distinct layers. They should not be conflated:

| Layer | What it does | Genesis/chain identity | Needs fresh genesis? |
|---|---|---|---|
| **A-local. Local floor and deeper pruning** | A verified compact checkpoint floor lets local readers stop walking to genesis; nodes prune below their own retained floor | Unchanged | **No**, provided every reader is floor-aware and no wire/consensus rule changes |
| **A-sync. Finalized state snapshot + root/QC + snapshot sync** | Every finalized checkpoint commits a deterministic state root; a fresh node imports a verified snapshot and tails forward; old bodies are pruned | Unchanged chain, but new consensus field/QC and wire format | **Yes**, the commitment/wire change is from genesis |
| **B. Consensus era rebase (reset as a rule)** | A finalized, quorum-attested state snapshot becomes the base of a new era/genesis; old history is not required by the new era | Changes (era id / parent-era hash / new genesis) | **Yes**, explicit user and operator approval |

**Direction:** build A first, because A is both independently useful and the
trust primitive B needs. A reduces storage without changing chain identity and
is the only safe way to prune continuously. B is the preferred target for a
yearly/per-era reduction, but only after A's state root, quorum certificate,
state coverage, snapshot sync and external anchor are proven. A B transition
must reference an A snapshot; it must never depend on an operator CSV, issuer
keys or a hand-run database drop.

**Hard constraint from `AGENTS.md`:** anything that changes L0 consensus,
storage, block acceptance, startup or deployment is high risk and requires
explicit confirmation and (for an existing chain) a new genesis. Nothing in
this plan may be enabled on a running L0 chain without that approval. A
fresh-genesis cut is already required for consensus changes; the plan below
marks every consensus-affecting step as "fresh genesis / explicit approval".

## 3. What already exists, what is missing, and urgent pre-work

Existing building blocks:

- `fullpruned` mode, `BlockPruneService` and `PostgreSQLFullBlockStore`
  block-byte blanking. `pruneBlockBytes` currently blanks only confirmed
  `TRANSFER` and `BEACON` bodies; token, order, contract and other module
  bodies are not covered. The keep window is enforced at startup
  (`requiredKeepChainLength = FINALITY_WALK_STEPS (4096) +
  ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN (512)`;
  with the production 8 slots per epoch this is **4688** chain lengths, while
  `pruneKeepChainLength` defaults to 8192). It guards pending leak boundaries
  and persists a monotonic floor in `posstate prune/blocks`;
- `AncestryCheckpointIndex`, `BranchFacts` and `AncestryFold` (bounded
  ancestry reads, checkpoint folds, branch-derived validator/slash/exit/leak
  state). Some readers already run without old block bodies; they still lack
  a compact, authenticated floor and the lookback window data listed in §4;
- per-epoch election validator snapshots (`SlotService` `posvalidators`),
  finality from embedded attestations, branch facts (`BranchFacts`);
- `BlockStoreService` / `ServiceVerifyReward` confirmation and unwind paths
  with transactional batch writes;
- operational reset scripts and snapshot file formats.

Urgent issues that must not be deferred behind a new root:

1. **`AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000` is cumulative from
   genesis.** Each checkpoint fold carries its whole confirmed prefix, so the
   cap eventually throws `TransientCheckException` for validation and silently
   stops `AncestryCheckpointIndex` snapshot writes. The compact floor must
   replace the full confirmed list with active set plus lifecycle state. This
   is a consensus-read change and needs explicit approval.
2. **`BlockStoreService.cleanUpDo` deletes spent outputs and `spend_index`
   rows 500 reward blocks below the tip, without a finality bound.** If
   finality stalls longer than 500 reward blocks, the state at a finalized
   checkpoint cannot be rebuilt by undoing blocks. Bound this cleanup by the
   finalized checkpoint before implementing checkpoint-scoped roots.
3. **`p2p.prunedBelow` is a static env value defaulting to 0, not the real
   prune floor.** `fullpruned` nodes currently advertise full history over
   P2P while the HTTP path reports the real floor. Fix this independently.
4. **No baseline exists.** Measure table sizes, row counts, Kafka topic bytes
   and startup time before choosing retention numbers.

Missing:

1. **A canonical state commitment and state at checkpoint C.** There is no
   state root over the UTXO set, stake/validator state, bridge/vault state,
   token registry or module state, and current tables hold the state at the
   confirmed tip, not a versioned state at an older finalized checkpoint.
   The checkpoint mechanism must be chosen in Phase 0 (preferred: an
   incrementally updated authenticated state tree, or a checkpoint-scoped
   state copy with undo bounded by finality).
2. **A verifiable snapshot artifact and external bootstrap anchor.** The reset
   CSV/TSV files are operator data, not an attested Merkle/accumulator opening
   against a chain hash. A QC over a snapshot whose validator set comes from
   the same snapshot is circular, so snapshot sync requires an independent
   trusted checkpoint/weak-subjectivity anchor.
3. **Snapshot bootstrap/sync.** A fresh node can only replay blocks from
   genesis; there is no way to import state at checkpoint C and continue from
   C+1, and Kafka must not replay pre-floor blocks into a pruned store.
4. **A compact local fold floor and lookback window.** Reading only a snapshot
   at C plus blocks after C is insufficient for `getActiveStakeDepositsOnAncestryAtPosition`,
   election snapshot lag, finality/justification lookback, bootstrap finality
   lag, leak windows, withdrawal/churn queues, `txreward` and confirmation
   ledgers below C. The floor must carry the required epoch/checkpoint facts
   or retain the corresponding blocks/state.
5. **A consensus era-transition rule.** No protocol concept of carrying state
   across a rebase; the current reset needs issuer keys and only preserves
   token UTXOs.
6. **History-retention tooling and state-coverage rules.** Kafka mirror
   retention is `-1`, `pruneBlockBytes` covers only two body types, and there
   is no per-table classification of consensus state, derived indexes,
   node-local state and intentionally dropped module state.
7. **A complete bridge/vault and `pos_state` inventory.** `vault` is required
   for peg-in replay protection and peg-out release; `pos_state` holds
   consensus/safety state (`casper`, `randao`, `duty`, `attestation_guard_*`,
   `stakeact`, `stakeconf`, `posexit`, `posslash`, `leak`, `ancckpt`,
   `brfact`, `genesis`, `bridge_confirm`, `valkey`, and related proofs). A
   snapshot that omits these can double-mint, lose a peg-out or make a
   restored validator sign without its guard.

## 4. Core primitive: Finalized State Snapshot (FSS)

Define one snapshot object used by A and B.

```
FinalizedStateSnapshot {
  version,                    // snapshot format version
  schemaVersion,              // store schema / codec version
  ruleVersion,                // consensus rule set (root + validation)
  chainId,
  eraId,                      // 0 or current era id (B uses it for domain separation)
  parentEraHash,              // empty in A, previous era checkpoint in B
  genesisHash,                // chain identity
  checkpointHash,             // finalized beacon block hash
  chainlength, slot, epoch,   // position of the checkpoint
  parametersDigest,           // NetworkParameters/consensus parameter digest
  stateRoot,                  // canonical root over all included state
  stateCoverageDigest,        // digest of the explicit include/exclude manifest
  prevCheckpoint,             // previous FSS root/hash (chaining)
  validatorSetRoot,           // active set committed at checkpoint
  lookbackRoot,               // post-finalized lookback facts (see §12 and §5.2)
  modules: { name -> { version, root, chunkManifest } },
  quorumCertificate           // finality proof over the checkpoint/stateRoot
}
```

State components, in order of inclusion:

- **Core UTXO state:** all confirmed unspent outputs keyed by outpoint
  (tx hash + index), script, token id, amount, confirmation position; spent
  outputs must be provably absent (no resurrection). Include the confirmation
  ledger, `spend_index`, `txreward`/confirmation records needed by readers at
  the floor, not just the visible output rows.
- **Bridge/vault state:** `vault` rows (chainId, source outpoint, peg-in block
  hash, amount, token, owner, spent), bridge anchor/lock/release records and
  cross-chain replay markers. Omitting these can re-mint an L0 lock or lose a
  peg-out record; reconcile locks, vault records and L1 mints at the cut.
- **Token and stablecoin state:** token metadata, token id -> creation
  identity, multisign/domain authority, total supply, stop/decimals/
  classification, stablecoin policy rows and the exact current policy state.
- **Stake/validator and consensus-safety state:** active/slashed/exiting
  deposits, bonds, activation and withdrawable epochs, leaks, pending churn,
  genesis seeds, slash/exit evidence and progress, `duty` and
  `attestation_guard_*` rows, RANDAO seed/withholding state, election
  snapshots and finality/justification facts. A restored validator must not
  lose the guard that prevents conflicting signatures.
- **Lookback state:** the epoch/checkpoint window required by the constants in
  §12 (election snapshot lag, attestation/finality lookback, bootstrap finality
  lag, leak window, churn, withdrawal/challenge and confirmation ledgers).
  Either carry this state in `lookbackRoot` or retain the blocks needed to
  derive it below the cut.
- **Module state:** orders, matching, predictions, contract/EVM accounts and
  storage, stablecoin policies, security actions, DID/other module rows, as
  selected per chain. Each module exports a versioned codec from its own store.

### 4.0 State at checkpoint C, not at the tip

The current store holds `outputs`, `pos_state`, `vault` and module tables at the
confirmed tip. `cleanUpDo` may already have deleted spent history below the
tip. A root computed from those tables would describe the tip, not checkpoint
C, and two nodes with different confirmation progress would disagree.

The design must choose and test one mechanism in Phase 0:

- **Preferred:** an incrementally maintained authenticated state tree (or
  versioned per-beacon root/accumulator) updated in the confirm/unconfirm
  paths, so the root at a finalized checkpoint is a pure function of the
  committed ancestry. Bound `cleanUpDo` and all history deletion by the
  finalized checkpoint.
- **Fallback:** a checkpoint-scoped state copy written at the finalized
  boundary, with undo/forward replay available until the copy is verified and
  pinned. It must not depend on node-local columns or on the current tip.

Explicitly exclude node-local/runtime fields from the codec: `spendpending`,
`spendpendingtime`, mempool/batch queues, `chainblockqueue`, `lockobject`,
`myserverblocks`, `transactionstatus`, notification delivery/nonce tables,
access/runtime caches and unordered/order-by-map artifacts. The canonical
encoding must list every included column and its type; unknown extra columns
or schema versions fail closed.

### 4.1 Commitment rule

At an epoch boundary, validators commit the `stateRoot` of the latest finalized
checkpoint **on that boundary beacon's own ancestry**. The preferred wire shape
is a field in the epoch-boundary beacon's `SlotData`/commitment: existing
attestations already sign beacon hashes, so finalizing that beacon certifies
the root without inventing a second vote type. The snapshot/QC must still ship
the individual ML-DSA signatures; budget their size. If a separate checkpoint
vote extension is chosen instead, it must use the same finality threshold and
be validated against the ancestry-derived active set.

The root field must be named and versioned distinctly from the existing
`dagStateRoot` (which is the fork-choice GHOST root captured at proposal
time). Bump `SlotDataCodec` and update `ServiceBaseCheck` /
`ServiceVerifyReward`. A **wrong root is Invalid**; a **missing or unreadable
local state is defer/retry**; a missing or invalid QC on snapshot import is
refused. Never treat a wrong root as "defer forever".

Because this changes consensus data, shipping it on a running chain requires a
fresh genesis and one coordinated image (or an explicitly designed mechanism
approved by the user). There is no runtime toggle/activation height.

### 4.2 Canonical encoding and manifest

The state root commits to:

- every included value with an explicit canonical encoding (fixed-width
  integers/big integers, length-prefixed bytes, UTF-8 strings, NULL vs empty,
  boolean and map ordering), plus the schema/rule/parameters/snapshot versions;
- deterministic key ordering (binary key bytes, not Java object or hash-map
  iteration order) and deterministic chunking;
- presence **and absence** where absence is meaningful (spent outputs,
  deleted module rows, non-active validators);
- a per-module manifest and a coverage digest that names every table and
  namespace as included, recomputed, or intentionally dropped (§4.3).

### 4.3 State coverage matrix (must be explicit)

The snapshot specification must classify every table and `pos_state` service
before implementation. At minimum:

| Class | Examples | Rule |
|---|---|---|
| Consensus/state to carry | `outputs`/UTXO, confirmation and spend ledgers, `vault`, token/stablecoin rows, `casper`, `randao`, `duty`, `attestation_guard_*`, `stakeact`, `stakeconf`, `posexit`, `posslash`, `leak`, `genesis`, `bridge_confirm`, `valkey`, `ancckpt`, `brfact`, `postx`, slash/exit evidence and progress | Canonical root and snapshot import |
| Module state to carry (full carry or declared subset) | orders, matching, predictions, contract/EVM state, security snapshots/actions, DID/social/payment rows | Versioned module codec, root and manifest |
| Derived/recomputable | `AncestryCheckpointIndex`, `BranchFacts`, `ValidatorPubkeyIndex`, order/contract indexes, `spend_index` where derivable | Rebuild after import, or carry when needed for deterministic startup; never mix with a mutable cache |
| Node-local/runtime, excluded | mempool/batch, `chainblockqueue`, `lockobject`, `myserverblocks`, `transactionstatus`, notification delivery/nonce, `spendpending*`, access tables, Kafka offsets | Not in root; reset or reinitialize on import |
| Intentionally dropped (must be listed in the signed migration note) | any module not selected for the era, non-consensus analytics | Explicitly declared, never silently absent |

The first implementation must include the bridge/`vault` and safety-critical
`pos_state` rows. A minimal snapshot cannot be called safe if it omits either.

## 5. Option A: snapshot bootstrap and pruning

A has two distinct milestones: **A-local** (Phase 3a) ships a compact floor and
deeper local pruning without changing the wire format; **A-sync** (Phase 3b)
adds committed roots, quorum certificates and snapshot sync and therefore
requires a fresh genesis / coordinated image.

### 5.1 New-node snapshot sync (A-sync)

1. **Load and verify an independent trust anchor first.** The node must have a
   trusted weak-subjectivity/checkpoint hash from config, genesis, or an
   operator-supplied anchor that is no older than the retention window. A
   snapshot's QC is circular if its validator set is taken from the same
   snapshot, so a missing or stale anchor refuses sync instead of trusting a
   forged validator set.
2. A new node asks peers for the highest finalized FSS at or before the anchor
   (checkpoint hash, chainlength, stateRoot, QC, manifest, coverage digest).
   It refuses a snapshot whose genesis, era, chain parameters, schema/rule
   version or anchor binding does not match.
3. It verifies the QC against the **anchored** validator set, verifies the
   manifest and every content-addressed chunk, and imports into a staging area
   (never directly into the live store). A forged validator set, wrong root,
   missing QC, partial chunk or conflicting checkpoint aborts with no writes.
4. It imports atomically into every module store, records the snapshot floor
   `(checkpointHash, chainlength, stateRoot, coverage)` and starts block sync
   at `chainlength + 1`. It is read-only and accepts no validator duty until it
   has verified state and caught up to the live tip.
5. Kafka/notify offsets and derived indexes are initialized at the floor so a
   new consumer group cannot replay pre-floor blocks into a pruned store. If no
   valid snapshot is available, fall back to existing full sync.

The existing store factory/module split is preserved: `BlockStoreInterface`
stays chain-agnostic; core UTXO/stake/token/bridge import lives in the module
store (or shared store where appropriate); module capability interfaces expose
versioned export/import. No module-specific methods are added to
`BlockStoreInterface`.

### 5.2 Compact local floor and lookback (A-local and A-sync)

`AncestryFold`, finality/justification, the election snapshot reader, fork
choice, leak replay and confirmation readers must start at a compact floor, not
by carrying the full confirmed list. The floor contains at least:

- the active validator set and lifecycle/activation/churn state;
- stake confirmation, slash/exit, leak and duty/attestation-guard facts;
- the finalized checkpoint, justification source/target, RANDAO/seed and
  election-snapshot facts for the lookback window;
- the `BranchFacts`/checkpoint-index linkage needed to prove the floor is on
  the anchor's ancestry.

The existing `MAX_CONFIRMED_BLOCKS = 200_000` full-list fold must be replaced
or bounded by this compact floor before any deeper pruning. A-local can accept
a locally derived floor that satisfies the same deterministic checks; A-sync
also verifies the committed `stateRoot`/coverage. Requests for positions below
the floor return a deterministic pruned/deferred result, never a node-local
fallback. A finalized checkpoint below the floor cannot be reorged; the finality
rule must enforce that sibling branches below it are never adopted.

### 5.3 Pruning, retention and measurements

- First fix `BlockStoreService.cleanUpDo` so spent-output/history deletion is
  bounded by the finalized checkpoint, not by `tip - 500` reward blocks.
- Expand pruning beyond `pruneBlockBytes`, which currently blanks only
  `TRANSFER` and `BEACON` bodies. Token, order, prediction, contract, security,
  bridge and other module bodies need explicit coverage or a documented
  archive-only policy. A "pruned" ORDER chain that keeps token/order bodies may
  not save the expected space.
- Keep headers/hashes, reward-chain links, checkpoint roots, manifests,
  quorum certificates, anchor proofs and the lookback window. Full bodies are
  optional on archive nodes.
- Keep a retention window covering finality/attestation lookback, bootstrap
  finality lag, election lag, leak windows, churn/activation and the
  withdrawal/challenge window plus margin; do not shrink the current 4688-step
  L0 keep window until the compact floor is tested. State root computation and
  pruning must be bounded, incremental/cached and benchmarked.
- Run pruning as a crash-safe, batched, resumable job. Persist the floor only
  after the batch commits; keep a backup/export and an archive node copy.
- Replace the static `p2p.prunedBelow` env with the real persisted floor and
  advertise snapshot service bits. Snapshot serving has chunk/rate limits,
  hash verification and an explicit age policy.
- Kafka mirror topics currently use infinite retention. Define a compacted or
  bounded retention policy, or explicitly keep Kafka as the archive. A pruned
  node must suppress pre-floor replay; do not silently drop topic data without
  an operator runbook.
- Establish a baseline before choosing numbers: table/row sizes, Kafka bytes,
  `fullpruned` savings, `ConsensusHistoryPreflight` startup cost, root
  computation time and snapshot sync bandwidth.

### 5.4 State coverage decision

The detailed classification is in §4.3. The minimum acceptable snapshot for
history/UTXO reduction is core UTXO + confirmation ledgers + bridge/`vault` +
token/stablecoin current state + stake/validator/leak/duty-guard state +
lookback/election/finality facts. The full-state option adds orders, matching,
predictions, contract/EVM, security/DID and other module rows.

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

## 6. Option B: consensus era rebase (prod-reset as a protocol rule)

B is the target once A is proven. It replaces the operator reset with a
consensus-verifiable era boundary: a finalized checkpoint is certified by the
same quorum rule as an epoch, and its state snapshot becomes the base of the
new era. This is the protocol analogue of epoch finality applied to history:
the new era trusts a certified final checkpoint instead of trusting an operator
CSV or replaying genesis.

B must not be implemented as a wrapper around `prod.sh reset`. A manual reset
can still be kept as an emergency recovery tool, but it is not the era rule.

### 6.1 Transition rule

At a deterministic era boundary (an epoch/height or a quorum-certified
governance decision encoded in chain parameters; **never wall-clock time**):

1. The boundary checkpoint's state is finalized and its FSS/stateRoot is
   computed on that ancestry (A's primitive). The root/coverage manifest must
   be reproducible by at least two independent nodes.
2. Validators certify `stateRoot`, `checkpointHash`, previous-era hash, next
   era id and the carried-state manifest with a quorum certificate using the
   same finality threshold as ordinary epochs. A missing, conflicting or
   wrong root invalidates/aborts the transition.
3. The new era's genesis/header commits: era id, parent-era hash, previous
   checkpoint hash, state root, coverage digest, chain parameters, schema/rule
   versions and initial validator set. Old-era messages, transactions,
   attestations and proofs are domain-separated by era id/parent hash.
4. Every node stops at the same boundary, imports or derives the certified
   state, verifies the root and starts the new era. Nodes that cannot verify
   abort and keep the old era intact; they do not start a partial new era.
5. The old era is retained as an archived, non-canonical history with its
   headers, certificates and snapshot proofs. Old bodies may be pruned from
   active nodes only under the archive policy.

State carryover choices:

- **Minimal carry:** UTXO + token/stablecoin current state + stake/validator and
  safety guard state + lookback/election/finality facts + bridge/vault state.
  This already removes manual issuer-key recreation and manual re-staking.
- **Full carry:** all selected module state from §4.3 (orders, matching,
  predictions, contract/EVM, security, DID, social, payment).

Validator continuity is part of the transition: carried stake rows keep their
activation/slash/exit status, and the initial validator set is committed in
the new era genesis. If a fresh bootstrap set is deliberately chosen instead,
the rule must specify the deterministic re-stake list and quorum certificate;
it must not depend on an operator typing a new list.

### 6.2 Era identity and domain separation

The era specification must define and test:

- block, transaction, attestation and checkpoint signature domains include
  chain id, era id and parent-era hash, or an equivalent replay domain;
- `SlotData`, `BeaconCommitment`, RANDAO seeds, duty guards, election
  snapshots, finality checkpoints and P2P handshake include the era identity;
- whether chainlength/slot/epoch counters restart at the era genesis or
  continue with an explicit era-offset. A silent reset can make old signatures
  or slot commitments replayable and make old block references ambiguous;
- transaction validity across the boundary: which pending transactions are
  invalidated and how wallets re-sign under the new era id;
- old block/tx hash references remain resolvable through the archive or
  return a deterministic era/pruned error, never an empty or partial result.

### 6.3 Differences from the current operator reset

| | Current `prod.sh reset` / `prod-order-reset.sh` | Consensus era rebase |
|---|---|---|
| Trust | operator CSV/TSV + node 0 | quorum-signed state root over a finalized checkpoint |
| Boundary | operator stops containers | deterministic era boundary + transition certificate |
| Token re-creation | issuer keys + fee key + signed transactions | carried by snapshot; no issuer keys |
| State coverage | BIG + non-BIG UTXOs + token metadata | explicit manifest, bridge/vault and safety state included |
| History | DB drop + Kafka purge | old era pruned/archived below the cut |
| Determinism | operator files must match | root is deterministic from state and chain parameters |
| Chain identity | new genesis from operator files | explicit era hash / parent-era link |
| Validator continuity | manual re-staking and duty migration | carried stake/guards or deterministic bootstrap |
| Failure handling | partial reset can strand chains | fail closed, old era remains intact |

### 6.4 External impact and abort conditions

Before B can run on a production chain:

- L0 vault locks, `BridgeService.processPegInFromL0`, peg-in replay records,
  L1 mint/peg-out records and anchors must be included in the state manifest
  and reconciled across chains. No lock/mint/peg-out discrepancy may cross the
  cut.
- All chains in one bridge generation (L0 and each L1) must transition in one
  coordinated era. Bridge bootstrap specs and light-client checkpoints include
  the era identity, and old-era proofs cannot be replayed.
- External indexers, explorers, wallets, APIs, contract/EVM addresses and
  storage, order/prediction references, stablecoin/security/DID state and
  block/tx hash consumers need explicit migration or deterministic pruned
  errors.
- A certified archive of the old era shall be retained. Active nodes may
  prune old bodies only after the new era is verified and finalized.
- **Abort and keep the old era intact** if the state root mismatches, the QC
  is missing or conflicting, any module snapshot is unreadable, finality is
  stalled, a deep reorg/quarantine is active, a leak/slash/exit/bridge
  transition is unaccounted for, or the image/schema/parameters differ.
- A yearly schedule, if chosen, is a fixed chain-parameter epoch/height or a
  certified governance decision, not a local cron expression. The first
  production attempt should use a short coordinated fence/pause while the
  mechanics and external migration are proven.

## 7. Implementation touchpoints

| Area | Candidate locations | Notes |
|---|---|---|
| State encoding/root | `bigt-ai-core` state/root codecs; no module imports | deterministic binary encoding, golden vectors |
| Snapshot SPI/import/export | `bigt-ai-servercore` service interface + `StoreFactory` wiring; module stores implement | `BlockStoreInterface` stays chain-agnostic; module capabilities only |
| Consensus commitment/validation | `ServiceBaseCheck`, `ServiceVerifyReward`, `SlotData`/attestation/`BeaconCommitment` | fresh genesis/explicit approval; no activation gates |
| Fold/finality/election floor | `AncestryFold`, `AncestryCheckpointIndex`, `SlotService`, `CasperService` | `stakesnap` base + checkpoint ancestry check |
| Pruning job | store maintenance/`PostgreSQLFullBlockStore`, `ServerConfiguration` retention config | batched, crash-safe, resumable; keep manifest/QC |
| Sync/P2P | requester/sync services, `P2PNodeConfig`/handshake/addr, snapshot chunk serving | service bits, chunk limits, fallback to full sync |
| Module codecs | `l1-order-server` (tokens/orders/contract/stablecoin/security), `l1-social-server`, `l1-payment-server` as selected | versioned per module; no cross-module imports |
| L0 | `layer0-server` only after explicit L0 approval and a fresh L0 genesis | L0 is production settlement; do not protrude L1 changes into it |
| Ops tooling/docs | `helper/prod/` snapshot/prune/verify CLIs, `plan/verification/` evidence | retire destructive reset only after replacement runbooks |

## 8. Phased delivery and verification

### Phase 0 - decisions (no code)

Working direction: **A+B**, A first. Record:

1. Confirm A+B target and chain scope (ORDER L1 first for proof; L0 only
   with explicit approval and a fresh L0 genesis). A-local is safe without a
   fresh genesis; A-sync and B require one.
2. State coverage: minimal carry (core + bridge/vault + token/stablecoin +
   stake/validator/guard + lookback) or full carry (add orders, matching,
   predictions, contract/EVM, security, DID, social, payment). Produce the
   §4.3 table with every table/service named, including included vs
   intentionally dropped.
3. **State at checkpoint C mechanism:** incremental authenticated state tree
   vs checkpoint-scoped copy with bounded undo; prove `cleanUpDo` and all
   history deletion cannot delete state needed for C.
4. Root algorithm, canonical encoding, budget and benchmark; commit placement
   (epoch-boundary beacon field preferred, or vote extension), `SlotData`
   version bump and whether wrong root is `Invalid` and missing state is
   defer/retry.
5. Bootstrap anchor: where the independent trusted checkpoint/weak-subjectivity
   hash comes from, max age, refusal when missing/stale, and how a forged
   validator set is rejected.
6. Retention window, archive-node policy, Kafka bounded/compacted retention,
   P2P floor publication and snapshot serving limits.
7. Snapshot completeness: full state vs incremental diffs, authenticated
   absence, per-module codecs, multi-store atomic import and Kafka/notify
   offset reset.
8. B era semantics: deterministic boundary trigger (fixed chain height/epoch
   or certified governance, never wall clock), era id/parent-era hash,
   signature/transaction/P2P domains, counter policy (restart vs continue),
   validator continuity and external reference migration.
9. Baseline measurements (table/row sizes, Kafka bytes, startup time, root
   cost, sync bandwidth) before setting numbers.

### Phase 0.5 - urgent correctness and measurement pre-work

Do not start a state tree on top of known hazards:

- Replace or bound `AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000` cumulative
  confirmed list. Add a regression test past the cap for both validation and
  `AncestryCheckpointIndex` snapshot writes. Consensus-read change: explicit
  approval.
- Bound `BlockStoreService.cleanUpDo` spent-output/`spend_index` deletion by
  the finalized checkpoint instead of `tip - 500` reward blocks.
- Fix `p2p.prunedBelow` to advertise the real persisted floor, not a static
  env value.
- Baseline table/row/Kafka/storage and startup measurements; add tests that
  show which `pruneBlockBytes` body types are and are not blanked.
- Inventory bridge/`vault`, `pos_state` services, safety guards and module
  tables for the §4.3 manifest.

### Phase 1 - canonical state encoding, state at C and root

- Define deterministic codecs and roots for core UTXO/confirmation state,
  tokens/stablecoins, stake/validator/leak/duty-guard/lookback, bridge/vault,
  and selected module state; add golden vectors and cross-JVM/platform tests.
- Implement and test the chosen state-at-checkpoint mechanism. A root computed
  at a past finalized checkpoint must not depend on the current tip or on
  `cleanUpDo` progress.
- Pure-function tests: same chain on two independent PostgreSQL stores gives
  identical root; restart/replay/unconfirm/reconfirm gives identical root;
  pruned vs unpruned derived state agrees.
- Negative tests: tampered/missing/duplicate rows change the root; absent rows
  and spent outputs are encoded; unknown schema/column sets fail closed;
  node-local fields do not affect the root.

### Phase 2 - consensus commitment/validation

- Add the root + quorum certificate to the chosen consensus artifact; validate
  in block/SlotData verification and finality/attestation verification.
- Tests: wrong root rejects as `Invalid`; missing/unreadable local state
  defers/retries; no partial writes; reorg/finality boundary behavior;
  two-node equivalence; forged validator set cannot certify a snapshot.
- Gate: full servercore/core tests, cross-store DB tests, one coordinated
  fresh-genesis test mesh; no activation-height/toggle path.

### Phase 3a - local compact floor and A-local pruning

- Ship the compact fold floor (active set, lifecycle, lookback, election/
  finality/leak facts) with no wire change; replace the 200k confirmed-list
  dependency.
- A-local verified floor can come from locally retained history; no genesis
  change. Add old-range deterministic pruned/deferred errors.
- Only after all consensus readers are floor-aware: prune bodies below
  `finalizedCheckpoint - retention`, preserve headers, roots, manifests,
  certificates and lookback; fix P2P floor and Kafka replay.

### Phase 3b - snapshot sync and A-sync pruning

- Ship the committed root/QC (Phase 2) and snapshot import/export.
- Mandatory independent bootstrap anchor; staged atomic import across core and
  module stores; verify every chunk/manifest against the root and QC; start
  sync at C+1 and remain read-only/inactive until caught up; reset Kafka and
  derived indexes at the floor; fallback to full sync if no valid snapshot.
- Archive serving: chunk limits, range/rate limits, hash verification, age
  policy; tests for tamper, missing QC, wrong anchor, conflicting snapshot and
  crash/rollback. Fresh node from snapshot equals full-replay node at tip.
- Docker fulltest, fault, seed-outage and leak drills; disk/Kafka measurements
  before and after.

### Phase 4 - consensus era rebase (B, target after A)

- Era transition rule, era id/parent-era hash and signature/transaction/P2P
  domain separation, carried state (minimal/full), validator/stake continuity, bridge/
  vault reconciliation, external reference migration (bridge/contracts/token
  identity/wallets/indexers) and archive/audit plan.
- Abort paths leave the old era intact; no deletion before the new era is
  verified and finalized.
- Test network from genesis, multi-node cut drill, yearly-period simulation,
  state/BIG/token/order/bridge preservation tests.
- Explicit user approval + fresh genesis before any production use.

### Acceptance criteria

- A-local: a pruned node verifies all blocks/ancestry/finality/election in the
  retention window identically to a full node; old ranges below the floor
  return deterministic pruned/deferred results; no consensus data is lost.
- A-sync: a fresh node syncing only a verified FSS + tail blocks reaches the
  same state root and tip as a full-replay node; an independent anchor is
  mandatory; a forged validator set, wrong root, missing QC, wrong chain/era or
  partial import is rejected or deferred with no partial writes.
- B: a certified era transition preserves the full declared state manifest
  (including bridge/vault, token/stablecoin, stake/validator guards and
  modules), old-era proofs cannot replay in the new era, and a full node can
  follow the new era from the archive; failure aborts without starting a
  partial era.
- `mvn -B verify`, `helper/check-layer-deps.sh`, and Docker fulltest/fault/
  seed-outage/leak drills pass on one coordinated image.
- Measured storage reduction: complete history tables/topic data shrink as
  configured while state/audit proofs remain verifiable.

## 9. Risks and open questions

1. **Finality/quorum precondition.** A state root is only trusted when the
   checkpoint is finalized. The production topology (3/5 stake per host)
   currently makes strict finality a host-loss halt (`fresh-reset-l0-order.md`
   §3.1); snapshot QC inherits that. Decide whether finality is hardened or a
   different approved certificate is used.
2. **Pruning without consensus proof.** Pruning old blocks before every
   consensus reader is snapshot-floor-aware will break ancestry-derived
   validator/leak/finality/election logic. Phase 3a is gated on Phase 1/2 and
   the compact floor; Phase 3b is additionally gated on the mandatory anchor.
3. **"Reduce history" vs auditability.** If all nodes prune, old history is
   unavailable. Keep headers/commitments + optional archive nodes; decide
   legal/audit retention before deleting Kafka/DB history.
4. **State coverage.** Current reset loses orders/predictions/stakes/contract/
   EVM/stablecoin/security state and does not preserve bridge/vault state.
   Minimal carry already includes bridge/vault, token/stablecoin current state,
   stake/validator guards and lookback; full carry needs all module codecs. A root that
   omits `vault` or `attestation_guard_*` is unsafe.
5. **Chain identity and external references.** Any B transition changes
   genesis/era and old block/tx hashes; bridge peg-out, anchors, indexers and
   wallets need explicit migration (already a known reset limitation in
   `l0-reset.md` §4).
6. **State at checkpoint C.** A root from the current tip can be unavailable
   or divergent after `cleanUpDo`/different confirmation progress. The chosen
   mechanism must be versioned, bound by finality and tested on pruned stores;
   it is the main architectural blocker (review finding B1).
7. **Wrong root vs missing state.** Wrong root, missing QC, wrong anchor or
   conflicting snapshot is invalid/refuse; missing/unreadable local state is
   defer/retry (review finding B2). Mixing these lets a node wait forever or accept an
   invalid chain.
8. **Trust anchor.** Snapshot sync must not derive its validator set only from
   the snapshot it is verifying. A mandatory external trusted checkpoint and a
   forged-set negative test are required (review B3).
9. **Performance.** State root computation over the full UTXO/module sets per
   checkpoint must be incremental/bounded and benchmarked; snapshot chunk
   sizes and sync bandwidth need limits.
10. **L0 scope.** Applying any of this to L0 changes production settlement
    consensus/storage and requires explicit confirmation and a fresh L0
    genesis; L1 ORDER is the safer first proving ground.

## 10. Rough order of effort (indicative only)

Working direction is A+B, A first:

- Phase 0 decisions/spec and §4.3 manifest: 2-4 days
- Phase 0.5 urgent bounds/measurements: 1-3 days (depends on approval for
  consensus-read cap change)
- Phase 1 canonical encoding, state at C, root: 2-4 weeks
- Phase 2 consensus commitment + tests: 2-4 weeks
- Phase 3a local compact floor/A-local pruning: 1-3 weeks
- Phase 3b snapshot sync/A-sync pruning + anchor + drills: 2-4 weeks
- Phase 4 era rebase (B, target after A): 3-6+ weeks (module coverage and
  external migrations dominate)

No implementation should start against a running chain before the Phase 0
decisions, the §4.3 state manifest and the resulting fresh-genesis plan are
confirmed. L0 remains production settlement; use ORDER L1 for the first
proving ground unless the operator explicitly approves L0.

## 11. Review of deployed PoS systems: history reduction and reset risk

This is a cross-system sanity check for the design above. Exact parameters
vary by network and release; the pattern is what matters.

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

Common conclusions:

1. **Production PoS chains separate two operations.** Local pruning / state
   snapshot sync is a normal online operation; a chain-identity reset is a
   rare, coordinated, governance/socially approved new-genesis event.
   Dropping the whole canonical history as a routine consensus operation on a
   live mainnet is not the norm.
2. **Every fast-bootstrap path needs a trust root.** The strongest is a
   quorum/finality certificate over a deterministic state root; the weaker
   fallbacks are a trusted light-client header, a weak-subjectivity checkpoint
   (a socially distributed hash), or an operator snapshot (what
   `prod-order-reset.sh` uses today). Our FSS plan should use the quorum root
   as the primary anchor and require an explicit bootstrap checkpoint
   (operator/known hash) only to bound long-range trust.
3. **Long-range attacks are the key PoS-specific risk.** A new node that
   does not know recent history cannot tell which of two histories is
   canonical solely from current validator keys. Ethereum-style weak
   subjectivity, Cosmos trust heights, Algorand catchpoints, Cardano/Mithril
   certificates and stake unbonding/slashing all exist to bound this. A
   snapshot older than the unbonding/challenge window is not safe to accept
   without an independent trusted anchor.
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
afterthought:

| Mechanism | Current bound/constant | Consequence for reset/pruning |
|---|---|---|
| Slots per epoch | `NetworkParameters` default `32`; production `MainNetParams` **8** (`setSlotsPerEpoch(8)`) | Choose the snapshot cut on a **chain/epoch boundary** (`slot % slotsPerEpoch == 0` / epoch-start beacon), not an arbitrary chainlength; do not hard-code 32 in snapshot math |
| Election snapshot lag | two epochs (`slot/slotsPerEpoch - 2` / parent chain epoch - 2) | The epoch whose snapshot is needed at the cut must have its boundary beacon and snapshot material available in the snapshot/retention |
| Finality/attestation lookback | `ATTESTATION_LOOKBACK_EPOCHS = 10` | A pruned node must still be able to prove finality/justification from recent ancestry; the snapshot floor must seed the fold/justification state, or retain at least this window |
| Bootstrap/finality closure | `BOOTSTRAP_FINALITY_LAG_EPOCHS = 4`; `everFinalizedOnAncestry` capped at `EVER_FINALIZED_MAX_STEPS = 4096` steps | A chain beyond the step cap that cannot prove finality from recent ancestry treats the ancestry as closed; the snapshot floor must carry the finalized marker/proof so a pruned/mature chain does not reopen bootstrap or stall |
| Bounded ancestry walk | `AncestryFold.MAX_ANCESTRY_WALK = 4096` reward steps, segmented folds | A mature chain cannot walk to genesis on every read; after pruning, every read must start from a verified checkpoint/snapshot floor |
| Confirmed-list fold cap | `AncestryFold.MAX_CONFIRMED_BLOCKS = 200_000`, cumulative from genesis | **Urgent:** a mature chain eventually fails validation and stops checkpoint-index writes; replace with the compact floor (Phase 0.5) |
| History cleanup window | `BlockStoreService.cleanUpDo` deletes spent outputs/`spend_index` 500 reward blocks below tip, not tied to finality | **Urgent:** finality stall beyond 500 blocks makes the checkpoint state unrecoverable by undo; bound by finalized checkpoint |
| P2P prune advertisement | `p2p.prunedBelow` is a static env value defaulting to 0; real floor is in `prune/blocks` | Mis-advertises full history from pruned nodes; fix to use real persisted floor before pruning |
| Checkpoint index stride | `AncestryCheckpointIndex.CHECKPOINT_STRIDE = 1024` chainlengths | Snapshot cuts should align with (or explicitly bridge) checkpoint folds; verify the retained checkpoint is on the anchor's ancestry |
| Prune keep window | `requiredKeepChainLength = 4096 + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + 512`; on 8-slot production chains = **4688**, while `pruneKeepChainLength` default = 8192. `FINALITY_WALK_STEPS` duplicates `EVER_FINALIZED_MAX_STEPS` and `MAX_ANCESTRY_WALK` | Define how the snapshot floor changes this validation and whether the three 4096 steps become one chain parameter; do not shrink the keep window before the fold floor is tested |
| Activation delay | `MAX_SEED_LOOKAHEAD = 4`, activation = deposit epoch + 5 | Pending deposits in the activation window are state; snapshot must carry deposited/queued/activation state, and the cut should not land mid-transition without committing it |
| Churn/deferred transitions | `PosTransitionService` apply order `(position, hash)`, pending queues and `x_` markers | Snapshot must include pending transition state or choose a cut after queues drain; otherwise a replay from snapshot diverges from a full node |
| Slash/exit withdrawal delay | `WITHDRAWAL_DELAY_SLOTS = 8192`; `withdrawalDelayEpochs = ceil(8192 / slotsPerEpoch)`. On 8-slot production chains this is **1024 epochs (~27.3 h at 12 s slots)**; the `WITHDRAWAL_DELAY_EPOCHS = 256` constant is the 32-slot value and must not be assumed | Unbonding/challenge window is a design input for snapshot age and long-range trust; ~27 h is much shorter than typical weak-subjectivity windows (Ethereum-style weeks), so an explicit trusted anchor is mandatory |
| Inactivity leak | starts after finality delay >4 epochs; leak deltas/basis state | A leak-in-flight epoch is state; snapshot must include applied/pending leak state, and reset should not cut in the middle of an unreverted leak |
| Slot/chain epoch domain | wall-clock slot epoch uses fixed offset; chain epoch uses reward chainlength / slotsPerEpoch | If an era rebase resets chainlength/slot numbering, signatures, `SlotData`, `BeaconCommitment`, RANDAO seeds and `NetworkParameters` need era/domain separation; if it continues numbering, old block references and pruned positions need explicit floor semantics |
| Finality topology | current production topology puts 3-of-5 L0 stake (and 2-of-5 ORDER) on one host; losing that host leaves 3/5, which the strict `>2/3` rule does not accept (`fresh-reset-l0-order.md` §3.1) | A finalized-quorum snapshot cannot be produced while finality is stalled; snapshot QC inherits the strict-finality/topology risk. Resolve the topology or explicitly define the approved certificate before relying on snapshot cuts |

Chain-length risks in plain terms:

- **Long-chain replay is not the only issue.** Hash/stake validators can stay
  consistent over a short chain, but after >4096-step ancestry segments,
  pruning or a reset breaks every read that assumes "walk to genesis". The
  snapshot floor must be a first-class chain fact before any pruning beyond
  the current byte-blanking `fullpruned` mode.
- **A reset changes the time/position domain.** Reward chainlength, chain
  epoch, slot epoch, RANDAO seed, election snapshots, finality windows and
  inactivity-leak epochs are all anchored in position. Whether an era keeps
  or restarts those counters must be specified and tested; a silent reset
  would create replayable slot signatures/commitments and ambiguous
  checkpoints.
- **Snapshot age is a security parameter.** With 8192 slots (~27 h at 12 s
  on 8-slot chains), a snapshot/checkpoint older than the unbonding/challenge
  window needs an external weak-subjectivity anchor (or a larger unbonding
  period); otherwise an old validator set could sign a competing history. The
  anchor is mandatory in Phase 3b regardless of snapshot age.

## 13. Conditions for a safe reset (gate checklist)

### 13.1 For a node-local prune/snapshot bootstrap (Option A)

Phase 3a (A-local floor/prune) changes no wire format and does not stop the
chain. Phase 3b (A-sync root/QC/snapshot sync) is a consensus data change and
requires a fresh genesis and the coordinated-image decision. Do not start
either below its gates:

- [ ] A finalized checkpoint exists and is beyond the retention/lookback
      windows; its state root is committed and has a valid quorum certificate
      (Phase 3b). The root is for state at that checkpoint C, not the tip,
      and deletion/`cleanUpDo` is bounded by finality.
- [ ] Snapshot sync has a mandatory independent trusted anchor (recent
      weak-subjectivity checkpoint/genesis config); a snapshot cannot supply
      its own validator-set trust root. A forged-set test exists.
- [ ] The snapshot root is reproducible by at least two independent nodes
      (and by a full replay on a test store); manifests/chunks match; no
      tampered/missing rows.
- [ ] Every consensus reader (AncestryFold, finality/justification,
      election, leak, fork-choice) is snapshot-floor-aware and tested on a
      pruned store before any pruning job is enabled; the 200k confirmed-list
      cap and `cleanUpDo` finality bound are fixed.
- [ ] Retention is >= max(attestation lookback, finality lag, bootstrap
      finality lag, leak windows, activation/churn, withdrawal/challenge
      window) plus margin; archive nodes and Kafka retention policy are
      agreed.
- [ ] DB backup/export exists; pruning is batched, crash-safe and resumable;
      rolling back the floor is impossible after commit, so the manifest/QC
      is retained.
- [ ] P2P advertises the real persisted pruned floor (not static
      `p2p.prunedBelow=0`)/snapshot capability; peers never ask for a range
      below the floor and snapshot serving is rate/chunk-limited. Kafka cannot
      replay pre-floor blocks into a pruned module store.
- [ ] No active reorg/quarantine around the checkpoint; finality is
      advancing; all nodes run the same image/config (no mixed mesh).

### 13.2 For a consensus era reset (Option B) / any chain-identity reset

All of the above, plus:

- [ ] **Explicit user/operator approval** and a fresh-genesis decision (per
      `AGENTS.md`); one coordinated image; no mixed old/new era nodes.
- [ ] The era transition references an independently anchored, finalized A
      snapshot/QC (not an operator artifact); the anchor is not supplied by the
      snapshot being verified.
- [ ] A deterministic trigger boundary is defined and agreed (slot/epoch
      boundary, era id, chain parameters); never wall-clock or operator
      timing in a consensus rule.
- [ ] The chosen checkpoint is finalized with full quorum (not a stalled or
      ambiguous epoch), and no pending unconfirmed blocks/transitions,
      slash/exit withdrawals, leak epochs, bridge locks/peg-ins/peg-outs,
      order/prediction transitions or contract operations cross the cut.
- [ ] Complete state manifest is agreed: core UTXO set (confirmed/unspent
      only; spent outputs provably absent), token registry/multisign and
      stablecoin policy, stake/bonds/validator/leak/duty-guard state,
      bridge/`vault` locks and replay records, lookback/election/finality
      facts, and every included module (orders, predictions, contract/EVM,
      stablecoin, security/DID) or an explicit signed list of what is
      intentionally dropped. Node-local/runtime tables are excluded.
- [ ] The validator set, stake continuity and initial validator bootstrap
      are specified (no manual re-staking required if state carries stake;
      carried slashed/exited status is preserved).
- [ ] Era/domain separation is specified and tested: chain id, era id,
      previous-era checkpoint hash, block/tx hash domain, `SlotData`/
      commitment domain, P2P handshake and replay protection.
- [ ] External systems are handled: L0 vault locks and peg-in/peg-out
      bridge records, L0 anchors/watchers, external indexers/explorers,
      wallet/API clients, old block/tx hash references, contract addresses/
      storage, and archive/audit copies.
- [ ] Failure-abort rules are defined: if the state root mismatches, the
      quorum certificate is missing/conflicting, any module snapshot is
      unreadable, or the checkpoint loses finality, **abort and keep the
      old era/chain intact**; never start a partial new era or delete old
      data before the new state is verified.
- [ ] Post-cut verification: new era tip finalizes, full-replay vs snapshot
      node state roots match, UTXO/token/module multisets match the snapshot,
      bridge/wallet smoke tests pass, old era archive is checked.

### 13.3 Conditions that must forbid a reset

- finality stalled or two conflicting finalized checkpoints;
- state root divergence between validators/nodes, or an unreadable module
  snapshot;
- active deep reorg/quarantine or an in-flight leak/slash/exit withdrawal
  not accounted for in the state;
- pending bridge lock/mint/peg-out discrepancy, L0/L1 anchor mismatch, or
  unconfirmed control transactions;
- mixed images/configs/genesis/era/chain parameters, or Kafka consumer
  offsets not aligned;
- no archive/backup of pre-reset state or no operator approval for a
  chain-identity change.

## 14. Can the process continue?

| Operation | Chain keeps processing? | Node/operator impact | Conditions |
|---|---|---|---|
| Local pruning of old bodies below finalized snapshot floor (A-local) | **Yes** | Background job; no consensus pause; existing nodes keep producing/attesting | Snapshot floor in all readers; retention >= lookback windows; rollback floor is monotonic; 200k cap/cleanUpDo/P2P fixes |
| New node snapshot sync + tail sync (A-sync) | **Yes, once fresh-genesis image is live** | New node joins from snapshot; peers continue | Mandatory independent anchor; valid QC/root/manifest; fallback to full sync; peers advertise real floor |
| State root commitment at each epoch (A-sync) | **Yes, once shipped in a fresh-genesis coordinated image** | Validators compute/validate root of a finalized checkpoint at an epoch boundary; must not stall because computation is unbounded | Canonical encoding/root deterministic; state at checkpoint C; bounded/incremental computation; **wrong root is Invalid, missing/unreadable state defers**; fresh genesis required |
| Consensus era rebase (B, target after A) | **Yes at a certified era boundary, but not like today's operator reset** | Validators switch at the same deterministic finalized boundary; clients/indexers/bridges need era-aware cutover; first rollout should use a short coordinated fence/pause | Full spec of era boundary, committed A snapshot/QC, domain separation, state carry (incl. bridge/vault), external migration; all nodes one image; old era archived/non-canonical; fail closed on any mismatch |
| Current `prod-order-reset.sh` destructive reset | **No** | Stops containers, drops DB and Kafka, re-creates tokens with keys, re-stakes validators | Emergency/legacy only; replace history reduction with A, then B (era rebase) as the target |

Bottom line: **history reduction can be continuous with snapshot sync and
pruning (A)**. B is the target for periodic history compaction: a
consensus-certified era rebase can make the cut a chain rule instead of an
operator reset, but it is a coordinated boundary event by nature. It must be
built on A's deterministic checkpoint state root and quorum certificate, with
a mandatory external bootstrap anchor and explicit external migrations. The
current operator script cannot be made continuous or trust-minimized without
first introducing those mechanisms.

## 15. Risk matrix and recommended order

| Risk | Severity | Likelihood | Mitigation / decision |
|---|---|---|---|
| Long-range / weak-subjectivity attack on snapshot sync | High | Medium | Snapshot age <= unbonding/challenge window or explicit trusted weak-subjectivity checkpoint; consider longer unbonding; quorum QC over state root |
| Pruning causes consensus divergence between nodes with different local retention | High | High if shipped early | Snapshot floor is consensus fact; all readers seeded at floor; two-store/pruned-node equivalence tests; default full mode until gate passes |
| State-root non-determinism/implementation bug | High | Medium | Canonical codecs + golden vectors + cross-store/cross-JVM tests; independent replay verifier; staged rollout |
| Finality stall / 3-of-5 host topology during reset | High | Medium/High with current topology | Snapshot only at certified finalized checkpoint; harden topology or define approved certificate before L0 use; abort on missing QC |
| Partial/broken state coverage silently losing orders/contract/stablecoin/etc. | Medium/High | Medium | Versioned per-module manifest; explicit "included vs intentionally dropped" list; migration tests and post-cut multisets |
| Snapshot/QC publication and peer trust | High | Medium | Quorum certificate, chain/era binding, chunk/manifest hash checks, multi-peer, rate limits, **mandatory independent bootstrap anchor**, forged-validator-set negative test |
| Wrong root vs missing local state handling | High | Medium | Wrong root/QC/anchor = Invalid/refuse; missing/unreadable local state = defer/retry; no partial writes; test both |
| State at old checkpoint C unavailable/divergent | High | High if root uses tip tables | Incremental authenticated tree or checkpoint copy; bound `cleanUpDo`/pruning by finality; test after cleanup and on pruned stores |
| 200k confirmed-list cap / 500-block cleanup | High | Certain on long chains | Phase 0.5 urgent fixes with regressions before deeper pruning |
| 4x epoch/retention arithmetic error | Medium/High | Medium | Use per-network `slotsPerEpoch`; production is 8, withdrawal ~1024 epochs (~27 h), keep 4688; golden tests |
| Chain-length/replay/domain bug across era or reset counters | High | Low/Medium | Explicit era id/prev-era hash/domain separation; test slot/commitment/replay; decide continue vs reset counters |
| Performance/liveness of computing state root/snapshot | Medium | Medium | Incremental/cached roots at epoch boundaries, bounded chunk work, benchmark; missing-root deferral rules |
| External breakage (bridge peg-out, L0 anchors, wallets, indexers) on era reset | High | Medium/High for B | Migration plan; pause/quiesce bridges; old block/tx hash mapping; archive old era; staged test network |
| Operator error / partial cut / data loss | High | Medium | Gate checklist, preflight/post-verify, backups, fail-closed abort, runbooks; keep old era/archive until verified |

Recommended order: **A-local floor/pruning, then A-sync root + anchored
snapshot sync, then B era rebase** (the working target), with Phase 0.5
urgent bounds/measurements first. B is adopted only after A's deterministic
state-at-checkpoint root, state coverage, trust anchor, snapshot sync and
drills pass; then it becomes the yearly/per-era compaction rule instead of an
operator reset. ORDER L1 is the safer first proving ground; L0 requires
explicit approval and a fresh L0 genesis.

## 16. Review findings resolution (2026-12-27)

This revision incorporates `plan/consensus-state-snapshot-history-compaction-review.md`.
The plan is still design-only; each item below is where the design now
addresses it and what remains before implementation.

| Finding | Resolution in this plan | Remaining gate |
|---|---|---|
| Review B1: snapshot is state at checkpoint C, not current tip; bound spent-output cleanup | §4.0 chooses versioned/incremental authenticated state or checkpoint-scoped copy; §5.3/Phase 0.5 bounds `cleanUpDo` by finality; §4.3 excludes node-local state | Phase 0 mechanism choice + tests across pruned stores, unconfirm/reconfirm and finality stalls |
| Review B2: wrong root is `Invalid`; missing/unreadable state defers | §4.1 and §9 item 7 state the distinction; Phase 2/acceptance tests cover both | Consensus-change approval and fresh-genesis mesh |
| Review B3: trust anchor must be external; forged validator set must fail | §5.1 makes the independent anchor mandatory; §9 item 8, §13.1 and risk matrix require forged-set tests | Phase 0 anchor policy and negative test |
| Review B4: split local floor (no wire change) from consensus/wire snapshot sync | §5 intro and §8 split Phase 3a (A-local, no wire change) and Phase 3b (A-sync, fresh genesis) | Phase 3a gate before Phase 3b |
| Constants: production has 8 slots/epoch, withdrawal ~1024 epochs, keep 4688 | §12 corrected; §3/§5 use the production values and flag the static `prunedBelow=0` | Golden tests and no hard-coded default |
| Module coverage / bridge-vault / pos_state | §4.3 inventory includes `vault`, bridge records, token/stablecoin, stake/safety guards and module classes | Phase 0 complete table/service manifest |
| `MAX_CONFIRMED_BLOCKS=200_000` stops folds | §3 urgent item 1, §12 table, Phase 0.5 and risk matrix | Explicit approval for the consensus-read change and a regression beyond the cap |
| `cleanUpDo` 500-block historical cleanup | §3 urgent item 2 and Phase 0.5 | Bound by finalized checkpoint |
| P2P static floor / Kafka infinite retention / byte-blanking scope | §5.3, §3 urgent items 3-4, Phase 0.5/3a | Real persisted floor, Kafka policy, baseline measurements |
| B was described as optional and manual-reset-like | §2, §6 and §16 make A+B the working target; B is a certified era-transition rule referencing an anchored A snapshot, not `prod.sh reset` | Explicit operator approval and fresh genesis before any production use |

Still open and requiring a human decision before code: exact state-at-C
mechanism and root algorithm/performance budget; minimal vs full module coverage;
bootstrap anchor source/max age; retention/Kafka/archive policy; yearly era
boundary rule (fixed chain parameter vs certified governance); and whether
L0 is approved after the ORDER L1 proving ground.
