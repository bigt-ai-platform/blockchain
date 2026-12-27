# Consensus state snapshots, history compaction and prod-reset integration

**Status: plan only. No code, no running-chain change.**
Date: 2026-12-23
Related: `plan/fresh-reset-l0-order.md`, `plan/branch-derived-state-design-2026-12-13.md`,
`helper/prod/prod-order-reset.sh`, `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`,
`AGENTS.md` (L0/L1 separation, consensus confirmation rules).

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
| **A. Finalized state snapshot + prune/snapshot sync** | Every finalized checkpoint commits a deterministic state root; new nodes bootstrap from a verified snapshot and prune old bodies | Unchanged (chain continues, history is compressed and partly pruned) | A-local (locally derived fold floor + deeper pruning) is additive; A-sync (committed root/QC in a consensus artifact) changes the wire format and therefore needs a fresh genesis |
| **B. Consensus era rebase (prod-reset as a rule)** | A finalized, quorum-attested state snapshot becomes the base of a new era/genesis; old history is no longer required by the new era | Changes (era id / new genesis) | Yes, explicit user decision |

**Recommendation:** build the shared primitive (A: finalized state snapshot and
state root) first, ship pruning/snapshot sync, and only then decide whether a
consensus era rebase (B) is needed. B is not required to reduce stored
history; A already removes the need for full-history replay and lets old
blocks be pruned safely. If B is wanted, it can reuse the same snapshot
format/root/QC instead of inventing a second reset path.

**Hard constraint from `AGENTS.md`:** anything that changes L0 consensus,
storage, block acceptance, startup or deployment is high risk and requires
explicit confirmation and (for an existing chain) a new genesis. Nothing in
this plan may be enabled on a running L0 chain without that approval. A
fresh-genesis cut is already required for consensus changes; the plan below
therefore marks every consensus-affecting step as "fresh genesis / explicit
approval".

## 3. What already exists and what is missing

Existing building blocks:

- `fullpruned` mode, `BlockPruneService` and `PostgreSQLFullBlockStore`
  block-byte blanking (`isPrunedServermode`, `isBlockPruned`, `fullpruned`
  settings). `BlockPruneService` already prunes against the finalized
  checkpoint (`finalizedChainLength - pruneKeepChainLength`, default 8192),
  enforces `requiredKeepChainLength = FINALITY_WALK_STEPS (4096) +
  ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN (512)` at
  startup, guards a pending leak boundary, persists a monotonic prune floor
  (`posstate prune/blocks`), and advertises `fullpruned` to peers through
  `SeedRegistryRegistrar`/`RequesterSeedDiscovery`;
- `AncestryCheckpointIndex` and `AncestryFold` (bounded ancestry reads,
  checkpoint folds, branch-derived validator/slash/exit/leak state);
- per-epoch election validator snapshots (`SlotService` `posvalidators`),
  finality from embedded attestations, branch facts (`BranchFacts`);
- `BlockStoreService` / `ServiceVerifyReward` confirmation and unwind paths
  with transactional batch writes;
- operational reset scripts and snapshot file formats.

Missing:

1. **A consensus state commitment.** There is no canonical state root over
   the UTXO set, stake/validator state, token registry or module state, and
   no vote/checkpoint that proves what the state is at a finalized height.
2. **A verifiable snapshot artifact.** The reset CSV/TSV files are operator
   data, not an attested Merkle/accumulator opening against a chain hash.
3. **Snapshot bootstrap/sync.** A fresh node can only replay blocks from
   genesis; there is no way to import a state at checkpoint C and continue
   from C+1.
4. **A fold floor that lets pruning go below the 4096-step walk window.**
   `BlockPruneService` already prunes against finality, but only safely because
   the keep window retains `4096 + lookback + margin` reward blocks. The
   ancestry/finality/election/leak readers have no snapshot floor (see
   `branch-derived-state-design-2026-12-13.md` §6e,
   `stakesnap_<checkpointHash>`), so shrinking the keep window without that
   floor breaks branch-derived consensus reads. The existing keep window is a
   safe baseline, not an absent policy; the plan must state whether the floor
   replaces it (and how `pruneKeepChainLength` and its startup guard change)
   or coexists with it.
5. **A consensus era-transition rule.** No protocol concept of carrying state
   across a rebase; the current reset needs issuer keys and only preserves
   token UTXOs.
6. **History-retention tooling** across DB tables and Kafka (Kafka mirror
   retention is `-1`; the reset currently purges topics out of band).

## 4. Core primitive: Finalized State Snapshot (FSS)

Define one snapshot object used by both A and B.

```
FinalizedStateSnapshot {
  version,
  chainId,                    // L0 / ORDER / SOCIAL / PAYMENT / contract
  era / genesis hash,         // chain identity (or parent-era hash for B)
  checkpointHash,             // finalized beacon block hash
  chainlength, slot, epoch,   // position of the checkpoint
  stateRoot,                  // canonical root over all included state
  prevCheckpoint,             // previous FSS root/hash (chaining)
  validatorSetRoot,           // active set committed at checkpoint
  modules: { name -> { root, chunkManifest } },
  quorumCertificate           // finality/attestation proof of stateRoot
}
```

State components, in order of inclusion:

- **Core UTXO state**: all confirmed unspent outputs keyed by outpoint
  (tx hash + index), script, token id, amount, confirmation position; spent
  outputs must be provably absent (no resurrection). This is the state the
  current reset carries as CSV rows.
- **Token state**: token metadata, token id -> creation identity,
  multisign/domain authority, total supply, stop/decimals/classification.
- **Stake/validator state**: active/slashed/exiting deposits, bonds,
  activation and withdrawable epochs, leaks, genesis seeds; needed by
  election, finality and fork-choice and by `AncestryFold` at the snapshot
  floor.
- **Module state** (explicitly chosen per chain; see §5.4): orders,
  predictions, contract/EVM storage/accounts, stablecoin policies, security
  actions, DID/other module rows. Anything not included is declared lost at a
  cut and must be listed in the migration note.

Invariants:

- The root is a pure function of the finalized branch and chain parameters.
  Same checkpoint on two stores/platforms produces identical bytes and root.
- Canonical ordering is specified and tested (UTXO outpoints, pubkeys by hex,
  tokens by tokenid, module rows by stable keys). No Java serialization, no
  hash-map iteration order, no locale/timezone.
- The root commits to both presence and absence where absence matters
  (spent outputs, non-active validators, deleted module rows).
- Chunking is deterministic and content-addressed; a snapshot is accepted
  only when the manifest equals the root and the quorum certificate is valid.
- Missing/unreadable state is a transient deferral, never a snapshot with a
  partial root.

### 4.1 Commitment rule

At a finalized checkpoint, validators compute `stateRoot` and attest it.
Two possible wire shapes (choose in Phase 0):

- a new field in the epoch-boundary beacon's `SlotData`/commitment, signed by
  the proposer and covered by the existing block/slot signature;
- a signed checkpoint vote/attestation extension, with the same finality
  quorum rule as attestations.

Note: `SlotData` already carries a signed `dagStateRoot` field, but it is the
fork-choice GHOST root captured at proposal time (`SlotService.propose`,
`GhostService`), not an application state root. The plan must name and version
the new field distinctly (and bump `SlotDataCodec`), or explicitly extend the
existing field with a new meaning, rather than silently adding a second root.

The rule must be validated by `ServiceBaseCheck` / `ServiceVerifyReward` and
be deterministic from ancestry. A wrong root, unreadable state or missing
quorum certificate must defer, never accept.

Because this changes consensus data, shipping it on a running chain requires a
fresh genesis and one coordinated image (or an explicitly designed mechanism
approved by the user). There is no runtime toggle/activation height in this
plan.

## 5. Option A: snapshot bootstrap and pruning (recommended first)

### 5.1 New-node snapshot sync

1. A new node connects to peers and asks for the highest finalized FSS
   (checkpoint hash, chainlength, stateRoot, QC, manifest).
2. It verifies chain id/genesis/era, the quorum certificate and the manifest
   root, then downloads chunks into a staging area (never directly into the
   live store).
3. It imports the snapshot atomically into every module store, records the
   snapshot floor `(checkpointHash, chainlength, stateRoot)` and starts
   block sync at `chainlength + 1`.
4. If no valid snapshot is available, it falls back to existing full sync.

The existing store factory/module split is preserved: `BlockStoreInterface`
stays chain-agnostic; core UTXO/stake/token import lives in the module store
(or core store where shared); module capability interfaces (e.g. an
`OrderSnapshotStore`, `ContractSnapshotStore`) expose export/import. No
module-specific methods are added to `BlockStoreInterface`.

### 5.2 Ancestry/finality at the snapshot floor

`AncestryFold`, finality/justification, the election snapshot reader and the
inactivity-leak replay must start at the finalized snapshot floor instead of
page-faulting on pruned blocks:

- store the snapshot's validator set, confirmation ledger and state facts as
  the fold's base (the `stakesnap_<checkpointHash>` idea in
  `branch-derived-state-design-2026-12-13.md` §6e);
- a reader accepts the base only when the checkpoint is on the anchor's
  ancestry and the snapshot root matches the stored commitment;
- requests for reward-chain positions below the floor are answered
  deterministically ("pruned/deferred"), never with a node-local fallback;
- a block below the floor cannot be reorged; the existing finality rule must
  enforce that a sibling below the finalized checkpoint is never adopted.

This is the prerequisite for pruning beyond the current `fullpruned` byte
blanking.

### 5.3 Pruning and retention

- Keep a retention window (e.g. one or more finality/attestation/lookback
  windows) after the finalized checkpoint; prune block bodies and derived
  historical rows below `finalizedCheckpoint - retention`.
- Keep headers/hashes/reward-chain links, snapshot manifests, checkpoint
  roots and the quorum certificates needed to prove the compressed history.
  Full bodies are optional on "archive" nodes.
- Run pruning as a crash-safe, batched, resumable store job; never delete a
  row that is still needed by a live reader/checkpoint; make the floor
  monotonic and persisted only after the batch commits.
- Kafka mirror topics currently use infinite retention; define a separate
  compacted/retained policy or explicitly keep Kafka as the archive. Do not
  silently drop topic data without an operator runbook.
- Expose `prunedBelow`/snapshot service bits in P2P handshake/addr (consistent
  with `plan/bitcoin-style-p2p.md`) so peers never ask a pruned node for a
  full pre-floor range. Snapshot serving has chunk limits, rate limits and
  hash verification.

### 5.4 What state must be in the snapshot (decision)

Minimum for a pure history/UTXO reduction:

- core UTXO set + token registry/multisign + stake/validator/leak state +
  finality/election snapshots.

Full-state option (needed if reset/era carryover must preserve business
state):

- orders + matching, predictions, contract/EVM accounts/storage, stablecoin
  policies, security actions, DID/other L1 modules.

Each module's export/import is a versioned codec in its own module store.
A chain may select a subset; the subset and schema version are committed in
the snapshot root. The current reset only carries BIG and non-BIG token
UTXOs, so the minimum option already improves on it (it also preserves stake
and all active validator state without re-staking by hand, and removes the
issuer-key recreation requirement).

### 5.5 How this replaces the operational reset

`prod-order-reset.sh` stays as an emergency/legacy tool, but normal "make the
chain smaller" becomes:

- runtime pruning on existing nodes (no DB drop);
- snapshot sync for new/restarted nodes (no full replay, no CSV trust);
- an operator CLI that exports/verifies FSS for backup/audit.

No issuer keys are required to carry token state because the state is part of
the quorum-attested snapshot, not replayed as new issuance transactions.

## 6. Option B: consensus era rebase (prod-reset as a protocol rule)

If the requirement is a true chain restart with reduced identity/history:

### 6.1 Transition rule

At a deterministic era boundary (epoch/height fixed in the chain config or
derived from a finalized governance/validator decision - never wall clock):

1. validators compute the full finalized state snapshot and commit
   `stateRoot`/`snapshotHash` and `nextEra` parameters;
2. a quorum certificate (same finality threshold as the chain) proves the
   snapshot;
3. the next era starts from a genesis block whose header/state includes the
   state root, previous-era checkpoint hash, era id, chain parameters and
   initial validator set;
4. signatures, commitment domains, P2P handshake and `NetworkParameters`
   include the era id/parent-era hash so old-era messages cannot replay;
5. blocks/tx hashes restart (or epochs continue by explicit choice; define
   this in the spec).

State carryover can be:

- **B1 minimal**: UTXO + tokens + stake/validators + finality/election state
  (mirrors current reset but quorum-attested and without issuer keys);
- **B2 full**: all selected module state from §5.4.

### 6.2 Differences from the current operator reset

| | Current `prod-order-reset.sh` | Consensus era rebase |
|---|---|---|
| Trust | operator CSV/TSV + node 0 | quorum-signed state root |
| Token re-creation | issuer keys + fee key + signed transactions | carried by snapshot; no keys |
| State coverage | BIG + non-BIG UTXOs + token metadata | chosen set, potentially full modules |
| History | DB drop + Kafka purge | old era pruned/archived below era cut |
| Determinism | operator files must match | root is deterministic from state |
| Chain identity | new genesis (operator files) | explicit era hash/prev-era link |

### 6.3 External impact to solve before B

- L0 vault locks, `BridgeService.processPegInFromL0`, L1 peg-out lookup by old
  block/tx hashes (`l0-reset.md` §4 shows pre-reset mints become unreleasable);
- L0 anchor/watcher heights, external indexers, wallets and APIs that assume
  monotonically growing chainlength/hashes;
- contract/EVM addresses/storage references, order/prediction references,
  stablecoin/security/DID state if B2;
- light clients/checkpoints, P2P peer compatibility, block explorers;
- validator staking continuity: carried stake rows or a deterministic
  re-stake/bootstrap list (the current reset requires manual re-staking).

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

Decide and record:

1. A (prune/snapshot sync) only, or A + B (era rebase)?
2. Which module state is in an FSS (minimal vs full)?
3. Chain scope: ORDER first (proof of concept; current reset script exists),
   then L0 only with explicit approval/fresh genesis?
4. Root algorithm/performance budget, retention window, archive-node policy,
   Kafka retention policy;
5. Wire shape (SlotData field vs checkpoint vote extension) and era semantics
   if B.
6. Bootstrap trust anchor for snapshot sync: how a fresh node learns a
   canonical checkpoint independently of its peers (genesis/config anchor,
   operator-supplied checkpoint, or network weak-subjectivity value), the
   maximum accepted snapshot age, and the refusal rule when the anchor is
   missing or stale.
7. Commit placement and liveness rule for `stateRoot`: checkpoint vote over
   finalized state vs proposer-side field, the exact state the root covers,
   the bounded computation budget, and whether a missing/wrong root makes the
   epoch block invalid (not merely deferred).
8. Snapshot completeness semantics: full-state snapshot vs incremental
   diffs (and the authenticated structure needed for absence), canonical
   amount encodings, and the exact per-module manifest (including RANDAO,
   E-2 election snapshots, justification chain, pending churn/leak/exit
   queues and spend/confirmation indexes).
9. Multi-store import atomicity: transaction boundary, marker/crash-recovery
   rule across order/contract stores, and Kafka/notify offset plus derived
   index/mempool reset on snapshot bootstrap.
10. Era transaction-domain rule for B: whether pending user-signed
    transactions are invalidated and how wallets re-sign under the new era id.

### Phase 1 - canonical state encoding and root

- Define deterministic codecs and roots for UTXO, tokens, stake/validator,
  and selected module state; add golden vectors and cross-JVM/platform tests;
- pure function tests: same chain on two independent PostgreSQL stores gives
  identical root; restart/replay/mutations give identical root;
- negative tests: tampered/missing/duplicate rows change the root; unknown
  schema version rejected; absent rows encoded as absence.

### Phase 2 - consensus commitment/validation

- Add the root + quorum certificate to the chosen consensus artifact; validate
  in block/SlotData verification and finality/attestation verification;
- tests: wrong root rejects, missing/unreadable state defers (retryable), no
  partial writes, reorg/finality boundary behavior, two-node equivalence;
- gate: full servercore/core tests, cross-store DB tests, one coordinated
  fresh-genesis test mesh.

### Phase 3 - snapshot sync, pruning and fold floor

- atomic snapshot import into fresh stores; verify manifest/root/QC; start
  sync at C+1; fallback to full sync;
- prune below `finalizedCheckpoint - retention` while preserving headers,
  manifests and proofs; integrate `fullpruned` and Kafka retention;
- fold/finality/election/leak readers seeded at the snapshot floor, old-range
  rejection and peer service bits;
- tests: fresh node from snapshot equals full-replay node at tip; pruned node
  restart and reorg/ancestry reads; crash/rollback of import and prune;
  Docker fulltest, fault, seed-outage and leak drills; disk/row-count
  measurements before/after.

### Phase 4 - optional era rebase (B)

- era transition rule, signature/domain separation, carried state (B1/B2),
  external reference migration (bridge/vault/contract/token identity),
  validator continuity;
- test network from genesis, multi-node cut drill, bridge/token/state
  preservation tests, archive/audit plan;
- explicit user approval + fresh genesis before any production use.

### Acceptance criteria

- A fresh node syncing only a verified FSS + tail blocks reaches the same
  state root and tip as a full-replay node;
- a pruned node verifies all blocks/ancestry/finality/election in the
  retention window identically to a full node and rejects/deferred ranges
  below its floor deterministically;
- snapshot tamper, missing QC, wrong root, wrong chain/era and partial import
  are all rejected or deferred with no partial writes;
- `mvn -B verify`, `helper/check-layer-deps.sh`, and Docker fulltest/fault/
  seed-outage/leak drills pass on one coordinated image;
- measured storage reduction: complete history tables/topic data shrink as
  configured while state/audit proofs remain verifiable.

## 9. Risks and open questions

1. **Finality/quorum precondition.** A state root is only trusted when the
   checkpoint is finalized. The production topology (3/5 stake per host)
   currently makes strict finality a host-loss halt (`fresh-reset-l0-order.md`
   §3.1); snapshot QC inherits that. Decide whether finality is hardened or a
   different approved certificate is used.
2. **Pruning without consensus proof.** Pruning old blocks before every
   consensus reader is snapshot-floor-aware will break ancestry-derived
   validator/leak/finality/election logic. Phase 3 is gated on Phase 1/2.
3. **"Reduce history" vs auditability.** If all nodes prune, old history is
   unavailable. Keep headers/commitments + optional archive nodes; decide
   legal/audit retention before deleting Kafka/DB history.
4. **State coverage.** Current reset loses orders/predictions/stakes/contract/
   EVM/stablecoin/security state. B2 needs module codecs and migration rules;
   B1 can still mirror current UTXO/token reset without keys.
5. **Chain identity and external references.** Any B transition changes
   genesis/era and old block/tx hashes; bridge peg-out, anchors, indexers and
   wallets need explicit migration (already a known reset limitation in
   `l0-reset.md` §4).
6. **Performance.** State root computation over the full UTXO/module sets per
   checkpoint must be incremental/bounded and benchmarked; snapshot chunk
   sizes and sync bandwidth need limits.
7. **L0 scope.** Applying any of this to L0 changes production settlement
   consensus/storage and requires explicit confirmation and a fresh L0
   genesis; L1 ORDER is the safer first proving ground.

## 10. Rough order of effort (indicative only)

- Phase 0 decisions/spec: 1-2 days
- Phase 1 canonical encoding/root: 1-2 weeks
- Phase 2 consensus commitment + tests: 2-4 weeks
- Phase 3 snapshot sync/pruning/fold floor + drills: 2-4 weeks
- Phase 4 era rebase (optional, depends on module coverage): 3-6+ weeks

Start by confirming the Phase 0 decisions (especially A-only vs A+B, module
state coverage, and ORDER-first scope). No implementation should start
against a running chain before that decision and the resulting fresh-genesis
plan are confirmed.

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
| Slots per epoch | `SLOTS_PER_EPOCH_DEFAULT = 32` (per-network) | Choose the snapshot cut on a **chain/epoch boundary** (`slot % slotsPerEpoch == 0` / epoch-start beacon), not an arbitrary chainlength |
| Election snapshot lag | two epochs (`slot/slotsPerEpoch - 2` / parent chain epoch - 2) | The epoch whose snapshot is needed at the cut must have its boundary beacon and snapshot material available in the snapshot/retention |
| Finality/attestation lookback | `ATTESTATION_LOOKBACK_EPOCHS = 10` | A pruned node must still be able to prove finality/justification from recent ancestry; the snapshot floor must seed the fold/justification state, or retain at least this window |
| Bootstrap/finality closure | `BOOTSTRAP_FINALITY_LAG_EPOCHS = 4`; `everFinalizedOnAncestry` capped at `EVER_FINALIZED_MAX_STEPS = 4096` steps | A chain beyond the step cap that cannot prove finality from recent ancestry treats the ancestry as closed; the snapshot floor must carry the finalized marker/proof so a pruned/mature chain does not reopen bootstrap or stall |
| Bounded ancestry walk | `AncestryFold.MAX_ANCESTRY_WALK = 4096` reward steps, segmented folds | A mature chain cannot walk to genesis on every read; after pruning, every read must start from a verified checkpoint/snapshot floor |
| Checkpoint index stride | `AncestryCheckpointIndex.CHECKPOINT_STRIDE = 1024` chainlengths | Snapshot cuts should align with (or explicitly bridge) checkpoint folds; verify the retained checkpoint is on the anchor's ancestry |
| Prune keep window | `BlockPruneService.requiredKeepChainLength = FINALITY_WALK_STEPS (4096) + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN (512)`; `pruneKeepChainLength` default 8192; `FINALITY_WALK_STEPS` duplicates `EVER_FINALIZED_MAX_STEPS` and `MAX_ANCESTRY_WALK` | Define how the snapshot floor changes this validation and whether the three 4096 steps become one chain parameter; do not shrink the keep window before the fold floor is tested |
| Activation delay | `MAX_SEED_LOOKAHEAD = 4`, activation = deposit epoch + 5 | Pending deposits in the activation window are state; snapshot must carry deposited/queued/activation state, and the cut should not land mid-transition without committing it |
| Churn/deferred transitions | `PosTransitionService` apply order `(position, hash)`, pending queues and `x_` markers | Snapshot must include pending transition state or choose a cut after queues drain; otherwise a replay from snapshot diverges from a full node |
| Slash/exit withdrawal delay | `WITHDRAWAL_DELAY_EPOCHS = 256` / `WITHDRAWAL_DELAY_SLOTS = 8192` | Unbonding/challenge window is a design input for snapshot age and long-range trust; at the current slot interval it is much shorter than typical weak-subjectivity windows (Ethereum-style weeks) |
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
- **Snapshot age is a security parameter.** With unbonding of 8192 slots,
  a snapshot/checkpoint older than the unbonding/challenge window needs an
  external weak-subjectivity anchor (or a larger unbonding period); otherwise
  an old validator set could sign a competing history.

## 13. Conditions for a safe reset (gate checklist)

### 13.1 For a node-local prune/snapshot bootstrap (Option A)

These do **not** stop the chain:

- [ ] A finalized checkpoint exists and is beyond the retention/lookback
      windows; its state root is committed and has a valid quorum certificate.
- [ ] The snapshot root is reproducible by at least two independent nodes
      (and by a full replay on a test store); manifests/chunks match; no
      tampered/missing rows.
- [ ] Every consensus reader (AncestryFold, finality/justification,
      election, leak, fork-choice) is snapshot-floor-aware and tested on a
      pruned store before any pruning job is enabled in production.
- [ ] Retention is >= max(attestation lookback, finality lag, bootstrap
      finality lag, leak windows, activation/churn, withdrawal/challenge
      window) plus margin; archive nodes and Kafka retention policy are
      agreed.
- [ ] DB backup/export exists; pruning is batched, crash-safe and resumable;
      rolling back the floor is impossible after commit, so the manifest/QC
      is retained.
- [ ] P2P advertises the pruned floor/snapshot capability; peers never ask
      for a range below the floor and snapshot serving is rate/chunk-limited.
- [ ] No active reorg/quarantine around the checkpoint; finality is
      advancing; all nodes run the same image/config (no mixed mesh).

### 13.2 For a consensus era reset (Option B) / any chain-identity reset

All of the above, plus:

- [ ] **Explicit user/operator approval** and a fresh-genesis decision (per
      `AGENTS.md`); one coordinated image; no mixed old/new era nodes.
- [ ] A deterministic trigger boundary is defined and agreed (slot/epoch
      boundary, era id, chain parameters); never wall-clock or operator
      timing in a consensus rule.
- [ ] The chosen checkpoint is finalized with full quorum (not a stalled or
      ambiguous epoch), and no pending unconfirmed blocks/transitions,
      slash/exit withdrawals, leak epochs, bridge locks/peg-ins/peg-outs,
      order/prediction transitions or contract operations cross the cut.
- [ ] Complete state manifest is agreed: core UTXO set (confirmed/unspent
      only; spent outputs provably absent), token registry/multisign, stake/
      bonds/validator/leak state, and every included module (orders,
      predictions, contract/EVM, stablecoin, security/DID) or an explicit
      signed list of what is intentionally dropped.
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
| Local pruning of old bodies below finalized snapshot floor | **Yes** | Background job; no consensus pause; existing nodes keep producing/attesting | Snapshot floor in all readers; retention >= lookback windows; rollback floor is monotonic |
| New node snapshot sync + tail sync | **Yes** | New node joins from snapshot; peers continue | Valid QC/root/manifest; fallback to full sync; peers advertise floor |
| State root commitment at each epoch (Option A) | **Yes, once shipped in a coordinated image** | Validators compute/validate root at epoch boundary; must not stall because computation is unbounded | Canonical encoding/root deterministic; bounded/incremental root computation; wrong/missing state defers; fresh genesis if wire changes |
| Consensus era rebase (Option B) | **Theoretically yes at an agreed boundary, but not like today's operator reset** | Validators must precompute the snapshot and switch at the same finalized boundary; clients/indexers/bridges need era-aware cutover; first rollout should use a short coordinated fence/pause | Full spec of era boundary, QC, domain separation, state carry, external migration; all nodes one image; old era remains archived/non-canonical |
| Current `prod-order-reset.sh` destructive reset | **No** | Stops containers, drops DB and Kafka, re-creates tokens with keys, re-stakes validators | Should become emergency/legacy only; replace history reduction with Option A and optionally Option B |

Bottom line: **history reduction can be continuous with snapshot sync and
pruning (Option A)**. A true chain-identity reset (Option B) is a coordinated
boundary event by nature; with a proper era rule it can be made almost
seamless at an epoch boundary, but all validators and external consumers must
switch together. The current operator script cannot be made continuous
without first introducing the state snapshot/root and era-transition
mechanisms described above.

## 15. Risk matrix and recommended order

| Risk | Severity | Likelihood | Mitigation / decision |
|---|---|---|---|
| Long-range / weak-subjectivity attack on snapshot sync | High | Medium | Snapshot age <= unbonding/challenge window or explicit trusted weak-subjectivity checkpoint; consider longer unbonding; quorum QC over state root |
| Pruning causes consensus divergence between nodes with different local retention | High | High if shipped early | Snapshot floor is consensus fact; all readers seeded at floor; two-store/pruned-node equivalence tests; default full mode until gate passes |
| State-root non-determinism/implementation bug | High | Medium | Canonical codecs + golden vectors + cross-store/cross-JVM tests; independent replay verifier; staged rollout |
| Finality stall / 3-of-5 host topology during reset | High | Medium/High with current topology | Snapshot only at certified finalized checkpoint; harden topology or define approved certificate before L0 use; abort on missing QC |
| Partial/broken state coverage silently losing orders/contract/stablecoin/etc. | Medium/High | Medium | Versioned per-module manifest; explicit "included vs intentionally dropped" list; migration tests and post-cut multisets |
| Snapshot/QC publication and peer trust | High | Medium | Quorum certificate, chain/era binding, chunk/manifest hash checks, multi-peer, rate limits, trusted bootstrap hash |
| Chain-length/replay/domain bug across era or reset counters | High | Low/Medium | Explicit era id/prev-era hash/domain separation; test slot/commitment/replay; decide continue vs reset counters |
| Performance/liveness of computing state root/snapshot | Medium | Medium | Incremental/cached roots at epoch boundaries, bounded chunk work, benchmark; missing-root deferral rules |
| External breakage (bridge peg-out, L0 anchors, wallets, indexers) on era reset | High | Medium/High for B | Migration plan; pause/quiesce bridges; old block/tx hash mapping; archive old era; staged test network |
| Operator error / partial cut / data loss | High | Medium | Gate checklist, preflight/post-verify, backups, fail-closed abort, runbooks; keep old era/archive until verified |

Recommended order remains: **Option A (state root + snapshot sync + pruning)
first**; only after its tests/drills and the decisions in §10, decide whether
Option B (era rebase) is worth the chain-identity/external migration cost.
ORDER L1 is the safer first proving ground; L0 requires explicit approval and
a fresh L0 genesis.
