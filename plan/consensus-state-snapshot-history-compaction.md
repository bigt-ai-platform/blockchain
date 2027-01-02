# Consensus state snapshots, history compaction and prod-reset integration

**Status: plan only. No code, no running-chain change.**
Date: 2026-12-23. Revised: 2026-12-27 (second review pass), 2026-12-28 (third through fourteenth review passes), 2026-12-30 (snapshot review C1-C7), 2027-01-02 (R28 snapshot cadence, floor advance and retention; §5.3.1 measured baseline; R6a and §16.35 L1 SOCIAL group state reclassified from Node-local to chain-derived; §16.36 L1 order reset-snapshot review, A.8 module selection per store schema, two bridge `pos_state` services classified Node-local).
Review baseline: `plan/consensus-state-snapshot-history-compaction-review.md` inspected
`3dfe81826` (2026-12-23). This revision was fact-checked against
`bfa404d11` (2026-12-27) and re-checked in the tree at plan revision commit
`8ee328db3` (2026-12-28), at the fourth-pass commit `4e6e3dad5` (2026-12-28),
in the fifth-pass working tree (2026-12-28), in the sixth-pass working
tree (2026-12-28), in the seventh-pass working tree (2026-12-28), in the
eighth-pass working tree (2026-12-28), in the ninth-pass working tree
(2026-12-28), in the tenth-pass working tree (2026-12-28), in the
 eleventh-pass working tree (2026-12-28), in the twelfth-pass working
 tree (2026-12-28), in the thirteenth-pass working tree (2026-12-28) and in
 the fourteenth-pass working tree (2026-12-28);
 the evidence is in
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
| R3 | **Anchor validity, freshness and scope.** The anchor is **operator-trusted as finalized** (it carries no verifiable finality certificate in Phase 3c; a fresh node has no chain to check it against). A fresh node MUST recompute `validatorSetRoot` from the pinned `validatorSet` entries using the exact R16/Appendix A.5 validator-module leaf encoding and require equality with the anchor field and, for `C == A`, `modules["validator"].root`; the validator set must be sorted by raw pubkey bytes, have no duplicates, and contain 1..`MAX_ACTIVE_VALIDATORS` (1024) entries for an anchor/QC. Valid iff `version`, `schemaVersion`, `ruleVersion`, `chainId`, `eraId`, `genesisHash`, `parametersDigest` match; the snapshot checkpoint is exactly the anchor checkpoint (`C == A`: equal `checkpointHash`, `checkpointChainlength`, `checkpointSlot`, `checkpointEpoch`, `validatorSetRoot`); and `0 <= currentSlot - anchor.checkpointSlot <= WITHDRAWAL_DELAY_SLOTS` (8192 slots, `StakeService.java:69`, equal to `WITHDRAWAL_DELAY_SLOTS / slotsPerEpoch` = **1024 epochs** at 8 slots/epoch, `MainNetParams.java:67`). **`C > A` and `C < A` are refused.** Phase 3c accepts only `C == A`; a `C > A` path requires a separately specified, versioned `AnchorChain` message and verification algorithm with test vectors and negative tests (not prose) and is not part of Phase 3c. A missing, stale, malformed or mismatched anchor refuses snapshot sync and falls back to full sync. |
| R4 | **Checkpoint selector.** At a beacon `B` with chain epoch `e = chainlength / slotsPerEpoch`, epoch-start is decided only from the retained `blocks.slot` header (or the already-validated `SlotData.getSlot()` for a new beacon): `beaconSlot % slotsPerEpoch == 0`. The selector MUST NOT call `SlotService.isEpochStartBeacon` (`SlotService.java:679-696`), which decodes the body through `SlotDataCodec.decode` and returns `false` on every exception (including `PubkeyLookupException` from a missing `ValidatorPubkeyIndex`, `SlotDataCodec.java:429-438`) and on a blanked body; that would make a node missing state compute `NONE`/`ZERO_HASH`. The committed checkpoint `C` is the latest finalized checkpoint **strictly below `e`** (`C.epoch < e`) on `B`'s own reward ancestry. Compute it with `CasperService.finalityOnAncestry(B.hash, chainlength, store, slotsPerEpoch, e - 1)` (or `finalizedAnchorOnAncestryBelow(..., maxExclusiveEpoch = e)` that re-checks `anchor.epoch < e` and derives the boundary with `epochBoundaryHash`), never with the bare `finalizedAnchorOnAncestry` helper's `tipChainlength / slotsPerEpoch` epoch. The candidate and stored-beacon paths MUST use the same single rule and inclusive upper bound `e - 1`; there is no candidate-only exact-boundary `e - 2` special case (`chainlength % slotsPerEpoch == 0` uses `e - 1` like every other chainlength). The candidate ancestry tip is its `rewardParentHash` when present, otherwise its own hash; the stored path uses the same selector with the stored beacon hash. `checkpointSlot` MUST come from a retained source, never from a prunable block body: a new deterministic `blocks.slot` header column populated at admission from the signed SlotData (`SlotDataCodec` is not called on a prunable body; `slotOf` returns `-1` when the body is blanked) or, for the snapshot floor, the verified `snapfloor/floor` metadata record (R24, A.10). `blocks.slot` canonical values are fixed by R27: signed slot for BEACON blocks, exactly `-1` for non-BEACON blocks; a BEACON row with `slot = -1` or a missing/unreadable floor record is **defer** (`TransientCheckException`), never a committed `-1`. Never read the node-local checkpoint map (`getLastFinalizedCheckpoint()`, `CasperService.java:1158`). Before the first finalized epoch the commitment is `ZERO_HASH`. During a finality stall the selector repeats the same `C` and commitment. Incomplete/unreadable ancestry defers the read; missing retained slot/floor metadata and missing pubkey state are defer, never `NONE`. Tests cover a non-multiple `chainlength`, candidate/stored exact-boundary and off-boundary parity (including slots/epoch 8, 32 and 6), a blanked-body selector with retained slot, a non-BEACON block with canonical `slot = -1`, and a missing-pubkey-index path that must defer rather than return `NONE`. |
| R5 | **Invalid vs defer.** Wrong commitment, wrong `stateRoot`, wrong `checkpointHash`, missing or invalid QC, validator set mismatch, wrong chain/era/genesis/parameters, unknown schema/rule version or `snapshotRuleVersion` is **Invalid or refused with no writes**. Missing or unreadable local state (store error, missing parent header, incomplete ancestry, missing retained checkpoint slot/floor metadata) is **defer/retry**. A wrong root is never deferred. |
| R6 | **Coverage rule.** Every table created by a store and every `pos_state` service (and every key prefix when a service is split by prefix) is classified exactly once in Appendix A as **Include**, **Derived-recompute**, **Node-local**, **Drop**, or **Mixed (prefix-split)**. Every key must match exactly one listed prefix or class; an unknown table, service, key prefix, column or schema version fails closed. Every table/service/prefix and synthetic module entry also has exactly one namespace, module and domain tag in Appendix A.8/A.2/A.3 (R19); an entry with no namespace/domain tag fails closed. `ancckpt` is Derived-recompute (best-effort cache, debug-skipped at `AncestryCheckpointIndex.java:253-256`, cleared on unwind). Because `AncestryFold.walkFacts` and `finalityOnAncestry` terminate only at an `ancckpt` fold or genesis (`AncestryFold.java:443-449,552-562`; `CasperService.java:3270-3288`), a snapshot import MUST seed a verified floor terminator at `C` from the verified `snapfloor/floor` record (R24/A.10; the deterministic `floor_<C>` record in R17/§5.2, derived from the imported signed lookback state) so `walkFacts`/`finalityOnAncestry` terminate at `C` without pre-floor bodies or pre-window `brfact` rows; readers also accept the verified floor terminator. `blocks` and `txreward` are windowed Include (R20/A.4) with pre-window header history committed by the canonical `lookback` `hdrchain_anchor` entry (R23/A.9); `lookback` module entries are defined in R23/A.9 and included in the root; `brfact` is a windowed Include (R15, Appendix A.4) and `spend_index` is Include. `settings` is Node-local metadata and is validated separately against `schemaVersion`; the planned `snapfloor` service (`floor`, `journal`, `membership`, `mtree_<module>`, `hdranchain_<anchorChainlength>`) is Node-local (R24/A.10), and the planned Node-local tables `snapshot_staging` and `snapshot_apply_state` (A.10) hold staging and applied-marker state in every store implementing the import capability. Each A.8 `Window policy` label equals the A.4 derivation: `partial-window` only for `orders` and `outputs` (unspent always, spent R15-windowed), `R15-windowed` for the other A.4 window rows, `mixed (A.4/A.7)` for mixed-prefix services and the `pos_state` container, `not-in-root` for Node-local/Derived entries, `artifact-metadata` for `manifest:<module>`; a mismatch fails closed. `casper`, `attestation` and `duty` are Node-local (`casper` finality/vote caches, `attestation` gossip receive cache, `duty` validator-local slashing-protection guard including the `snapshot_vote_*` guard, R25); `pos` is Mixed with Node-local `slotsight_`/`usedslot_` prefixes and Include chain-derived bridge prefixes; `randao` is Mixed with Include canonical `fseed`/`fsep` singletons and Derived-recompute `withheld_*` diagnostic rows; `leak` is Mixed with Node-local `pending_<epoch>` and windowed Include leak keys. `slash` (gossip equivocation vote history), `consensusinvalid` (invalid-block verdict cache), the `stake_bonds` service (`seeded_at_epoch` local scan marker), `bridge_light_client` (the node's mirror of the external L0 chain, written by the light-client sync) and `bridge_certificate` (proof-certificate cache over L0 data) and the `withdraw` `cursor` key are Node-local; `valkey` is Derived-recompute from on-ancestry `stake_deposits`. `attestation_votes` and `subtangle_permission` are Node-local. L1 SOCIAL group state is chain-derived: `social_group_ops` is Include/full-state (append-only log of the accepted `social.group*` records of confirmed blocks, keyed `(blockhash, txindex)`, positioned by `chainlength`, at-C filtered by the owning block), `social_groups` and `social_group_members` are Derived-recompute projections of that log (not in the root, rebuilt from the log after import, restart or branch unwind), and `social_group_projection` is the Node-local rebuild marker. The mempool admission check reads the projection and never writes it; the log is appended at block confirmation (`SocialGroupConfirmation`). `ancckpt` and `spend_index` keep their single classes above. Every Include table/service has exactly one state-at-C predicate and root filter/window per R18/R21, R15 and Appendix A.4/A.6/A.7. **Module selection follows the store's provisioned schema** (§16.36): a chain collects with `SnapshotStateCollector.provisionedModules(rowSource, store.getStoreDomain())` = the built-in modules plus every module with at least one Include/Mixed table in that store, so a wholly absent module (L0 and L1 SOCIAL have no `module:social` table, L1 order has no `social_group_ops`) is an `absent:` diagnostic and never a signed-module Drop, while a partially provisioned module stays selected and fails closed on its missing table. The `orders` module is scoped to the `ORDER`/`ALL` store domains and `contract`/`security` to `ORDER`/`CONTRACT`/`ALL` (`SnapshotStateCollector.MODULE_DOMAINS`), so L0 (`CORE`) collects no order/contract/security module even though the core DDL creates the order-book tables the reward pipeline reads. |
| R6a | **Chain-derived module state.** A module whose writes would otherwise be node-local (gossip/optimistic/HTTP) must derive its consensus-visible state from confirmed block data: an Include, append-only, position-keyed log table plus a Derived-recompute projection, applied once per confirmed block through `BlockConfirmationExtensionRegistry` (a block-type-independent confirmation seam, because the record rides in the transaction data of an ordinary TRANSFER block and the core switch takes no module arm). A block whose record is rejected by the module's state machine at that point of the chain is vetoed by every node (`checkPreConfirm`), so the rule is consensus-enforced rather than an admission prefilter. Unwind walks the same seam highest-first. |
| R7 | **Cleanup and retention rule.** Every delete or prune path in `BlockStoreService`, `DatabaseFullBlockStore`, `BlockPruneService`, `SlotService`, `CasperService` and `SlashingService` is bounded by the finalized checkpoint (using the R15 window and R18 predicate) or listed as an explicit exception in Appendix B. Deletion uses the same position predicate as the root filter; nodes that lag cleanup keep extra rows that the root computation filters out. No wall-clock deletion of Include rows. Node-local caches (`casper` prefixes, `attestation`, `duty`, `pos` sightings, `attestation_votes`, `slash` vote history, `leak` `pending_*`, `consensusinvalid`/`reject`, `stake_bonds` service marker, `withdraw` `cursor`) are excluded from the root; their cleanup is an explicit Node-local exception (B7a, B8/B8a/B8b/B8c, B14, B18, B19, B20, B21, B22) and may use local floors, but must retain the lookback needed to serve consensus. Block-keyed `leak` `owner_`/`leakburn_` rows use the block header chainlength boundary (B15). The prune floor is persisted no later than the deletions it advertises. `p2p.prunedBelow` is derived dynamically from the persisted floor, not from a static env value. The branch-rollback unwind paths in B10 (`StakeService.clearBranchLedgersForBeacon`, `clearStakeConfirmationsForBeacon`, `clearBranchEffectFactsForBeacon`) are explicit non-time-based exceptions and must refuse to unwind at or below finalized `C`. |
| R8 | **Option B is deferred and out of scope of this plan.** Option B (consensus era rebase) is kept as a separate design only in `plan/consensus-era-rebase.md`, with explicit entry criteria (A proven, a need beyond history size, separate approved design, explicit operator approval and fresh genesis). No B work starts from this plan. |
| R9 | **Kafka retention and replay.** The deployed default is **3 days**: `KAFKA_RETENTION_MS="${KAFKA_RETENTION_MS:-259200000}"` (`helper/prod/kafka/prod-kafka.sh:95-97`, applied at `:519` and `:528-532`; `helper/prod/prod.md:155,613,993`). Helper comments still claiming a negative retention or unbounded retention (`helper/prod/l0-reset.md:52`, `helper/prod/prod-order.sh:414,2577,2588`, `helper/prod/prod-social.sh:1535`) are stale documentation, not the deployed configuration. Kafka is a bounded transport, not the archive. DB floor and consumer-group offsets must be aligned, and pre-floor replay is impossible or explicitly suppressed. |
| R10 | **Preflight after pruning.** `ConsensusHistoryPreflight` audits retained bodies only; it skips blanked bodies (`ConsensusHistoryPreflight.java:51-54,75-76`). A pruned or snapshot-synced node must either present an archive preflight artifact covering blocks below its floor or record an explicit operator-approved downgrade with a prominent startup warning and metric. Silence is not allowed. |
| R11 | **State at checkpoint C.** Every committed root describes state at the selected finalized checkpoint `C`, not at the confirmed tip. The mechanism is chosen in Phase 0 (incremental authenticated state tree preferred, or checkpoint-scoped copy with bounded undo). A root must not depend on the tip, node-local columns, unconfirmed or side-branch rows, or cleanup progress; every Include row must satisfy R18 and every tag/column rule in Appendix A. |
| R12 | **Boundary beacon commitment and wire version.** `SlotData` gains a 32-byte `snapshotCommitment` field (ZERO on non-boundary beacons). `SlotDataCodec` moves from `SlotData2` v5 (`SlotDataCodec.java:21`) to v6; the v5 decoder is removed (no legacy path). Required touchpoints: `SlotData.getMessageHash()` (`SlotData.java:38`) serializes it after `attestationRoot`; `SlotData.copyWithoutProposerSignature()` (`:101-115`) copies it; `SlotDataCodec.encodeCompact` writes and `decodeCompact` reads it after `attestationRoot` and before the `attestationRoots` count; structural readers `proposerReveal` (`SlotDataCodec.java:81`) and `slotOf` (`:151`) parse and skip it; `canonicalizeWithZeroProposerSignature` (`:237`) copies it into both canonical and zeroed outputs. `BeaconCommitment.slotDataTxHash` (`BeaconCommitment.java:182-184`) hashes `SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature())`, so the field enters beacon signing via the codec plus the copy method, **not via `getMessageHash()`** (BeaconCommitment does not use `getMessageHash()`). Two new parameters enter the shared `rule-activation-and-block-rules` group: `snapshotRuleVersion` (constant 2) and the genesis-pinned `moduleSetAuthorityPubkey` (2592-byte ML-DSA-87 public key, R22/A.13; supplied in the genesis/chain-parameter bundle at genesis with the signed `ModuleSelectionManifest`, no activation height, never changed without a fresh genesis, private key held out of band and never shipped in node config). Both enter `NetworkParameters.consensusDigest()` (`NetworkParameters.java:1355`) so the parameter digest and the P2P handshake digest change. This requires a fresh genesis and one coordinated image. **L0 release boundary:** `bigt-ai-core` and `NetworkParameters` are shared by L0 and L1 (`AGENTS.md`), so the v6 codec, `snapshotRuleVersion` **and** `moduleSetAuthorityPubkey` MUST NOT reach a running L0 chain without explicit L0 approval and a fresh L0 genesis; the new parameter field also changes the L0 `parametersDigest` and P2P handshake even if no snapshot code runs on L0. The ORDER L1 proving ground is released either (a) with L0 production pinned to a pre-v6 image/commit and core artifact (built before the v6 change, not rebuilt from the v6 tree), or (b) with a separately approved coordinated L0 fresh-genesis cut. No mixed v5/v6 L0 mesh and no silent L0 image upgrade is permitted; `helper/check-layer-deps.sh` does not enforce the codec artifact version or the parameter set, so the release manifest pins the L0 image digest/commit, its parameter digest and the manifest's `moduleSetAuthorityPubkey`. |
| R13 | **Snapshot artifact identity.** `snapshotBodyHash = SHA256("BIGT-FSS-BODY-V1" \|\| canonical(body without QC))`. `snapshotCommitment = SHA256("BIGT-FSS-COMMIT-V1" \|\| snapshotBodyHash)` is the 32-byte value carried in boundary-beacon `SlotData` and signed by snapshot votes (R14). `snapshotId = SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)` is computed from deterministic body fields only and **never includes the QC**, so different valid signer subsets produce the same id. The signed body has **no `prevCheckpoint`/lineage field**: a predecessor is not a deterministic function of `C` (finality stalls repeat `C`, and historical snapshot bodies are pruned), so lineage is out of scope for `C == A` and belongs to any future `AnchorChain` protocol. `validatorSetRoot = modules["validator"].root` and `lookbackRoot = modules["lookback"].root`: both are ordinary entries of the `modules` map and are covered by `stateRoot`; there are no separate top-level body fields. This is not circular because `stateRoot` is over state roots, not over the body hash. |
| R14 | **Snapshot QC signing duty.** The snapshot QC is a set of new ML-DSA-87 snapshot votes, not existing beacon attestations. The signed message is `snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" \|\| snapshotCommitment)`. Duty: a validator in the active set at `C` validates `selectSnapshotCheckpoint`, the state root and the resulting commitment; if it matches the boundary beacon's `snapshotCommitment`, it signs `snapshotVoteDigest`. Signing is off-consensus: it must never block proposal, attestation, confirmation or finality, and a validator signs at most one digest per checkpoint. The one-digest-per-checkpoint guard is durable in the Node-local `duty` service (`snapshot_vote_<sha256(pubkey)>_<epoch>`, R25/A.12) and is checked/written atomically before a signature is returned; missing/unreadable guard fails closed, and a conflicting digest for the same checkpoint is refused and logged. Verification uses the anchor's pinned validator set for `C == A`, strict supermajority `signedWeight * 3 > totalWeight * 2`, canonical signer ordering (validator index `i` in raw-pubkey order; bitmap bit `i` is LSB-first within byte `i/8`; signatures listed in ascending validator index with the k-th signature belonging to the k-th set bit), and the size cap. Missing/invalid QC is refused; unreadable local state defers (R5). No new block vote type. |
| R15 | **Deterministic root window and cleanup boundary.** At checkpoint `C`, every Include table/service that is not full-state is windowed with a deterministic predicate `windowStart(C)` derived only from `C.checkpointChainlength`, `C.checkpointEpoch`, `C.checkpointSlot` and fixed protocol constants (never wall clock, node config or local cleanup progress). Constants: `W_confirmed = FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN` (= 4688 chainlengths at 8 slots), `W_epoch = ATTESTATION_LOOKBACK_EPOCHS + BOOTSTRAP_FINALITY_LAG_EPOCHS + 1` (= 15), `W_slot = W_epoch * slotsPerEpoch` (= 120 at 8 slots). Appendix A.4 lists the windowed Include set and each row's position function: `outputs` (unspent always; spent rows with spender chainlength >= `C.checkpointChainlength - W_confirmed`), `spend_index`, spent `orders`, `blocks` headers and `txreward` (chainlength >= `C.checkpointChainlength - W_confirmed`, R20), `brfact` (key block header chainlength >= `C.checkpointChainlength - W_confirmed`), `posvalidators`, `slotmap`, epoch-keyed `withdraw`/`leak` (chain epoch >= `E_chain(C) - W_epoch`), block-keyed `leak` `owner_`/`leakburn_` (block header chainlength), and the explicit `pruneLeakKeys` retain rules. Full-state Include rows use R21 floor membership below the floor. Node-local services (`casper`, `attestation`, `duty`, `snapfloor`, `pos` sightings/usedslot) are never windowed into the root. Every window predicate is applied after the R18/R21 state-at-C filter. The root at `C` includes exactly the rows satisfying R18/R21 and the window; computation filters rows even if local cleanup has not deleted them yet. Cleanup deletes only rows with position < the same boundary for the finalized `C`; snapshot import carries only the filtered rows. A node at a different cleanup stage or a fresh snapshot node therefore computes the same root. |
| R16 | **Validator-module leaf encoding.** `validatorSetRoot` is `modules["validator"].root`, the SMT root (namespace `validator`, §4.2) over the active set at `C`, sorted by raw pubkey bytes with no duplicates. Each leaf has `keyBytes = pubkey` (raw 2592-byte ML-DSA-87 key, `PQConstants.java:34`) and `valueBytes = u32(len(wb)) \|\| wb \|\| u64(activationIndex)` where `wb = weight.toByteArray()` (minimal two's-complement big-endian, positive, `StakeWeights.effectiveBalance`) and `activationIndex` is the 0-based index in the sorted set (the same index as the R14 QC bitmap). Empty set root is `SHA256("BIGT-SMT-EMPTY-V1")`. `BridgeValidatorSetCommitment` (`DOMAIN "bigtai/validator-set/v1"`, flat SHA-256 over `{pubkey, weight}`) is a different commitment and MUST NOT be used for `validatorSetRoot`. Full rule and golden vector in Appendix A.5; unsorted, duplicate, non-positive-weight or >1024 entries are Invalid/refused. |
| R17 | **Floor terminator.** Snapshot import seeds one `ancckpt` record `floor_<checkpointHashHex>` in the exact `V\|2` line format of §5.2 (checkpoint fields, `highestFinalizedEpoch`, finality flag, windowed `B\|`/`C\|`/`E\|` rows, and FSS binding `D\|<stateRoot>\|<snapshotId>\|<snapshotCommitment>\|<coverageDigest>`), derived from the verified `snapfloor/floor` record (R24/A.10) and the imported signed lookback/windowed state. It is distinct from the cumulative `fold_` records (`AncestryCheckpointIndex.load` never treats it as a `Fold`). `AncestryFold.walkFacts`/`AncestryFold.walk` and `CasperService.finalityOnAncestry` stop at it (reader path §5.2); a `positionBound` below its `C.cl - W_confirmed` window returns a deterministic pruned/deferred result, never a silent partial fold. `ancckpt` stays Derived-recompute and `floor_<C>` is not in the root; a missing/corrupt terminator or a `snapfloor/floor`/`floor_<C>` mismatch on a snapshot node defers and never walks to genesis over missing bodies. `floor_<C>` is replaced/removed only by atomic replacement with a strictly higher verified floor or cleared only by an operator full-DB reset (B17/B24), never by a failed or discarded pre-`COMMITTED` import, time cleanup or branch unwind. |
| R18 | **State-at-C row predicate and mutable flags.** For an Include row, the committed-ancestry predicate is exact and mandatory: (a) its owning/confirming/claiming block is on the unique committed reward ancestry of `C` (`ancestry(C)`, proven by walking retained `blocks` headers / `txreward` links from `C`, never by local `blocks.confirmed`/`solid` flags; below a verified floor use R21 floor membership), (b) its chainlength is `<= C.cl`, (c) any spend/claim/burn reference is also on `ancestry(C)` at `<= C.cl` (otherwise the canonical at-C state is unspent/unclaimed/unburned), and (d) its R15 window (Appendix A.4) holds if windowed. Rows from unconfirmed blocks, non-chain/orphan blocks, side branches (`chainlength < 0` or not on `ancestry(C)`), or blocks above `C.cl` are never in the root. Mutable local validation flags `blocks.confirmed`, `blocks.solid`, `outputs.confirmed`, `txreward.confirmed` and the `confirmed` boolean of `orders`, `tokens`, `ordercancel`, `contractevent`, `contracteventcancel`, `contractresult`, `orderresult` and `anchor` are excluded from leaf values; `spent`, `spenderblockhash`, `claimed`, `claimblockhash`, `burned_at`, `burned_by` and lifecycle fields are leaf values only as canonical state at `C`, never raw local flags. Every Include table's owner field, canonicalized columns and planned schema support are listed in Appendix A.6; every Include `pos_state` row's canonical position/membership source, including canonical singletons, is listed in Appendix A.7 (A.3/A.4 give the class and window). A table, service, prefix or key with no deterministic predicate is not Include. Missing header/ancestry link for an expected Include row is defer (R5); an unknown table/key prefix still fails closed (R6). `blocks.slot` and legacy `posvalidators` rows follow R27; `blocks`/`txreward` windowing follows R20. |
| R19 | **Leaf domain separation and namespace map.** Every leaf key has a domain tag in addition to `keyBytes`: `keyMaterial = u16(len(domainTag)) \|\| domainTag UTF-8 \|\| keyBytes`, and `keyHash = SHA256(0x02 \|\| namespaceHash \|\| keyMaterial)`. Domain tags are the SQL table name for table leaves, `pos_state:<service>` for `pos_state` service leaves, `validator-module` for the validator module, `lookback:<kind>` for each A.9 lookback entry kind, and `manifest:<module>` for manifest leaves. Namespaces are `core`, `bridge`, `token`, `stake`, `lookback`, `validator`, `module:<name>` and `manifest:<module>`; each table/service/prefix and synthetic entry has exactly one namespace, module and domain tag in Appendix A.8 (mirrored in A.2/A.3). An unknown, duplicate, namespace-less or domain-less entry fails closed. Table/service identity is therefore inside every leaf hash: `blocks.hash` and `txreward.blockhash`, `tokens.blockhash`, `anchor.blockHash`, `contractevent.blockhash` and other same-width keys cannot collide. Golden tests cover named same-width collisions and verify `stateCoverageDigest` commits the namespace/domain map (R22/A.13). |
| R20 | **Header, reward-ledger and append-only state policy.** `blocks` headers and `txreward` rows are **windowed Include** under R15: root rows and snapshot rows have `chainlength >= C.cl - W_confirmed` (plus R18/R21 membership). Pre-window header history is committed by one canonical `lookback` singleton `hdrchain_anchor` (domain `lookback:hdrchain`, A.9) carrying `(version u16, anchorChainlength i64, headerChainDigest 32)` for `anchorChainlength = max(0, C.cl - W_confirmed) - 1`; `headerChainDigest(-1) = SHA256("BIGT-HDR-CHAIN-EMPTY-V1")` and `headerChainDigest(n) = SHA256("BIGT-HDR-CHAIN-V1" \|\| u64(n) \|\| headerHash(n) \|\| headerChainDigest(n-1))` over the canonical reward-chain header on `ancestry(C)` at chainlength `n`. A full node maintains/validates the digest incrementally; a snapshot node imports it authenticated by `stateRoot`/QC; a missing/mismatched digest defers. `userdata`, `evm_receipt`, `security_snapshot`, `anchor` and `stake_bond_burns` (and any other full-state table not windowed in A.4) are **permanently carried full-state**: they have no time/chain window and grow with chain activity, not header count; their bytes/rows and the effect on the 25% snapshot target are measured in the Phase 0.5 baseline and the target is met or explicitly re-ratified in `plan/verification/<date>-phase0.5/README.md`. No snapshot leaf is allowed to make header history O(chain length). Before any B23 deletion of headers/`txreward` below a cutoff, the node durably persists the matching `HeaderChainAnchor` record in `snapfloor/hdranchain_<anchorChainlength>` (R24/A.10) in the core store; the in-root `lookback:hdrchain` entry alone is not a durable anchor for deletion ordering (B23). |
| R21 | **Floor membership below the floor.** A node has one verified floor record `F` (`snapfloor/floor`, R24/A.10) with `F.cl <= C.cl`; a snapshot-import node obtains it from the verified snapshot, a full node from a verified local floor commit. For an Include row at `C`: an owner block that is retained and `> F.cl` uses the R18 ancestry walk over retained headers within the required floor distance: the minimum permitted floor is `F.cl >= C.cl - W_confirmed` (a node whose floor is older than `C.cl - W_confirmed` must advance the floor or defer/pruned before serving a root), so the walk covers at most `W_confirmed - 1 = 4687` hops from `C` to the highest owner `> F.cl`; `AncestryFold.MAX_ANCESTRY_WALK = 4096` (`AncestryFold.java:52`) is the per-segment budget of `AncestryFold.walk` with `MAX_ANCESTRY_SEGMENTS = 1024` (`:54`, total `MAX_ANCESTRY_SEGMENTS * MAX_ANCESTRY_WALK = 4,194,304` at `:439`), not the R21 floor-distance bound, and the R18 walk MUST support the full `W_confirmed - 1 = 4687`-hop boundary (or defer if any header in the interval is missing); an owner at or below `F.cl` (or below the retained window) is a **floor-member** iff it was materialized in the verified floor baseline at `F` (verified against `F.stateRoot` / its module SMT roots and recorded in the local floor membership index `snapfloor/membership` + the compact leaf-only `snapfloor/mtree_<module>` `FloorMembershipImage`: the row's canonical `keyHash` is present in the module's verified sorted leaf set whose `keySetDigest`/`leafCount`/`imageBytes` match `FloorMembership`/`SnapshotFloor` and whose recomputed SMT root equals the module root; no per-node SMT node image is stored) and its canonical at-C lifecycle/consumption fields are computed from retained ancestry transitions in `(F.cl, C.cl]` without a pre-floor header walk. A row not in the floor baseline and with no retained-ancestry proof is excluded; a missing floor record/membership proof/index is **defer** (R5), never an assumption. Windowed rows below `C.cl - W_confirmed` are excluded by R15; windowed rows above the floor use R18. `floor_<F>` terminates folds and the floor membership index replaces ancestry proof below `F`; two nodes with the same `C` and same verified floor compute identical membership. |
| R22 | **Coverage manifest, `schemaVersion` and golden vectors.** `schemaVersion` is a canonical `u32` = `(SNAPSHOT_SCHEMA_FORMAT_VERSION << 16) \| MODULE_SCHEMA_SET_VERSION`, where `SNAPSHOT_SCHEMA_FORMAT_VERSION = 1` and `MODULE_SCHEMA_SET_VERSION` comes from the signed module-selection manifest defined in A.13 (`ModuleSelectionManifest`: canonical bytes, ML-DSA-87 signature by the genesis-pinned module-set authority key, mandatory in the genesis/chain-parameter bundle and also carried authenticated in the `snapbod` response, cached in Node-local `settings` row `moduleSelection`, and binding the chain's `parametersDigest` (which commits the genesis-pinned authority key); baseline 1, incremented on any selected-module or compiled module-version change). It is not the mutable PostgreSQL migration string: the compiled `coreSchemaVersion` is 1 at baseline, mapped to `settings.version == "08"` (settings version code 8; mapping `"03"→3, "05"→5, "06"→6, "07"→7, "08"→8`) plus the Phase 1 additive column/index probes; an unknown/missing string or probe fails closed. Each module carries its own compiled `version u32` in `modules[module].version`; unknown/mismatched module versions are refused. `stateCoverageDigest = SHA256("BIGT-COVERAGE-V1" \|\| coverageManifestBytes)` over the canonical manifest in A.13, which sorts every table, service, **per-prefix entry** (kind 4, name `<service>/<prefix>`, one for every prefix listed in the A.8 `Key prefixes` column, carrying that prefix's single non-Mixed class and concrete window policy) and synthetic entry exactly once with class, namespace, module, domain tag, key/value encoding, window policy, at-C predicate and column/prefix lists, plus `schemaVersion`, `coreSchemaVersion`, `settingsVersionCode`, `moduleSetVersion` and the sorted module-version map. A kind-2 Mixed service row therefore never replaces its prefix rows: two implementations that classify `leak/pending_` or `pos/slotsight_` differently produce different `coverageManifestBytes` and digests. A.13 defines the exact byte layout, `keyColumns` derivations (column-keyed tables, `ROW_HASH` tables, service entries, synthetic entries), the kind-2 service `prefixes` list rule (sorted A.8 prefixes matching its kind-4 children), the concrete `pos_state` container domain tag `pos_state`, the `windowPolicy` code mapping (including code 5 `partial-window`), the per-prefix class/window table for Mixed services and golden digest vectors (fixtures A/B/C); two independent stores/implementations must compute the same digest, and an unknown/extra/missing/prefix-less entry fails closed. |
| R23 | **Lookback module leaves.** The `lookback` module root (`modules["lookback"].root`, namespace `lookback`) contains exactly the canonical chain-derived entries defined in A.9 (`ckpt`, `just`, `eq`, `finality`, `hdrchain_anchor`), each with a domain tag, fixed key/value encoding, at-C derivation from `ancestry(C)`, and R15 window `epoch >= E_chain(C) - W_epoch` or the header window for `hdrchain_anchor`. They are Include and deterministically derived; no Node-local `casper` cache, local finality map or gossip subset is a leaf. `lookbackRoot` is rebuilt from these entries on snapshot import; `casper` `ckpt_`/`ceq_`/`jstate_` are re-derived caches. A missing/unreadable required entry defers; an unknown `lookback:<kind>` fails closed. |
| R24 | **Snapshot floor metadata and import journal.** The authoritative floor metadata is one Node-local `pos_state` service `snapfloor` (A.10): key `floor` holds `SnapshotFloor`, key `journal` holds `ImportJournal`, key `membership` holds `FloorMembership`, keys `mtree_<module>` hold the compact leaf-only per-module `FloorMembershipImage` (O(N) leaves only; no depth-256 internal-node image), and keys `hdranchain_<anchorChainlength>` hold durable `HeaderChainAnchor` records; staged rows and applied markers live in the planned Node-local tables `snapshot_staging` / `snapshot_apply_state` (A.10), created in every store implementing `SnapshotImportStore`. `floor` contains the checkpoint fields, `stateRoot`, `snapshotId`, `snapshotCommitment`, `stateCoverageDigest`, `schemaVersion`, `ruleVersion`, chain identity, a `floorSource` flag and the header anchor digest. `floorSource=0` is a locally verified floor with no snapshot body: `snapshotId = snapshotCommitment = ZERO_HASH`, every module entry has `chunkManifestRoot = ZERO_HASH` and `chunkCount = 0`, and `leafCount` is the local module leaf count at `F`; `floorSource=1` is a snapshot import with non-zero snapshot id/commitment, chunk manifest root and chunk count from the verified body/modules. `floor` is read by the selector and R21 membership, validated against the matching `floor_<checkpointHashHex>` terminator (`H\|` checkpoint/finality fields and `D\|<stateRoot>\|<snapshotId>\|<snapshotCommitment>\|<coverageDigest>`, both sides `ZERO_HASH` for `floorSource=0`), and missing/corrupt/mismatched state defers. Snapshot import uses the two-phase staging protocol in A.10: per-store staging, journal `PREPARED` (no live change), single commit point `COMMITTED`, idempotent per-store swap with local applied markers, then one atomic completion transaction in the core store that writes `floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>`, seeds `floor_<C>` and **clears the `journal` key** (preferred) or writes a transient `ACTIVE` completion marker that the next recovery/floor-maintenance transaction clears; `PREPARED`/`COMMITTED` journals refuse reads and duty, an `ACTIVE` journal is valid only when its fields equal `floor` and is cleared before serving (a lifecycle rule: a durable import journal never survives as a stale pre-import record next to a newer floor), a pre-`COMMITTED` crash discards staging with live untouched, and a post-`COMMITTED` crash recovers by rolling forward idempotently, deleting every orphan `snapshot_staging` row whenever no `PREPARED`/`COMMITTED` journal exists (an older transient `ACTIVE` marker or completed attempt never masks a new attempt's staging rows). `snapfloor` is never in the root; cleanup and failed or discarded imports never clear it; it is replaced only by a strictly higher verified floor or cleared only by an operator full-DB reset. A local floor advance (`floorSource=0`) requires no `PREPARED`/`COMMITTED` journal, deletes any transient `ACTIVE` journal matching the old floor in the same core transaction as the new floor, updates every store's `snapshot_apply_state` marker to `(ZERO_HASH, target checkpoint hash, target checkpoint chainlength)` before the core floor transaction, and marker validation is reconciled idempotently to the current floor when no `PREPARED`/`COMMITTED` journal exists (A.10/B24). Floor verification requires non-null verified finality expectations and structural checkpoint epoch/chainlength consistency; the verified expectations are carried through the assembler/import/local-floor/sync path instead of being re-derived from unverified lookback data. Floor writes are monotonic: an import or completion whose target checkpoint chainlength is lower than or conflicts with the current verified floor is refused before staging/completion (an identical target is an idempotent rewrite; only a strictly higher verified floor replaces it). Per-store staging for `(snapshotId, storeName)` replaces the existing staged row set before inserting, so re-staging the same snapshot id cannot retain stale keys from a superset. |
| R25 | **Snapshot-vote guard.** The validator-local `duty` service gains key `snapshot_vote_<sha256(pubkey)>_<epoch>` with canonical value `(version u16, checkpointEpoch i64, checkpointHash 32, snapshotVoteDigest 32, snapshotCommitment 32)` (A.12). Before returning a snapshot-vote signature, a validator atomically reads and writes the guard: absent -> write guard then sign; same digest for the same checkpoint -> idempotent; different digest or same checkpoint with a different commitment -> refuse and log equivocation; unreadable/error -> fail closed (no signature). The guard is Node-local, never carried in a snapshot/root, survives restart, and is reset on snapshot import; a restored validator refuses snapshot-vote signing for checkpoints at or below the imported floor and for other checkpoints until an explicit per-validator out-of-band guard import/operator acknowledgement, while normal proposal/attestation is unaffected (off-consensus duty). Cleanup may clear the guard only on explicit local key rotation/operator reset (B18). |
| R26 | **Snapshot wire protocol and control-message caps.** A.11 defines the versioned P2P message catalogue with a common `(version, frameKind, requestId, snapshotId)` frame header and exact request/response payloads for `snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc`/`snapvote`/`snaprej`, the `NODE_SNAPSHOT` service bit (`1L << 11`), `(snapshotId, module, chunkIndex)` addressing, manifest pagination and inclusion proofs, chunk/proof verification (proof responses carry the leaf key material/domain tag and value needed to recompute `keyHash`; absence requests carry the full `keyMaterial`), `snapvote` transport/validation and QC assembly, resume/timeouts, duplicates/malformed rejection, and capability-bit semantics. The 1 MiB cap is for **leaf chunk bytes** (`CHUNK_MAX_BYTES`), not for control frames: QC (`snapshot.maxQcBytes = 8 MiB`), manifest pages (`snapshot.maxManifestBytes = 8 MiB`), proof pages (`snapshot.maxProofBytes = 8 MiB`), body (`snapshot.maxBodyBytes = 1 MiB`), absence requests (`snapshot.maxAbsRequestBytes = MAX_KEY_MATERIAL_BYTES + 4096 = 69,632`), rejection (1 KiB) and `snapvote` (8 KiB) frames are exempt from the leaf-chunk cap and each has its own declared cap below the 32 MiB P2P default (`P2PNodeConfig.java:34-35`, `P2PRelayService.java:79-80`); the QC worst case 4,738,294 bytes fits the 8 MiB QC cap. Unknown version/snapshotId/module/chunk index, over-cap, truncated, duplicate-conflicting or malformed frames reject with no writes. The protocol also fixes `MAX_CANONICAL_LEAF_BYTES = 24 MiB` (canonical leaf record includes key material and value; a leaf larger than `CHUNK_MAX_BYTES` up to this cap is carried alone in a single-leaf chunk; a leaf above the cap fails export closed), `snapbod` carries the authenticated `ModuleSelectionManifest` (fresh-node source when no local `settings/moduleSelection` exists), `snapvote` carries the full canonical `SnapshotVote` of §4.1 (validator pubkey and `checkpointChainlength` included, `snapshotVoteDigest` recomputed rather than trusted), and `snapchnk`/single-leaf `snapprf` caps are `MAX_CANONICAL_LEAF_BYTES + 4096`/`MAX_CANONICAL_LEAF_BYTES + 16384`, all below the 32 MiB P2P default. |
| R27 | **`blocks.slot` and legacy `posvalidators` canonical values.** For `blocks`: a BEACON block admitted by v6 code has `slot = signed SlotData.getSlot()` (>= 0); every non-BEACON block has canonical `slot = -1` and no body scan; a BEACON row with `slot = -1`/missing (legacy/migrated/pruned-body store) is unreadable state for root computation and selector (**defer**, never a committed `-1`). Migration sets the additive column default `-1`; retained BEACON bodies may be backfilled before pruning only when the signed SlotData is present, and any remaining `-1` BEACON row defers. For `posvalidators`: root membership is exactly the boundary-keyed `validators_<epoch>_<boundaryBeacon>_chain` row where `boundaryBeacon` is the canonical epoch-boundary beacon on `ancestry(C)` for that epoch and the epoch is in the R15 window; the shared `validators_<epoch>` row and legacy `validators_<epoch>_<boundaryBeacon>` key (without `_chain`) are excluded from the root/import, and a missing canonical `_chain` row for an in-window epoch with a canonical boundary on `ancestry(C)` is defer (fresh v6 code writes `_chain`, `SlotService.chainScopedSnapshot`). Sibling-branch/off-ancestry boundary rows are excluded. |
| R28 | **Snapshot cadence, floor advance and snapshot retention.** A node produces one finalized state snapshot (FSS) per `SNAPSHOT_INTERVAL_EPOCHS = 128` epochs = **1,024 chainlengths** at `slotsPerEpoch = 8`, at the boundary beacon whose R4 committed checkpoint `C` is the latest finalized checkpoint strictly below the boundary epoch; the same cadence advances the R24/A.10 `snapfloor/floor` record to that `C`. The cadence is **node/operator configuration, not a genesis-pinned protocol constant**: it changes no leaf, window, root or wire byte, so `W_CONFIRMED`/`W_EPOCH`/`W_SLOT` stay exactly as fixed in R15. Two ceilings bound it and both fail closed (R6/R5): (a) the interval MUST be `< W_CONFIRMED` (4,688 chainlengths at 8 slots/epoch) because R21 forbids `F.cl < C.cl - W_CONFIRMED`, so a node that imported the previous snapshot must find a newer one before its floor leaves the window; (b) the newest available snapshot's `C.checkpointSlot` MUST be within `WITHDRAWAL_DELAY_SLOTS` (8,192 slots) of the current slot, or a fresh node has no valid anchor (R3) and falls back to full sync. `1,024 = 0.22 * W_CONFIRMED` leaves >= 4x margin on (a) and >= 8x on (b); a node MUST refuse to advertise or serve a configured interval `>= W_CONFIRMED`, and a missed snapshot is an availability/join event only, never a chain event (R14: snapshot production and votes never gate proposal, attestation, confirmation or finality). Retention: keep the newest `SNAPSHOT_KEEP = 8` snapshots (the current floor plus 7 predecessors, ~30 h of re-import choices at the measured rate); a snapshot that is the only one able to advance a node's verified floor is never deleted, and snapshots below a `COMMITTED` floor (R24 journal) may be dropped only after that commit. After a fresh genesis the first snapshot is taken at the first boundary beacon with a finalized `C`, so the floor starts at the genesis-era checkpoint and the interval clock starts there. Cadence and retention are recorded in the Phase 0.5 baseline artifact (chainlength rate, snapshot bytes, join replay bytes, snapshot count/day) and re-measured before go-live; the derivation and the 2027-01-02 baseline are in §5.3.1. |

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
   Appendix A lists every table with its exact columns/types, state-at-C
   predicate and every `pos_state` service with its key patterns, value
   encoding and class (`ancckpt`, `brfact`, `randao`, `stakeact`, `stakeconf`,
   `posexit`, `posslash`, `leak`, `genesis`, `bridge_confirm`, `valkey`, the
   `pos` bridge prefixes, and Node-local `casper`/`attestation`/`duty`/`pos`
   sightings). A snapshot that omits carried state can double-mint or lose a
   peg-out; a restored validator's own guard is reconstructed or imported out
   of band, never copied from another node's snapshot.

## 4. Core primitive: Finalized State Snapshot (FSS)

One snapshot object is used by A (and later by B if it is ever reopened).
Field table and canonical encodings:

| Field | Type | Canonical encoding | In `snapshotBodyHash` | Notes |
|---|---|---|---|---|
| `version` | u16 big-endian | fixed 2 bytes | yes | FSS format version, 1 |
| `schemaVersion` | u32 big-endian | fixed 4 bytes | yes | canonical `(SNAPSHOT_SCHEMA_FORMAT_VERSION << 16) \| MODULE_SCHEMA_SET_VERSION` composition (R22/A.13); compiled core/module versions are committed separately in the coverage manifest. Unknown version fails closed (R6) |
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
| `stateCoverageDigest` | 32 bytes | fixed | yes | `SHA256("BIGT-COVERAGE-V1" \|\| coverageManifestBytes)` with the exact canonical manifest byte layout and golden vector in R22/A.13 |
| `modules` | ordered map | u32 count + entries sorted by UTF-8 name: name (u32 len + bytes), `{version u32, root 32, chunkManifestRoot 32, leafCount u64, chunkCount u64}` | yes | deterministic order; `modules["validator"].root` covers R16/A.5, `modules["lookback"].root` covers the canonical A.9 entries |
| `quorumCertificate` | variable | canonical snapshot QC (below) | **no** | snapshot votes sign `snapshotVoteDigest` over `snapshotCommitment` (R13/R14); control-message cap `snapshot.maxQcBytes = 8 MiB` (R26/A.11), worst case 4,738,294 bytes |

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
  needed at the floor, all filtered by the R15 window at `C`; `blocks` headers
  and `txreward` are windowed with `chainlength >= C.cl - W_confirmed` and
  pre-window header history is committed by one `lookback` `hdrchain_anchor`
  entry (R20/A.9), so the root does not grow with every historical header.
  Included `outputs` columns: `blockhash, hash, outputindex, coinvalue,
  scriptbytes, toaddress, addresstargetable, coinbase, tokenid, fromaddress,
  memo, minimumsign, time, spent, spenderblockhash`. Excluded
  node-local columns: `spendpending, spendpendingtime` and the additive
  `spendpendingtxhash` (`PostgreSQLFullBlockStore.java:60-84`;
  `OrderPostgreSQLFullBlockStore.java:149-150`), plus the mutable local
  `outputs.confirmed` flag (`blocks.confirmed`, `blocks.solid` are likewise
  local validation flags). `spent`/`spenderblockhash` enter the leaf only as
  canonical state at `C` computed from `ancestry(C)` (R18), never as raw
  flags when the spender is above `C` or on another branch. Exact
  column/key/predicate rules for every table and service are in Appendix
  A.6 and A.4.
- **Bridge/vault state:** `vault` rows (`chainId, utxoBlockHash, utxoIndex,
  pegInBlockHash, amount, tokenIdHex, ownerAddress, spent`), `anchor` rows,
  bridge lock/release records, `bridge_confirm` and cross-chain replay
  markers (`pos` prefixes `issuedlock_`, `issuedlockinfo_`, `bridgeburn_`).
  Reconcile locks, vault records and L1 mints at the cut; every carried row
  satisfies R18 (confirmed/on-ancestry at `C`).
- **Token and stablecoin state:** `tokens` rows (metadata, creation identity,
  supply, stop/decimals/classification, domain authority), `multisign*`,
  `paymultisign*`, stablecoin policy rows and current policy state.
- **Stake/validator and consensus-safety state:** `stake_deposits`,
  `stake_bonds`, `stake_bond_burns`, active/slashed/exiting status,
  activation/withdrawable epochs, leaks, pending churn, and Include `pos_state`
  services `randao` (`fseed`/`fsep` only), `stakeact`, `stakeconf`,
  `pospreimg`, `posexit`, `exitnonce`, `posslash`, `posslash_ev`, `slashout`,
  `slashprogress`, `genseed`, `withdraw` (non-`cursor` prefixes), `leak`
  (non-`pending_` keys), `postx`, `brfact`, `refout`, `fee`. **`duty` is not
  in the root.** `duty` (`proposed_slot`,
  `attested`, `attestation_guard_<sha256(pubkey)>`, `bridge_sidecar_*`) is
  validator-local slashing-protection state: a snapshot from one validator
  cannot carry another validator's guard and still protects nothing on the
  restored node. A restored validator reconstructs its own chain-visible
  history or imports a per-validator out-of-band guard (R6/Appendix A.3); a
  snapshot never carries `duty` rows. The one-digest-per-checkpoint snapshot
  vote guard is the Node-local `duty` key `snapshot_vote_<sha256(pubkey)>_<epoch>`
  (R25/A.12), written atomically before a snapshot signature and fail-closed
  when unreadable. `slash` (gossip equivocation vote
  history), `consensusinvalid` (invalid-block verdict cache), the
  `stake_bonds` service (`seeded_at_epoch` local scan marker), `leak`
  `pending_*`, `withdraw` `cursor` and `randao` `withheld_*` are not carried
  in the root (Node-local/Derived); `valkey` is Derived-recompute from
  on-ancestry `stake_deposits`. `casper` (checkpoint/vote/equivocation
  caches), `attestation` (gossip receive cache) and `pos` sightings are also
  Node-local, not in the immutable root. `reject`, `ancckpt`, `chainlen`,
  `genesis`, `payoutscan` and the bridge/other Node-local tables are not in
  the immutable root (Appendix A).
- **Lookback state:** the epoch/checkpoint window required by §12 (election
  snapshot lag, attestation/finality lookback, bootstrap finality lag, leak
  window, churn, withdrawal/challenge and confirmation ledgers). Carried in
  the `modules["lookback"].root` module (the `lookbackRoot` accessor) or
  retained as blocks below the cut. The deterministic finality/justification/
  chain-equivocation lookback facts are the exact canonical A.9 entries
  (`lookback:ckpt`, `lookback:just`, `lookback:eq`, `lookback:finality`,
  `lookback:hdrchain`; R23) in the `lookback` module, not the node-local
  `casper` cache; `posvalidators` uses only the canonical
  `validators_<epoch>_<boundaryBeacon>_chain` key (R27/A.7), `slotmap`,
  non-`pending_` `leak` keys, non-`cursor` `withdraw` rows inside the window
  are Include (§4.4), `brfact` is windowed Include; `chainlen` is
  Derived-recompute. `attestation`
  (gossip receive cache) and `casper` runtime rows are never carried: they
  are reset on import and rebuilt/re-received.
- **Module state:** orders/matching (`orders`, `matching*`, `ordercancel`,
  `orderresult`, `ordersettle`; `matchingdaily`/`matchinglast`/`matchinglastday`
  are Derived-recompute; `matching` gains planned deterministic
  `blockhash`/`chainlength` owner columns for R18 filtering), predictions
  (payout event history; the `payoutscan` cursor is Derived-recompute),
  contract/EVM (`contractevent`, `contracteventcancel`, `contractresult`,
  `evm_receipt`), security (`security_snapshot`, `security_entitlement`),
  payment (`paymultisign*`, `multisign*`, `userdata`, `outputsmulti`;
  `accountBalance` is Derived-recompute). Each module exports a versioned
  codec from its own store. `subtangle_permission` is Node-local in the baseline
  (HTTP-managed local permission); L1 SOCIAL group state is its own module
  state: `social_group_ops` is Include/full-state and
  `social_groups`/`social_group_members` are its Derived-recompute projection (R6a), so
  it is in the root through the log and collapsed to a rebuildable cache; neither is
  immutable root; a social module that wants them carried must first make
  them confirmed chain state with an R18 predicate. `userdata`, `evm_receipt`,
  `security_snapshot`, `anchor` and `stake_bond_burns` are permanently carried
  full-state (R20): their growth is activity-driven, not header-driven, and
  their baseline size is part of the Phase 0.5 snapshot-target ratification.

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
  every Include row satisfies the R18 state-at-C predicate and, if windowed,
  the R15 window/filter at `C` (nodes that have not yet deleted old rows, or
  that hold unconfirmed/orphan rows at the tip, filter them out identically);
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
`spendpendingtime`, `spendpendingtxhash`, the mutable local validation flags
`blocks.confirmed`, `blocks.solid`, `outputs.confirmed`, `txreward.confirmed`
and the `confirmed` boolean on `orders`/`tokens`/`ordercancel`/`contractevent`/
`contracteventcancel`/`contractresult`/`orderresult`/`anchor` (confirmation is
proved from `ancestry(C)` per R18; `spent`, `spenderblockhash`, `claimed`,
`claimblockhash`, `burned_at`, `burned_by` and lifecycle fields are used only
as canonical at-C values), wall-clock and surrogate columns (`inserttime`,
`chainlengthlastupdate`, `inserted`, `createdtime`, `id` surrogates,
md5/index helpers), mempool/batch queues (`batchblock`), `chainblockqueue`,
`lockobject`, `myserverblocks`, `transactionstatus`, notification delivery
and nonce tables (`notification_*`), access/runtime tables (`access_grant`,
`access_permission`), `actionadmission` (mempool admission lease with
wall-clock `owner`/`inserttime`), `settings` schema-version rows, `pos_state`
service `prune`, and unordered/order-by-map artifacts
(`matchingdaily`/`matchinglast`/`matchinglastday` analytics are recomputed,
see Appendix A). Node-local tables excluded from the root: `attestation_votes`
(GHOST LMD vote view written from gossip, `GhostService.java:258-303`),
`subtangle_permission` (HTTP-managed local permission,
`BaseDispatcherController.java:777,791`). L1 SOCIAL group state is not in this list: it is
chain-derived from confirmed blocks (`social_group_ops` Include,
`social_groups`/`social_group_members` Derived-recompute, R6a). Node-local services excluded:
`casper`, `attestation`, `duty` and `pos` `slotsight_`/`usedslot_` (R6).
Unconfirmed, orphan/non-chain and side-branch rows at the tip, and all rows
whose owning block is above `C.cl`, are excluded by R18 even when the local
tables retain them. `matching` gains planned additive `blockhash`/`chainlength`
columns so it has a deterministic R18 owner; `blocks.slot` is the other
planned additive column. The canonical encoding lists every included column,
type and state-at-C predicate (Appendix A.1/A.6); unknown extra columns or
schema versions fail closed.

### 4.1 Commitment rule

**Checkpoint selector (R4).** Implement as a pure function of the boundary
beacon's confirmed ancestry:

```
selectSnapshotCheckpoint(B, ri, store, params, validatedSlot):
  require B.blockType == BEACON
  slots = params.getSlotsPerEpoch()
  cl = ri.getChainlength()
  e = cl / slots
  # Epoch-start is decided from the RETAINED slot, never by decoding B's body.
  # Do NOT call SlotService.isEpochStartBeacon: it decodes SlotData through
  # SlotDataCodec.decode and catches every exception as `false`
  # (SlotService.java:679-696), so a missing ValidatorPubkeyIndex
  # (PubkeyLookupException, SlotDataCodec.java:429-438) or a blanked body
  # would silently compute NONE instead of deferring.
  beaconSlot = retainedSlot(B.hash)                # blocks.slot header or snapfloor/floor
  if beaconSlot < 0 && validatedSlot >= 0:
      beaconSlot = validatedSlot                   # already-validated new SlotData
  if beaconSlot < 0: throw TransientCheckException
  if beaconSlot % slots != 0: return NONE
  if e < 1: return NONE                            # epoch 0 is the shared floor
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
  # verified snapfloor/floor metadata record (R24/A.10); it NEVER calls
  # SlotDataCodec.slotOf on a prunable body, which returns -1 after
  # pruneBlockBytes blanks the body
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
- Epoch-start classification MUST use the retained `blocks.slot` header or the
  already-validated `SlotData.getSlot()` for a new beacon and the pure
  predicate `slot % slotsPerEpoch == 0` (`SlotService.isEpochStartSlot`). It
  MUST NOT call `SlotService.isEpochStartBeacon` (`SlotService.java:679-696`):
  that method decodes the body (`SlotDataCodec.decode`) and catches every
  exception as `return false`. `decodeCompact` throws `PubkeyLookupException`
  when the local `ValidatorPubkeyIndex` lacks an attester key
  (`SlotDataCodec.java:429-438`), and a beacon blanked by `pruneBlockBytes`
  has no body at all; both would make an under-synced node compute `NONE`
  while a fully synced node computes the real commitment. Missing retained
  slot/floor metadata or missing pubkey state is a `TransientCheckException`
  (defer), never `NONE`. A `PubkeyLookupException` raised while decoding or
  validating a new beacon's SlotData is propagated as `TransientCheckException`
  (defer), never converted to `NONE` or Invalid.
- `checkpointSlot` is sourced from the retained `blocks.slot` header column
  (populated at admission from the signed SlotData before any body blanking;
  additive schema column; canonical values per R27: signed slot for BEACON
  blocks, exactly `-1` for non-BEACON blocks, a BEACON `-1` is unreadable
  state/defer) or from the verified `snapfloor/floor` metadata record after
  import (exact encoding A.10, including checkpoint fields, `stateRoot`,
  `snapshotId`, `snapshotCommitment`, `stateCoverageDigest`, versions and
  header anchor digest, cross-checked against `floor_<checkpointHashHex>`).
  `SlotDataCodec.slotOf`
  is not an acceptable source for the selector: it parses the block body and
  returns `-1` when `pruneBlockBytes` blanked it (`SlotDataCodec.java:135-159`;
  `DatabaseFullBlockStore.java:1663-1671`). A missing/unreadable retained slot
  or floor metadata is **defer** (`TransientCheckException`), never a committed
  `-1`.
- Tests MUST include a selector case whose BEACON body is blanked but whose
  retained `blocks.slot` is present (must select the same `C` as before
  blanking), a non-BEACON block whose canonical `slot = -1` (never used as a
  selector slot), a missing retained slot or `snapfloor/floor` record (must
  defer), and a missing
  `ValidatorPubkeyIndex` entry that makes `SlotDataCodec.decodeCompact` throw
  `PubkeyLookupException` (must defer; must not call `isEpochStartBeacon` or
  return `NONE`).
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
  local digest is refused and logged. The guard is the durable Node-local
  `duty` key `snapshot_vote_<sha256(pubkey)>_<epoch>` (R25/A.12), read/written
  atomically before returning a signature; unavailable/unreadable guard fails
  closed, restart preserves it, and snapshot import resets it with the
  restored-validator rule in R25. Votes for the same commitment are idempotent
  across finality stalls.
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
- **Validator-module leaf encoding (R16, Appendix A.5).** Active validators
  are ordered by raw pubkey bytes; `validatorSetRoot = modules["validator"].root`
  is the SMT root (namespace `validator`, §4.2) over one leaf per active
  validator: `keyBytes = pubkey` (raw 2592 bytes, `PQConstants.java:34`) and
  `valueBytes = u32(len(wb)) || wb || u64(activationIndex)` where
  `wb = weight.toByteArray()` (minimal two's-complement big-endian,
  `StakeWeights.effectiveBalance`) and `activationIndex` is the 0-based index
  in the sorted set (the same index as the R14 QC bitmap). Empty-set root is
  `SHA256("BIGT-SMT-EMPTY-V1")`
  (`1dbb21b7874475c45b1dc25b6e1fc31b3450160a8ff156dade8cd849dd4cfcfa`).
  `BridgeValidatorSetCommitment` (`DOMAIN "bigtai/validator-set/v1"`, flat
  SHA-256 over `{pubkey, weight}` only) is a different commitment and MUST NOT
  be substituted for `validatorSetRoot`. Golden vectors and negative tests are
  in Appendix A.5 and §16.3.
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
  (`P2PNodeConfig.java:34-35`, `P2PRelayService.java:79-80`). **The 1 MiB
  cap is the leaf-chunk cap only** (`CHUNK_MAX_BYTES` for canonical leaf
  bytes): `snapqc` QC, `snapmnf` manifest pages (`snapshot.maxManifestBytes
  = 8 MiB`), `snapprf` proof pages (`snapshot.maxProofBytes = 8 MiB`) and
  `snapbod` body (`snapshot.maxBodyBytes = 1 MiB`) are control frames with
  their own caps in A.11/R26, each below the 32 MiB P2P default. The QC is
  never carried inside the 1 MiB leaf chunk; A.11 defines `snapqc` and each
  control frame's exact cap, pagination and reject rules.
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
- Every leaf key carries a domain tag before `keyBytes` (R19). The tag is the
  UTF-8 table name for table leaves, `pos_state:<service>` for `pos_state`
  service leaves, `validator-module` for the validator module, `lookback:<kind>`
  for each A.9 entry and `manifest:<module>` for manifest leaves; the exact
  table/service/prefix → namespace/module/domain map is Appendix A.8 and the
  A.2/A.3 namespace columns. A key with no domain tag, an unknown tag or a tag
  inconsistent with its namespace fails closed.

Authenticated tree and proofs:

- Namespaces are `core`, `bridge`, `token`, `stake`, `lookback`, `validator`,
  each selected `module:<name>`, and `manifest:<module>`.
- Leaf key: `namespaceHash = SHA256(0x01 || namespace UTF-8)`,
  `keyMaterial = u16(len(domainTag)) || domainTag UTF-8 || keyBytes`,
  `keyHash = SHA256(0x02 || namespaceHash || keyMaterial)`. The u16 length is
  big-endian; `keyBytes` is the canonical encoding of the listed key columns
  in A.1 order.
- Leaf value: `valueHash = SHA256(0x04 || valueBytes)`, and
  `leafHash = SHA256(0x03 || keyHash || valueHash)`.
- Tree: binary sparse Merkle tree of depth 256 with default empty child
  `ZERO_32`; internal node `SHA256(0x05 || left || right)`; empty tree root
  `SHA256("BIGT-SMT-EMPTY-V1")`. The path from root to leaf is the 256 bits
  of `keyHash` from most significant to least significant.
- Presence proof: `{keyMaterial, valueBytes, siblings[256]}` where
  `keyMaterial = u16(len(domainTag)) || domainTag || keyBytes`; verify by
  recomputing `keyHash`, `valueHash`, leaf and root from the siblings and
  comparing to the module root. Absence proof: `{keyMaterial, siblings[256],
  terminal=EMPTY}`; verify that the path reaches the empty leaf and the
  recomputed root matches. Absence is required where it is meaningful:
  spent outputs inside the R15 window absent from `outputs` and present in
  `spend_index`,
  non-active validators absent from the active set, deleted module rows and
  dropped services.
- Canonical leaf record: one leaf is serialized as `u32(keyMaterialLen) || keyMaterial || u32(valueLen) || valueBytes` (`keyMaterial = u16(len(domainTag)) || domainTag || keyBytes`, R19). `MAX_KEY_MATERIAL_BYTES = 64 KiB` and `MAX_CANONICAL_LEAF_BYTES = 24 MiB` (`25,165,824` bytes) are protocol constants; a leaf record above `MAX_CANONICAL_LEAF_BYTES` is not representable in schema v1 and snapshot export fails closed (no partial/truncated snapshot); this covers the maximum encoded column values such as `userdata.data` and `evm_receipt.receipt` up to `MAX_DEFAULT_BLOCK_SIZE = 20 MiB` (`NetworkParameters.java:624`) plus row overhead. A key material above `MAX_KEY_MATERIAL_BYTES` fails closed as malformed.
- Deterministic chunking: collect leaves sorted by `keyHash` ascending; normal chunks hold at most `CHUNK_MAX_BYTES = 1,048,576` canonical leaf-record bytes or `CHUNK_MAX_LEAVES = 4096` leaves, whichever comes first. A single leaf whose canonical record exceeds `CHUNK_MAX_BYTES` (but is `<= MAX_CANONICAL_LEAF_BYTES`) is placed alone in its own chunk (`leafCount = 1`, `rawBytes = leaf record bytes`); an oversize leaf is never mixed with another leaf in one chunk. The 1 MiB bound is **leaf chunk bytes only**; QC, manifest-page, proof-page, body and rejection control frames are separate messages with their own caps in A.11/R26 (`snapshot.maxQcBytes`, `snapshot.maxManifestBytes`, `snapshot.maxProofBytes`, `snapshot.maxBodyBytes`, `snapshot.maxModuleSelectionBytes`, `snapchnk = MAX_CANONICAL_LEAF_BYTES + 4096`, `snapbod = snapshot.maxBodyBytes + snapshot.maxModuleSelectionBytes + 4096`) and are exempt from this cap. A chunk is `chunkBytes = canonical ordered leaves`; `chunkHash = SHA256("BIGT-CHUNK-V1" || chunkBytes)`.
- Proof page sizing: a `snapprf` response packs whole leaves from `firstLeafIndex` in ascending leaf order while the serialized response stays `<= snapshot.maxProofBytes = 8 MiB`, returning the actual `leafCount` (`1..`requested) and echoing `firstLeafIndex`; the client continues at `firstLeafIndex + leafCount`. If the leaf at `firstLeafIndex` has a canonical leaf record `> snapshot.maxProofBytes` (and `<= MAX_CANONICAL_LEAF_BYTES`), the server returns exactly that single leaf in a single-leaf proof page with cap `snapshot.maxSingleLeafProofBytes = MAX_CANONICAL_LEAF_BYTES + 16384` (leaf record plus `256 * 32` SMT siblings and framing); a page that cannot fit even its first leaf within the applicable cap is a server error/reject, never a truncated response. All proof/chunk caps remain below the 32 MiB P2P default (`P2PNodeConfig.java:34-35`, `P2PRelayService.java:79-80`).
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
  for a full-module import, parse all chunks in index order and rebuild the
  module SMT from all leaves, requiring the rebuilt root to equal
  `module.root`; for a light/partial query, verify the `snapprf` pages in the
  A.11 per-leaf layout: each returned leaf carries its full R19 `keyMaterial`
  (domain tag + key bytes), canonical `valueBytes` and its own `256 * 32`
  SMT siblings (no sibling deduplication in schema v1); the server packs whole
  leaves from `firstLeafIndex` while the serialized response stays
  `<= snapshot.maxProofBytes = 8 MiB` and returns the actual `leafCount`
  (`1..maxLeaves`, A.11; a first leaf whose leaf record exceeds 8 MiB is
  returned alone in a single-leaf proof page with cap
  `snapshot.maxSingleLeafProofBytes = MAX_CANONICAL_LEAF_BYTES + 16384`), and
  the client recomputes `keyHash`/`leafHash`/root for every leaf against
  `module.root` and continues at `firstLeafIndex + leafCount`; for an absence
  query verify the `snapabs` absence proof (request carries the full
  `keyMaterial`, cap `snapshot.maxAbsRequestBytes = MAX_KEY_MATERIAL_BYTES +
  4096 = 69,632`) against `module.root`. A missing, truncated, extra,
  duplicate-conflicting or hash-mismatched chunk, an invalid/over-cap proof
  page or a manifest entry/proof mismatch aborts import with no writes. The
  exact message layouts, manifest pagination, proof format, resume/timeouts and
  duplicate handling are in A.11 (R26).

State-at-C eligibility: a snapshot is valid only when `C` is finalized, the
root was computed for `C`'s state (not the tip), all included namespaces are
present, every Include row satisfies R18 (committed ancestry at `<= C.cl`,
or R21 floor membership below the verified floor; canonical mutable fields,
no unconfirmed/orphan/side-branch rows) and the
R15 deterministic window at `C` (the same root whether or not the local node
has completed cleanup), and every coverage entry matches Appendix A and
`schemaVersion`/`stateCoverageDigest` (R22/A.13). `blocks.slot` and
`posvalidators` satisfy R27. A node with unconfirmed or side-branch rows at the
tip computes the same root as a fresh snapshot node.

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
`brfact` is a windowed Include (R15/A.4) and `spend_index` is Include, and
`settings` is Node-local metadata.
Classification refinements in the generated manifest: `accountBalance` and
`matchingdaily`/`matchinglast`/`matchinglastday` are Derived-recompute (view
aggregates of `outputs`/`matching`); `actionadmission` is Node-local
(mempool/admission lease with wall-clock `owner`/`inserttime`); `payoutscan` is
Derived-recompute (scan cursor replayed from contract events); `valkey` is
Derived-recompute from on-ancestry `stake_deposits` (lazy side-branch and
miss-fallback writes are never rooted). `casper`, `attestation` and `duty` are
Node-local caches/guards; `slash` (gossip vote history, keyed by vote
identity with no on-ancestry owner, pruned by local chain epoch and capped by
`MAX_VOTE_HISTORY`), `consensusinvalid` (invalid-block verdict cache, matching
`reject`), the `stake_bonds` service (`seeded_at_epoch` local scan marker,
value `1`) and the `withdraw` `cursor` key (legacy, no current writer) are
Node-local. `pos`, `randao` and `leak` are Mixed (prefix-split): `pos` bridge
prefixes, `randao` `fseed`/`fsep`, and non-`pending_` `leak` keys are Include;
`randao` `withheld_*` is Derived-recompute from included boundary attestations
and never read by consensus; `leak` `pending_<epoch>` is a Node-local deferral
marker. `attestation_votes` and `subtangle_permission` are Node-local because their
baseline writers are gossip/HTTP paths, not confirmed chain state; L1 SOCIAL
group state was reclassified from Node-local to chain-derived (R6a: Include
`social_group_ops` log plus Derived-recompute `social_groups`/
`social_group_members`, see Appendix A.2/A.3).
The first implementation must include bridge/`vault` and the chain-derived
safety-critical `pos_state` rows (including the `pos` bridge prefixes); a
minimal snapshot cannot be called safe if it omits either. Every Include
row has an explicit state-at-C predicate in Appendix A.6 (tables), A.4
(window/position) and A.7 (per-service membership and canonical singletons);
an entry not listed there is full-state under R18. `blocks`/`txreward` are
windowed Include (R20), full-state rows below a floor use R21 floor
membership, and `blocks.slot`/legacy `posvalidators` use R27. Every table,
service/prefix and synthetic module entry has exactly one namespace, module
and domain tag in A.8; `stateCoverageDigest` commits that map plus
`schemaVersion` exactly as defined in R22/A.13.

### 4.4 Lookback window at the floor

The snapshot at `C` carries the `lookback` module root
(`modules["lookback"].root`, the `lookbackRoot` accessor) containing the
facts the readers need below `C`, or the retention window keeps the
corresponding blocks. All lookback-scoped Include rows are filtered by the
R15 windows at `C` (Appendix A.4), so different cleanup progress does not
change the root. `C.checkpointSlot` comes from the retained `blocks.slot`
header or the snapshot floor metadata (R4). At minimum:

- election snapshots (canonical `posvalidators` boundary rows
  `validators_<epoch>_<boundaryBeacon>_chain` only, R27; legacy shared/bare
  keys excluded) for the lag derived from `slotsPerEpoch` (two epochs),
- deterministic finality/justification/chain-equivocation lookback state for
  `ATTESTATION_LOOKBACK_EPOCHS = 10` (`CasperService.java:2942`), computed
  from the committed ancestry and carried as the exact canonical A.9
  `lookback` module entries (`lookback:ckpt`, `lookback:just`,
  `lookback:eq`, `lookback:finality`, `lookback:hdrchain`; R23) with the
  A.9 key/value encodings and windows; `casper` service rows are Node-local
  caches rebuilt from these entries after import, never carried as root
  leaves (`casper` `vote_`/`src_`/`tgt_`/`beacon_` are first-seen gossip,
  `CasperService.java:1993-2002`; `evotes_` is persisted from node-local maps
  with a local finality floor, `:2252-2272`; `eq_` is gossip evidence,
  `:2407-2445`; `ckpt_`/`ceq_`/`jstate_` are best-effort derived caches,
  `:752,7696,2481-2520,5580-5595`),
- pre-window header history committed by the A.9 `hdrchain_anchor` singleton
  (R20) so `blocks`/`txreward` need only the R15 window, not O(chain length)
  leaves,
- bootstrap finality closure (`BOOTSTRAP_FINALITY_LAG_EPOCHS = 4`,
  `ServiceBaseCheck.java:2682`; `EVER_FINALIZED_MAX_STEPS = 4096`,
  `CasperService.java:3394`),
- pending leak state and owner/delta rows (`leak`),
- withdrawal/churn/release queue rows (`withdraw`, `stakeconf`, `postx`),
- `txreward`, `spend_index` and confirmation-ledger rows needed by
  `getActiveStakeDepositsOnAncestryAtPosition` and reward confirmation,
- `brfact` rows inside the R15 window (key block header chainlength >=
  `C.cl - W_confirmed`) and checkpoint linkage proving the floor is on the
  anchor's ancestry; pre-window `brfact` rows are outside the root and are
  not imported; confirmed anchors read `stake_deposits` plus the confirmation
  ledgers, so those are carried too.
- the verified `snapfloor/floor` metadata record (R24/A.10) and the derived
  `floor_<C>` terminator record (R17, §5.2) seeded on import: `walkFacts`
  and `finalityOnAncestry` consume the terminator and stop at `C` instead of
  walking to genesis over missing/pruned bodies or pre-window `brfact` rows;
  full-state rows below the floor use R21 floor membership, not a pre-floor
  header walk.
- `attestation` (`att_<slot>_<pubkey>`) is **not** lookback state carried by
  a snapshot: it is a gossip receive cache persisted on accept
  (`CasperService.java:2717-2722`) and pruned by wall clock, so node subsets
  differ; on import it starts empty and is re-received from peers. `duty`
  guard rows are validator-local and likewise not carried; a restored
  validator reconstructs or imports its own guard out of band (A.3). `casper`
  runtime rows are reset and rebuilt from the canonical lookback entries.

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
  `validatorSet` entries using the exact R16/Appendix A.5 validator-module
  leaf encoding (SMT namespace `validator`, `keyBytes = pubkey`,
  `valueBytes = u32(len(wb)) || wb || u64(activationIndex)`, empty root
  `SHA256("BIGT-SMT-EMPTY-V1")`) and reject unless it equals the anchor field
  and, for `C == A`, `modules["validator"].root`. Reject unsorted pubkeys,
  duplicates, weights outside the valid range, an empty anchor set, or more
  than `MAX_ACTIVE_VALIDATORS` entries; `BridgeValidatorSetCommitment` is not
  accepted as a substitute encoding. Golden vectors and negative tests
  (§16.3) pin the encoding.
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
3. Verify `snapshotBodyHash`/`snapshotId`, the QC, the coverage digest
   (`stateCoverageDigest` against the local R22/A.13 manifest and
   `schemaVersion`/module versions), the chunk manifest and every
   content-addressed chunk via the A.11/R26 frames (`snapoff`, `snapbod`,
   `snapmnf`, `snapchnk`, `snapprf`, `snapqc`), and every membership proof
   needed for import. Obtain the signed `ModuleSelectionManifest` from the
   mandatory genesis/chain-parameter bundle or, on a fresh node with no local
   `settings/moduleSelection`, from the `snapbod` response; verify its
   ML-DSA-87 signature with the genesis-pinned `moduleSetAuthorityPubkey`,
   its `chainId`/`eraId`/`genesisHash`/`parametersDigest` binding, and exact
   equality of its module names/versions with the snapshot body and the local
   installed modules, then persist it in `settings/moduleSelection` (A.13); a
   missing, forged or mismatched manifest rejects with no writes. Verify every
   Include row's leaf key includes its A.8 domain tag/namespace and that the
   rebuilt module SMT root equals `modules[module].root`. A forged validator
   set, wrong root, missing QC, invalid/over-cap control frame, partial chunk
   or conflicting checkpoint aborts with no writes.
4. Import with the A.10/R24 two-phase staging protocol (never directly into
   the live store): verify the floor with non-null finality expectations and
   structural checkpoint epoch/chainlength consistency, and refuse a target
   checkpoint lower than or conflicting with the current verified floor
   (identical target is idempotent; strictly higher replaces atomically);
   validate and write every module store's staging area
   (including the verified floor baseline used by R21), replacing existing
   staging rows for `(snapshotId, storeName)` before inserting; write the coordinator
   staging rows into each store's `snapshot_staging` table (A.10), then
   `snapfloor/journal` record `PREPARED` with per-store staging counts/hashes
   (no live change); advance the journal to `COMMITTED` (the single commit
   point); swap each store's staging into live in its own single transaction
   with an idempotent local `snapshot_apply_state.applied_snapshot_id` marker
   (a crash during any store transaction rolls back that store; a crash
   between stores or after `COMMITTED` rolls forward idempotently); then
   atomically write `snapfloor/floor` (exact A.10 `SnapshotFloor` record:
   checkpoint fields, `stateRoot`, `snapshotId`, `snapshotCommitment`,
   `stateCoverageDigest`, `schemaVersion`, `ruleVersion`, chain identity,
   floor-source flag and header anchor digest), `snapfloor/membership` and
   every compact leaf-only `snapfloor/mtree_<module>` (`FloorMembershipImage`),
   the durable `snapfloor/hdranchain_<anchorChainlength>` `HeaderChainAnchor`
   record for the floor `headerAnchorChainlength`/digest, seed `floor_<C>`, and
   **clear the `snapfloor/journal` key** (or write a transient `ACTIVE`
   completion marker that recovery deletes) in one atomic core store
   transaction (A.10 step 5). Reads and duty stay refused while a
   `PREPARED`/`COMMITTED` journal exists or before that completion transaction
   commits; a matching `ACTIVE` marker is cleared by recovery before serving. Reset all Node-local caches to a
   clean state: do not import `casper`, `attestation`, `duty`, `pos`
   `slotsight_`/`usedslot_`, `attestation_votes` or `subtangle_permission` rows from the
   snapshot. L1 SOCIAL group state is imported (the `social_group_ops` log) and its
   `social_groups`/`social_group_members` projection is rebuilt from it (R6a);
   reset the Node-local snapshot-vote guard (R25/A.12) and record the
   restored-validator requirement. Seed the `floor_<C>` terminator record
   (`V|2`, R17/§5.2) in `ancckpt` from the verified `snapfloor/floor` and the
   imported signed lookback state (`lookback:ckpt`/`just`/`eq`/`finality`/
   `hdrchain`, R23/A.9) and windowed `brfact` rows, so `walkFacts` and
   `finalityOnAncestry` terminate at `C` without pre-floor bodies or
   pre-window `brfact` rows. Rebuild the derived `casper` caches (`ckpt_`,
   `ceq_`, `jstate_`) from the canonical `lookback` entries; gossip-fed
   `casper`/`attestation` caches are empty until peers re-deliver. Keep the
   `snapfloor/floor` record and floor membership index as the R21 source for
   full-state rows below `C`; keep the canonical A.9 `lookback` entries and
   the `hdrchain_anchor` pre-window header commitment (R20).

   **Implementation status (2027-01-02).** `PostgreSQLSnapshotImportStore.swapStaged`
   today replaces only the Include/Mixed domains (tables plus Include/Mixed
   `pos_state` services) and writes the applied marker; it does not yet clear
   Node-local tables or services (`attestation_votes`, `subtangle_permission`,
   `casper`/`attestation`/`duty`), seed `floor_<C>`, or rebuild the derived
   `casper` caches. Node-local rows therefore survive an import unchanged.

   L1 SOCIAL is implemented (R6a): `social_group_ops` is an Include domain (so
   `swapStaged` replaces it), `SocialGroupConfirmation` writes it at block
   confirmation through `BlockConfirmationExtensionRegistry`, and the
   `social_groups`/`social_group_members` projection is rebuilt from the log by
   `SocialGroupStore.ensureProjection` on first use after the import, restart or
   unwind (no post-import hook needed). `l1-social-server`
   `SocialGroupSnapshotDbTest` pins the classification, the collected log, the
   import + rebuild round trip, confirmation idempotency/unwind determinism and
   the read-only admission check; servercore
   `BlockConfirmationExtensionDispatchTest` pins the seam.
5. Remain read-only and accept no validator duty until state is verified and
   the node has caught up to the live tip. Start block sync at
   `checkpointChainlength + 1`; reject peer ranges below the retained floor
   only after the floor is persisted.
6. Initialize Kafka/notify offsets and derived indexes at the floor so a new
   consumer group cannot replay pre-floor blocks into a pruned store. If no
   valid snapshot is available, fall back to existing full sync.
7. On any failure before `COMMITTED`, discard staging state (enumerating
   orphan `snapshot_staging.snapshot_id` values whenever no `PREPARED`/
   `COMMITTED` journal is durable, including when an older transient `ACTIVE`
   marker or a completed attempt's leftover staging rows exist) and leave the
   live store untouched; on a crash after `COMMITTED`, recovery rolls forward
   deterministically through the atomic completion transaction (A.10/B24),
   never leaving a partial cross-store swap readable. The completion
   transaction clears the journal (preferred) or writes a transient `ACTIVE`
   marker; recovery clears a matching `ACTIVE` marker, and a local floor
   advance requires no `PREPARED`/`COMMITTED` journal and deletes any matching
   `ACTIVE` marker in the same core transaction as the new floor, so no
   journal becomes stale against a later floor. When no `PREPARED`/`COMMITTED`
   journal exists, `snapshot_apply_state` markers are reconciled idempotently
   to the current `snapfloor/floor` identity (including after a local floor
   advance, whose markers are `(ZERO_HASH, floor checkpoint hash, floor
   checkpoint chainlength)`). A corrupt/mismatched `snapfloor/floor`,
   `membership`/`mtree_<module>` or `floor_<C>` record defers and never falls
   back to a genesis walk; a missing/mismatched durable
   `hdranchain_<anchorChainlength>` record defers pruning.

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
- stake confirmation, slash/exit and leak facts;
- the finalized checkpoint, justification source/target, RANDAO/seed and
  election-snapshot facts for the lookback window;
- local duty guards are **not** in the floor: they are validator-local; a
  validator rebuilds its own history from the committed ancestry or imports
  its own out-of-band guard (A.3);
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
After snapshot import at `C`, `AncestryFold.walkFacts`,
`AncestryFold.walk` and `CasperService.finalityOnAncestry` must terminate at
the seeded `floor_<C>` record (R17); they must not walk below `C` over
missing bodies or pre-window `brfact` rows. `ancckpt` remains
Derived-recompute because the terminator is deterministically derived from
the imported signed lookback state, not an independent source of truth.

**Header window and floor membership (R20/R21).** `blocks` headers and
`txreward` rows are retained/carried only for `chainlength >= C.cl -
W_confirmed`; pre-window header history is represented by the canonical
`lookback` `hdrchain_anchor` entry (R20/A.9). The floor is recorded in the
authoritative Node-local `snapfloor/floor` record (R24/A.10), which also
supplies `checkpointSlot`, the floor baseline for R21 and the import journal.
For a full-state Include row whose owner block is at/below `F.cl` or below the
retained header window, membership is the R21 floor-membership predicate
(verified floor baseline indexed by `snapfloor/membership` and the compact
leaf-only `snapfloor/mtree_<module>` `FloorMembershipImage`, plus canonical
transitions above `F`), not an ancestry walk over pruned headers. A node whose
floor is older than `C.cl - W_confirmed`, or whose floor
record/membership index is missing or inconsistent with `floor_<C>`, defers/pruned
before serving a root; it never guesses membership or falls back to genesis.
The floor advances only to a strictly higher verified checkpoint (new
`snapfloor/floor`, `membership` and `mtree_<module>` atomically replacing the
old ones and the `floor_<C>` terminator); an old floor is never rolled back.
A locally derived floor (Phase 3b, `floorSource = 0`) uses the same records
with `snapshotId = snapshotCommitment = ZERO_HASH` and zero module chunk
fields (A.10). A local floor advance requires no `PREPARED`/`COMMITTED` journal and, if a
transient `ACTIVE` journal matching the old floor exists, deletes it in the
same core transaction that writes the new floor (an import completes with the
journal cleared, so the journal can never go stale against the new floor). It
first upserts every store's `snapshot_apply_state` marker to `(ZERO_HASH,
target checkpoint hash, target checkpoint chainlength)` in each store
transaction and then writes
`floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>`/
`floor_<C>` in the core transaction; a crash before the core commit leaves the
old floor authoritative and recovery normalizes the markers back to it, a
crash after the commit finds matching markers, and no stale imported marker
survives an import-then-local-floor-advance transition (A.10/B24).

**Durable header-chain anchor (B23).** Before deleting any `blocks` header or
`txreward` row below `C.cl - W_confirmed`, the node must have (a) the in-root
`lookback:hdrchain` digest for `C` and (b) a committed durable
`snapfloor/hdranchain_<anchorChainlength>` `HeaderChainAnchor` record
(`anchorChainlength = max(0, C.cl - W_confirmed) - 1`, A.10) in the core
store. The anchor record is written in its own durable transaction before the
delete transaction; a crash between root computation and floor/delete leaves
the anchor digest recoverable and headers that still exist, and a crash after
the delete recovers by reading the durable anchor rather than recomputing a
digest over deleted headers. If the durable record is missing or mismatched,
header/`txreward` deletion is refused (B23) and root/lookback restoration
defers; the digest is never guessed from a partial header range.

**Floor terminator record (R17).** The record is stored in `ancckpt` at key
`floor_<checkpointHashHex>`; it is NOT a `Fold` record and
`AncestryCheckpointIndex.load` reads only `fold_`. It is deterministically
derived from the authoritative `snapfloor/floor` record (R24/A.10); both must
agree on checkpoint fields, state root, snapshot id, coverage digest and
versions or the terminator is corrupt (defer/pruned). Exact line format:

```
V|2
H|<checkpointHash>|<chainlength>|<epoch>|<slot>|<highestFinalizedEpoch>|1
B|<beaconHash>|<chainlength>|<epoch>|<epochStart 0/1>          # windowed
C|<blockHash>|<confirmingChainlength>|<confirmingBeacon>        # windowed
E|<position>|<blockHash>|<kind>|<pubkey>|<amount>|<withdrawalCredentials>|<txHash>|<activation>|<evaluationEpoch>|<confirmingBeacon>|<bondOutputIndex>|<applied 0/1>
D|<stateRoot>|<snapshotId>|<snapshotCommitment>|<coverageDigest>  # FSS binding (ZERO_HASH snapshotId/snapshotCommitment when floorSource=0)
```

`windowed` means the row satisfies the R15 window `position >= C.cl -
W_confirmed`; the `B|`/`C|`/`E|` rows are exactly the windowed rows imported
from the snapshot (deterministically derivable from the imported lookback and
windowed `brfact` state), and the finality fields are the verified values for
`C`'s ancestry. `<highestFinalizedEpoch>` is the canonical A.9
`lookback:finality` result
(`CasperService.finalityOnAncestry(C.cl, E_chain(C)).highestFinalizedEpoch`),
which is at most `checkpointEpoch - 1`; it is never set to `checkpointEpoch`
(A.10). The trailing `1` is the verified finality flag
(`SnapshotFloor.flags` bit 0 and `lookback:finality.finalityComplete` must both
be `1`). Reader path:

- `AncestryCheckpointIndex.loadFloor(store, beacon)` reads `floor_<hex>` into
a `FloorTerminator` record (distinct type from `Fold`).
- `AncestryFold.walkFacts`: for each cursor, after checking `load` (full
fold), check `loadFloor`. On a terminator, build the result from the
windowed `B|/C|/E|` rows filtered by `positionBound` exactly like
`fromCheckpoint`, set `complete=true`, and record the floor checkpoint on the
returned fold. If `positionBound >= 0 && positionBound < C.cl - W_confirmed`,
throw the deterministic pruned/deferred error (`PrunedAncestryException`);
never return a silent partial fold. The body-walk path in `AncestryFold.walk`
applies the same check before reading a block below the floor.
- `CasperService.finalityOnAncestry`: when `load(store, cursor)` is null,
check `loadFloor(store, cursor)`; use its `highestFinalizedEpoch` and
`finalityComplete` and stop the scan, exactly as the full fold shortcut does
(`CasperService.java:3270-3288`). `finalizedAnchorOnAncestry` and
`finalizedAnchorOnAncestryBelow` inherit this.
- Below-floor consensus state (active set, lifecycle, leak, stake) is read
  from the imported Include modules (`stake_deposits`, `pos_state`,
  `lookback`), never from the terminator's windowed `B|/C|/E|` rows. Full-state
  rows below the floor use the R21 floor-membership index
  (`snapfloor/membership` + compact leaf-only `snapfloor/mtree_<module>`, A.10)
  backed by the verified floor baseline; a missing/corrupt
  `membership`/`mtree_<module>`, `floor_<C>` or `snapfloor/floor` on a
  snapshot node defers/pruned, never falls back to a genesis walk over missing
  bodies. Clearing rules are B17/B24: `floor`/`membership`/`mtree_<module>`/
  `hdranchain_<anchorChainlength>`/`floor_<C>` are replaced only atomically by
  a strictly higher verified floor (the old `floor_<old>` terminator removed in
  the same completion transaction) or cleared only by an operator full-DB
  reset, never by a failed or discarded pre-`COMMITTED` import, never by time
  cleanup and never by branch unwind.

### 5.3 Pruning, retention, Kafka and preflight

- First fix `BlockStoreService.cleanUpDo` so spent-output, `spend_index` and
  spent-order deletion is bounded by the finalized checkpoint using the R15
  deterministic windows, not by the confirmed tip's block time or
  `lastMiningRewardBlock - 500` reward blocks
  (`BlockStoreService.java:4467-4479`). Appendix B maps every path, including
  the `SlotService.prunePosState` windows and the node-local cache prunes
  (`casper`, `attestation`, `pos` sightings) and
  `CasperService.pruneJustificationStatesBelow`/`pruneLeakKeys`. Node-local
  cache deletes (B7a/B8/B14) are explicit exceptions and do not affect the
  root, but still keep the lookback needed to serve consensus.
- Expand pruning beyond `pruneBlockBytes`, which currently blanks only
  `TRANSFER` and `BEACON` bodies (`DatabaseFullBlockStore.java:1663-1675`).
  Token, order, prediction, contract, security, bridge and other module
  bodies need explicit coverage or a documented archive-only policy. A
  "pruned" ORDER chain that keeps token/order bodies may not save the expected
  space.
- Keep headers/hashes, reward-chain links, checkpoint roots, manifests,
  quorum certificates, anchor proofs and the lookback window. Full bodies are
  optional on archive nodes. The root and snapshot carry only the R15 header
  window (`chainlength >= C.cl - W_confirmed`) plus the A.9 `hdrchain_anchor`;
  a node may retain extra old headers locally, but the root filter ignores
  them (R20). Full-state rows below a verified floor use the R21 floor
  membership baseline, and cleanup deletes only R15-expired headers/txreward
  rows below the boundary (B23) while never deleting the anchor digest.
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
  config change. Snapshot serving uses the A.11/R26 wire catalogue and caps
  (`snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc`/
  `snaprej`; normal leaf chunk <= 1 MiB, single oversize leaf chunk <= `MAX_CANONICAL_LEAF_BYTES = 24 MiB` with `snapchnk` cap 24 MiB + 4 KiB, manifest/proof pages <= 8 MiB (single-leaf proof page <= 24 MiB + 16 KiB), QC <= 8 MiB,
  body <= 1 MiB with manifest carrier <= 1 MiB + 64 KiB + 4 KiB, absence
  request <= `MAX_KEY_MATERIAL_BYTES + 4096 = 69,632`), pagination, hash
  verification, rate limits and an explicit
  age policy; it advertises `NODE_SNAPSHOT` (`1L << 11`) only while a verified
  floor snapshot is being served.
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

### 5.3.1 Snapshot cadence and floor advance (R28)

The interval is **not** set by storage or DB size — those are bounded by the
retention floor (R15/R21). It is set by two hard ceilings that already exist in
`SnapshotConstants`, both of which fail closed:

| Constraint | Value | At 8 slots/epoch, measured rate | Effect |
|---|---|---|---|
| R21 floor distance `F.cl >= C.cl - W_CONFIRMED` | 4,688 chainlengths | ~17.4 h | **hard ceiling**: a node that imported a snapshot must find a newer one before its floor leaves the window |
| R3 anchor freshness `currentSlot - anchor.slot <= WITHDRAWAL_DELAY_SLOTS` | 8,192 slots | ~27.3 h | hard ceiling on the age of the newest snapshot, else a fresh node has no valid anchor and full-syncs |
| R4/R12 epoch alignment (`snapshotCommitment` rides the boundary beacon) | 8 chainlengths = 1 epoch | 96 s | interval must be a whole number of epochs |

Chosen: **`SNAPSHOT_INTERVAL_EPOCHS = 128` epochs = 1,024 chainlengths**
(= `0.22 * W_CONFIRMED`), keep the newest **`SNAPSHOT_KEEP = 8`** snapshots,
and advance the floor to each snapshot's `C`. Margins: >= 4x on the floor rule
(1,024 vs 4,688) and >= 8x on anchor freshness (1,024 chainlengths ~= 1,024
slots at the nominal one-chainlength-per-slot rate, vs 8,192 slots).

Rejected alternatives: `>= 512` epochs (4,096 chainlengths = 0.87
`W_CONFIRMED`) leaves no room for one missed snapshot or a finality stall;
`64` epochs (512 chainlengths) halves the join replay (8 MB -> 4 MB) while
doubling snapshot production/signing and retained bytes. The cadence is
expressed in chainlengths, not wall clock, because the ceilings are in
chainlengths/slots and the epoch alignment is 8 chainlengths regardless of the
block rate.

**Measured baseline** (prod L0 `s2001.bigt.ai`/`layer0`, 2027-01-02, genesis
`6cbfd401…`, confirmed chainlength 404,051, slot 22,165,571, 62.5 days since
genesis):

| Table / metric | Measured | Note |
|---|---|---|
| database total | 3,432 MB | `pg_database_size('layer0')` |
| `blocks` | 3,246 MB / 413,692 rows (~8.2 KB/row incl. indexes) | 95% of the DB; bodies dominate |
| `txreward` | 165 MB / 409,836 rows (~420 B/row) | 5% of the DB |
| `outputs` | 9,352 kB / 18,412 rows | full-state carry (R20), grows with activity |
| `pos_state` | 1,520 kB / 266 rows | pruned consensus caches |
| all other tables | <= 96 kB each | `stake_deposits` 3 rows, `tokens` 1, `userdata`/`anchor` 0 |
| chainlength rate | 6,461 confirmed blocks/day | 404,051 in 62.5 days (~1 block/slot) |
| R15 header window (4,688 chainlengths) | 4,688 rows / 30 MB bodies | what cleanup keeps |
| unpruned growth | ~53 MB/day, ~1.6 GB/month | bodies + `txreward` |
| **pruned ratio today** | **0%** | nothing is blanked: prod runs `full` mode, `pruneBlockBytes` only runs in `fullpruned` and only for confirmed BEACON/TRANSFER bodies; 0 blanked rows in `blocks` on both L0 and L1 SOCIAL |
| **pruned ratio at steady state** | **98.6%** of chainlengths and **98.6%** of block-body bytes; DB ~3.4 GB -> **~58 MB** (~59x) | measured 2027-01-02 on L0 and L1 SOCIAL: window 4,688 + 1,024 cadence = 5,712 of 404,760 = 1.41% kept; L1 SOCIAL 5,712 of 401,280 = 1.42% (both 6,410-6,462 chainlengths/day, so the window covers ~21 h) |

Derived from the baseline:

- **Pruned steady state** (floor = latest snapshot `C`): 30 MB `blocks` + ~2 MB
  `txreward` + ~12 MB full-state ~= **45-60 MB**, ~60x smaller than today, so
  the 4,096-step ancestry/finality walks stop being random I/O on an 8 KB/row
  table. Re-measured 2027-01-02 on both chains (bodies 79.8% of the DB on L1
  SOCIAL, 78.4% on L0; 99.998% / 99.978% of body bytes are BEACON+TRANSFER and
  prunable; mean beacon body 6.9 kB, row without body 199 B): the retained
  window is 38.7 MiB of bodies + 1.8 MiB index + 2.1 MiB `txreward` + ~12 MiB
  snapshot + ~2.4 MiB other `pos_state` ~= **58 MB**, i.e. **98.3% of the
  database dropped** and 98.6% of rows/bodies pruned. Bodies are blanked
  (`pruneBlockBytes`, fullpruned), pre-window `blocks` headers and `txreward`
  rows are deleted (R20/B23). The exact query set and the per-chain table are in
  `helper/prod/resetsimu.md`.
- **Snapshot artifact**: state-at-C ~= 12 MB today (~13 x 1 MiB leaf chunks,
  4,096 leaves per chunk; body <= 1 MiB, QC <= 8 MiB per R26). Retaining 8
  costs ~100 MB per node/seeder, ~30 h of re-import choices.
- **New-node join**: snapshot (~12 MB) + replay of at most one interval
  (1,024 chainlengths ~= 8 MB, <= 1,024 blocks to validate) ~= **20 MB**, vs
  3.25 GB and 404,213 blocks from genesis (~160x less data, ~400x fewer
  blocks).
- **Per-interval cleanup batch**: ~1,024 `blocks` (~8 MB) + ~1,024 `txreward`
  rows — small batched deletes, no long locks or vacuum storms.
- **Snapshot production**: ~6.3 snapshots/day at the measured rate (one per
  ~3.8 h); production and snapshot votes are off-consensus (R14) and never
  gate proposal, attestation, confirmation or finality.

Caveats to re-measure in the Phase 0.5 baseline (§8): `outputs` (and the R20
permanently-carried tables) grow with chain activity, not with chainlength, so
the snapshot artifact and the 25% target must be checked against the measured
state-at-C size; and the join replay is bounded by the *configured* interval,
so a larger configured interval lengthens the tail replay proportionally.

### 5.4 State coverage decision

The detailed classification is in §4.3 and Appendix A. The minimum
acceptable snapshot for history/UTXO reduction is core UTXO + confirmation
ledgers + bridge/`vault` + token/stablecoin current state + stake/validator/
leak state + lookback/election/finality facts. `duty` guards, `casper`
finality/vote caches, `attestation` gossip caches and `pos` sighting rows are
validator/node-local and are not carried; the restored validator reconstructs
or imports its own guard out of band. The full-state option adds orders,
matching, predictions, contract/EVM and security module rows; social
admission tables are Node-local in the baseline.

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
| State encoding/root | `bigt-ai-core` state/root codecs; no module imports | deterministic binary encoding, R19 domain tags/namespace map, golden vectors, SMT proofs/chunks, A.9 lookback leaves, R20 `hdrchain_anchor`, R21 floor membership |
| Snapshot SPI/import/export | `bigt-ai-servercore` service interface + `StoreFactory` wiring; module stores implement | `BlockStoreInterface` stays chain-agnostic; module capabilities only; `snapfloor` `floor`/`journal`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>` (R24/A.10); `snapshot_staging`/`snapshot_apply_state` tables; staging/import capability and crash recovery (R24) |
| Consensus commitment/validation | `ServiceBaseCheck`, `ServiceVerifyReward`, `SlotData`, `SlotDataCodec`, `BeaconCommitment`, `NetworkParameters` | fresh genesis/explicit approval; v6 codec, v5 removed, `snapshotRuleVersion` and genesis-pinned `moduleSetAuthorityPubkey` in the shared parameter group, no activation gates; R27 slot/posvalidators rules; R25 snapshot-vote guard; R12 L0 release boundary |
| Fold/finality/election floor | `AncestryFold`, `AncestryCheckpointIndex`, `SlotService`, `CasperService` | compact floor replacing 200k cap; `stakesnap` base + checkpoint ancestry check; R21 below-floor membership and `floor_<C>`/`snapfloor/floor` consistency; consensus-read (R1) |
| Pruning job | store maintenance/`PostgreSQLFullBlockStore`, `ServerConfiguration` retention config, `BlockPruneService` | batched, crash-safe, resumable; floor persisted no later than deletion; R20 `blocks`/`txreward` window + B23; keep manifest/QC/anchor digest |
| Sync/P2P | requester/sync services, `P2PNodeConfig`/handshake/addr, snapshot chunk serving, `P2PRelayService` | dynamic real floor, `NODE_SNAPSHOT` service bit, A.11/R26 wire frames and control caps, manifest/proof pagination, fallback to full sync |
| Module codecs | `l1-order-server` (tokens/orders/contract/stablecoin/security/predictions), `l1-social-server`, `l1-payment-server` as selected | versioned per module; R22/A.13 compiled module version map and coverage digest; no cross-module imports |
| L0 | `layer0-server` only after explicit L0 approval and a fresh L0 genesis | L0 is production settlement; do not protrude L1 changes into it. R12 release boundary: pin L0 production to the pre-v6 image/core artifact or cut a separately approved L0 fresh genesis; never rebuild L0 from the v6 tree or run a mixed v5/v6 mesh; the shared parameter set (v6 codec, `snapshotRuleVersion`, `moduleSetAuthorityPubkey`) changes the L0 `parametersDigest`/handshake and the release manifest pins the L0 image digest/commit, parameter digest and authority key |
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
| **0. Decisions and specification** (no code) | Plan approved for design work only | Decision record separating (a) closed decisions (R1-R28, Appendices A/B signed as implementation baseline, ORDER-first scope, `C == A` only) from (b) the §9 open decisions with owner and date (state-at-C mechanism, root algorithm/budget, anchor operational procedure, retention/archive policy, minimal vs full module carry, L0/go-live, L0 release-boundary choice). B disposition recorded in `plan/consensus-era-rebase.md` | `git rev-parse HEAD`; review of `plan/verification/2026-12-27-plan-review/` | Every §9 open decision has an owner and a recorded choice or an explicit deferral; no code started | `plan/verification/<date>-phase0/README.md` | 0 unresolved blockers for Phase 0.5/1; manifest has 0 unclassified tables/services/columns and 0 duplicate classes; every table/service/synthetic entry has a namespace, module and domain tag (A.8); `schemaVersion`/coverage golden vectors match A.13 |
| **0.5. A-local-pre and baseline** (no consensus change) | Phase 0 decisions for the operational items; operator confirmation for any L0 deployment change | Baseline artifact: per-table bytes/row counts including `blocks` headers, `txreward`, `userdata`, `evm_receipt`, `security_snapshot`, `anchor` and `stake_bond_burns`; Kafka topic bytes, `fullpruned` before/after size, startup time with/without preflight, root/sync metrics (if benchmark harness present); simulated snapshot size under R20 windowing and the R20 permanently-carried set; fix `p2p.prunedBelow` dynamic floor; bound `cleanUpDo` by finalized checkpoint; Kafka helper-doc corrections; preflight archive-report/downgrade policy; tests showing `pruneBlockBytes` coverage | `mvn -q -DskipTests package`; `mvn -B verify`; `helper/check-layer-deps.sh`; baseline SQL/Kafka/time commands below; `helper/fulltest/run-tests.sh` | Baseline artifact committed; unit/DB tests green; no consensus verdict changed | `plan/verification/<date>-phase0.5/` (`baseline.sql`, `baseline-kafka.txt`, `baseline-timing.txt`, `mvn-verify.exit`, `layer-deps.log`, `snapshot-size.md`) | Baseline recorded with date and commit; `p2p.prunedBelow` equals `BlockPruneService.prunedChainLength` after a prune pass; cleanup predicate uses finalized checkpoint; keep window unchanged at 4688; 25% snapshot target met for R20 or explicitly re-ratified with header/txreward/permanent-table bytes in `snapshot-size.md` |
| **1. Canonical encoding, state at C, root** (no consensus wire change yet) | Phase 0.5 green + state-at-C mechanism chosen | Deterministic codecs and SMT roots for core/UTXO, tokens/stablecoins, stake/validator/leak/lookback, bridge/vault and selected modules; every leaf uses the exact Appendix A column/key manifest with the R19 domain tag and A.8 namespace map (including excluded wall-clock/surrogate columns: `evm_receipt.inserttime` and `orderresult.inserttime` excluded; `matching`/`contractresult` block-time `inserttime` included) and the R18/R21/Appendix A.6 state-at-C predicate (committed ancestry at `<= C.cl` or floor membership; no unconfirmed/orphan/side-branch rows; mutable `blocks.confirmed`/`solid`/`outputs.confirmed`/table `confirmed` flags excluded; canonical `spent`/spender/claim/burn/lifecycle values); planned additive `blocks.slot` and `matching.blockhash`/`chainlength`; R20 `blocks`/`txreward` window and A.9 `hdrchain_anchor`; R23/A.9 lookback leaf entries with golden vectors; R22/A.13 coverage manifest canonical bytes including kind-4 per-prefix entries, `schemaVersion` composition and golden digest vectors (fixtures A/B/C); R27 canonical `blocks.slot`/non-BEACON/legacy-posvalidators rules; R24/A.10 `snapfloor` floor metadata record (selector read path); R15 root filter/window applied after R18/R21 at `C`; node-local tables/services (`casper`, `attestation`, `duty`, `pos` sightings, `attestation_votes`, social/subtangle, `snapfloor`) excluded and caches reset/rebuilt on import; per-validator duty/snapshot-vote guard out-of-band path; golden vectors; proof/chunk generators; state-at-C implementation with tests across pruned/unpruned, differing cleanup stages, unconfirm/reconfirm, restart, two independent stores, two nodes at different tip/finality/gossip states, unconfirmed/orphan/side-branch rows at the tip and mutable flag toggles; negative tests for tampered/missing/duplicate rows, absent rows, spent outputs, unknown schema/column, node-local fields, same-width key collisions (`blocks.hash`/`txreward.blockhash`/`tokens.blockhash`/`anchor.blockHash`/`contractevent.blockhash`), below-floor token/UTXO/stake rows after import at `C0` then `C1` (R21); snapshot import seeds the `floor_<C>` terminator record (R17) from `snapfloor/floor` and `walkFacts`/`finalityOnAncestry` terminate without pre-floor bodies or pre-window `brfact`; `brfact` root window; selector slot from retained `blocks.slot`/`snapfloor/floor` | `mvn -B verify`; DB integration tests in `bigt-ai-servercore`/`l1-order-server`; `helper/check-layer-deps.sh` | Identical root on two independent PostgreSQL stores, across restart/replay/unconfirm/reconfirm, pruned vs unpruned, different cleanup progress, different tip/confirmation stages and different node-local cache/gossip states; unknown schema/namespace/domain fails closed; every included/excluded column and predicate matches Appendix A; no included leaf contains a wall-clock or mutable validation flag | `plan/verification/<date>-phase1/` | Root time targets: incremental confirm/unconfirm update p95 <= 5 ms; epoch-boundary emission p95 <= 250 ms; full root recompute <= 60 s on the recorded ORDER baseline; 0 nondeterministic roots across 10 runs; manifest conformance test covers 51/51 tables (47 baseline + planned `snapshot_staging`/`snapshot_apply_state` + `social_group_ops`/`social_group_projection`), 38/38 services (35 baseline + planned `snapfloor` + `bridge_light_client`/`bridge_certificate`), every A.8 service prefix as a kind-4 entry, and A.9/A.13 synthetic entries; `stateCoverageDigest` equals the A.13 golden layout/vectors (fixtures A 432, B 645 and Mixed/per-prefix C 1260 bytes) |
| **2. Consensus commitment/validation** (fresh genesis, explicit approval) | Phase 1 green; approval for consensus change; fresh-genesis plan | `SlotData.snapshotCommitment` with `copyWithoutProposerSignature` and compact codec/structural-reader updates (R12), codec v6 (v5 removed), `snapshotRuleVersion` and `moduleSetAuthorityPubkey` in the shared parameter digest with the authority key supplied in the genesis/chain-parameter bundle (`moduleSetAuthorityPubkey` is a 2592-byte ML-DSA-87 pubkey, no activation height), `ServiceBaseCheck`/`ServiceVerifyReward` validation, selector strict-below-`e` helper, retained `blocks.slot`/`snapfloor/floor` slot source with pruned-body, non-BEACON `-1`, missing-slot/floor and missing-pubkey-index defer tests and no `isEpochStartBeacon` body decode (R4/R27), snapshot vote message/duty and `SnapshotQC` encode/verify/bitmap/size caps with LSB-first bitmap and ascending-signature-order tests (R14), durable `snapshot_vote_<sha256(pubkey)>_<epoch>` guard with restart/restore/fail-closed tests (R25/A.12), canonical `posvalidators` `_chain` membership and sibling/legacy tests (R27/A.7), validator-module leaf golden vectors plus negative tests and anchor validator-set-root recomputation/full equality-field tests (R16/A.5), Invalid-vs-defer matrix, forged-set/stale-anchor negative tests, two-node equivalence, reorg/finality-boundary tests, L0 release-boundary pinning evidence (R12) | `mvn -B verify`; targeted tests; one coordinated fresh-genesis test mesh | Wrong root/commitment/QC/anchor/schema rejects as Invalid or refuses; missing local state or retained slot/floor defers and never commits `-1`; no partial writes; old v5 codec rejected; `snapshotCommitment` included in `BeaconCommitment` via copy+codec; snapshot votes are domain-separated and do not use existing attestations; a conflicting snapshot vote is refused after restart/restore; selector never commits `-1`; L0 image/artifact pin, parameter digest and `moduleSetAuthorityPubkey` are recorded and no mixed v5/v6 L0 mesh exists | `plan/verification/<date>-phase2/` | 100% of failure-matrix rows covered by a named test; QC worst-case <= 4,738,294 bytes and below the 8 MiB `snapshot.maxQcBytes` cap; snapshot-vote guard refuses conflicting digest and fails closed; no activation height/toggle |
| **3a. A-local-pre operational hardening** | Phase 0 decisions; any consensus change still gated | `p2p.prunedBelow` dynamic update path (re-advertise/reconnect), finality-bounded `cleanUpDo` with `prunedPriceTicker` kept disabled, R15 C-derived Include-row cleanup windows (`outputs`/`spend_index`/`orders`/`brfact`/`posvalidators`/`slotmap`/`withdraw`/`leak`), node-local cache exceptions for `casper`/`attestation`/`pos` sightings/duty (`B7a`/`B8*`/`B14`/`B18`/`B19`), block-keyed `leak` `owner_`/`leakburn_` cleanup, `pruneLeakKeys` exception rules, different-cleanup-stage and two-node root parity tests, deterministic RPC/API errors for pruned history, preflight report/downgrade policy, Kafka offset bootstrap/pre-floor replay suppression, archive policy, helper doc corrections | `mvn -B verify`; `helper/check-layer-deps.sh`; `helper/fulltest/run-tests.sh`; `helper/fulltest/fault-drill-5.sh`; `helper/fulltest/seed-outage-drill.sh`; `helper/fulltest/leak-drill-5.sh` | All suites/drills pass; no consensus verdict change; P2P floor matches persisted floor; pre-floor Kafka replay impossible; Include cleanup uses the same R18+R15 predicate as the root filter; node-local cache cleanup never changes the root | `plan/verification/<date>-phase3a/` (`run-tests.log`, `fault-drill-5/final-snapshot.txt`, `seed-outage-drill/final-snapshot.txt`, `leak-drill-5/final-snapshot.txt`, `mvn-verify.log.gz`) | Drills exit 0; cleanup never deletes Include rows above finalized checkpoint or outside R15 window; `pruneBlockBytes` coverage tests name every body type; snapshot floor monotonic |
| **3b. A-local-consensus: compact floor + deeper pruning** (fresh genesis, explicit approval) | Phase 1/2 green; approval for consensus-read fold replacement; Phase 3a green | Compact active-set/lifecycle floor replacing `MAX_CONFIRMED_BLOCKS`; retained `blocks.slot` additive header column, `snapfloor/floor` floor metadata and R21 floor membership index (`snapfloor/membership` + compact leaf-only, O(N), no depth-256 node image `snapfloor/mtree_<module>` `FloorMembershipImage` with `MAX_CANONICAL_LEAF_BYTES`/image caps, size formula, 10k/100k/1M-leaf scale benchmark); durable `snapfloor/hdranchain_<anchorChainlength>` records and local-floor `snapshot_apply_state` marker protocol; floor advancement rule and `floor_<C>` consistency; **R20 `blocks`/`txreward` window cleanup (B23) only after durable anchor persistence**; regression past the cap for validation and `AncestryCheckpointIndex`; floor-aware readers; expanded `pruneBlockBytes` coverage per approved policy; deterministic pruned/deferred errors; `AncestryCheckpointIndex` remains derived; seeded floor terminator after snapshot import; two-store/pruned-node equivalence | `mvn -B verify`; DB parity tests (`FoldFirstActiveSetDbTest`, `FoldLedgerEquivalenceTwoStoreDbTest`, `PrunedAnchorSeedParityDbTest`, `SlashingBoundaryPrunedParityDbTest` patterns); `helper/check-layer-deps.sh`; fresh-genesis mesh | Validation and checkpoint writes work past 200,000 confirmed blocks; pruned node agrees with full node in the retention window; old ranges return deterministic results; no state lost; `walkFacts`/`finalityOnAncestry` terminate at the `floor_<C>` terminator with no pre-floor bodies or pre-window `brfact` rows; below-floor full-state rows use R21 membership with the compact leaf-only image and the 4687-hop boundary; `blocks`/`txreward` window cleanup (B23), `brfact` window cleanup (B16) and `floor_<C>` seed (B17); `FloorMembershipImage` size is O(N) within the declared formula/caps (1M-leaf scale test) and startup/proof benchmarks are recorded | `plan/verification/<date>-phase3b/` | Regression at cap passes with lowered test cap and >200k simulation; root/ancestry equality 100% on fixture chains; prune keep window >= 4688 until floor tests pass; prune throughput >= 100 chainlengths per scheduled pass (`STEP`) and >= 10,000 rows/min on baseline; >= 95% eligible bodies blanked within one sweep; snapfloor/floor and floor_<C> match; `FloorMembershipImage` has no stored internal-node image and 1M-leaf scale benchmark meets the declared image-size bound |
| **3c. A-sync: root/QC + snapshot sync + archive serving** (fresh genesis, explicit approval) | Phases 2 and 3b green; mandatory anchor policy, validator-set-root/equality tests and negative tests; Phase 3a Kafka/preflight policy; L0 release-boundary decision (R12) | Snapshot export/import with the R24/A.10 two-phase staging/journal protocol (completion clears the journal; no stale `ACTIVE` journal after a floor advance) and crash recovery, pinned `TrustAnchor` (operator-trusted as finalized; `C == A` accepted; `C != A`, including `C > A` and `C < A`, refused; validator-set root recomputation and full field equality), signed `ModuleSelectionManifest` from the mandatory genesis bundle or authenticated `snapbod` carrier for fresh nodes, snapshot vote collection and `SnapshotQC` verification, R26/A.11 wire catalogue/capability bit/manifest pagination/proof pages (including full canonical `SnapshotVote` `snapvote` payload and `MAX_CANONICAL_LEAF_BYTES=24 MiB` single-leaf chunk/single-leaf proof-page caps), snapshot serving limits/age policy, readiness/read-only/inactive duty rules, node-local cache reset and canonical A.9 lookback rebuild on import, per-validator duty and snapshot-vote guard out-of-band path and fail-closed signing, Kafka/derived-index floor bootstrap, archive preflight report, fallback to full sync; full-state vs incremental harness; L0 pre-v6 pinned-image evidence | `mvn -B verify`; `helper/check-layer-deps.sh`; `helper/fulltest/run-tests.sh`; `helper/fulltest/fault-drill-5.sh`; `helper/fulltest/seed-outage-drill.sh`; `helper/fulltest/leak-drill-5.sh`; snapshot tamper/missing-QC/wrong-anchor/C!=A/crash-at-each-import-stage/root-window/floor-terminator/node-local-cache/cap-violation/duplicate-chunk tests | Fresh node from verified FSS + tail reaches the same state root and tip as full replay, including with different local cleanup stages and different node-local cache/gossip states; snapshot carries no node-local casper/attestation/duty/sighting rows and a restored validator without a guard refuses to sign until reconstructed/imported; forged validator set/wrong anchor/C!=A/partial chunk/over-cap control frame/duplicate-conflicting chunk rejects with no writes; every crash stage either leaves live untouched or recovers deterministically through the atomic completion transaction; all drills pass | `plan/verification/<date>-phase3c/` (`snapshot-sync.log`, `memory-only-node.json`, drill final snapshots, disk/Kafka measurements, `crash-matrix.md`, `l0-release-pin.md`) | Snapshot artifact <= 25% of baseline full-history DB bytes at same checkpoint (R20 target re-ratified in Phase 0.5 if needed); normal leaf chunk <= 1 MiB, single oversize leaf chunk <= `MAX_CANONICAL_LEAF_BYTES = 24 MiB`, with QC/manifest/proof/body/manifest-selection control frames within their A.11 caps (QC <= 8 MiB, manifest/proof page <= 8 MiB, single-leaf proof page <= 24 MiB + 16 KiB, body <= 1 MiB + 64 KiB + 4 KiB, absence request <= 69,632); fresh-node manifest import verified; wire bytes <= 1.5x artifact for full-module import (control frames/proof pages measured separately); snapshot sync time <= 25% of full replay; DB growth reduction >= 50% over a 14-day simulated baseline; snapshot cadence equals the configured R28 interval (default 1,024 chainlengths = 128 epochs), the newest served snapshot's `C.checkpointSlot` is within 8,192 slots of the current slot, a configured interval >= `W_CONFIRMED` is refused, and the fresh-node tail replay is <= one interval |
| **4. Option B** | Deferred (R8) | Not delivered here; see `plan/consensus-era-rebase.md` | N/A | Not part of this plan | `plan/consensus-era-rebase.md` | No B work without separate approved design, explicit approval and fresh genesis |

**Baseline measurement task (Phase 0.5).** Define and record in one artifact:

- Postgres table sizes/row counts, with separate rows for `blocks` headers,
  `txreward`, `userdata`, `evm_receipt`, `security_snapshot`, `anchor` and
  `stake_bond_burns` (needed for the R20 decision and the 25% target):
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
- Snapshot sync: artifact bytes, leaf chunk count, manifest/proof/QC control
  frame bytes, total wire bytes, wall time and bandwidth on a controlled
  link/mesh; simulated artifact size under the R20 header window and
  permanently-carried set.
- Snapshot cadence inputs (R28, §5.3.1): confirmed chainlength rate per day,
  snapshot artifact bytes and leaf chunk count at the measured state-at-C,
  join replay bytes at `SNAPSHOT_INTERVAL_EPOCHS = 128` (1,024 chainlengths),
  snapshots per day and retained bytes at `SNAPSHOT_KEEP = 8`, and the
  re-measured pruned steady-state DB size (`blocks` window + `txreward` +
  full-state tables) with the prune batch size per interval.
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
- **Manifest/encoding (R19/R22/A.13):** every table, service/prefix and
  synthetic module entry appears exactly once with namespace, module, domain
  tag, class, key/value encoding and at-C predicate; a generated check reports
  0 unclassified, 0 duplicate and 0 namespace-less rows; `stateCoverageDigest`
  has the canonical byte layout and golden vector; `schemaVersion` composition
  and module versions match; unknown table/service/prefix/column/schema fails
  closed; same-width key collision tests pass.
- **Floor membership and headers (R20/R21/R27):** `blocks`/`txreward` root and
  snapshot rows are R15-windowed with an authenticated `hdrchain_anchor`;
  a snapshot imported at `C0` and advanced to `C1` keeps below-`C0` token,
  UTXO and stake rows under the deterministic floor-membership rule and
  excludes sibling/off-ancestry rows; `blocks.slot` canonical values, legacy
  `posvalidators` exclusion/defer and `snapfloor/floor`/`floor_<C>` round-trip
  tests pass; the Phase 0.5 baseline records header/txreward/permanent-table
  bytes and ratifies the 25% target.
- **Lookback/floor/vote guard (R23/R24/R25):** A.9 lookback golden vectors and
  root rebuild pass; `snapfloor/floor` missing/corrupt/cleared tests pass (a
  failed or discarded pre-`COMMITTED` import never clears an existing floor)
  and the selector/floor-membership read path is covered; the
  `snapshot_vote_<sha256(pubkey)>_<epoch>` guard survives restart/restore, refuses a
  second/conflicting digest and fails closed when unreadable.
- **Wire/QC (R26/A.11):** worst-case QC 4,738,294 bytes fits
  `snapshot.maxQcBytes`; leaf chunks <= 1 MiB and control frames within their
  declared 8 MiB/1 MiB caps; oversize, truncated, duplicate-conflicting,
  wrong-index, wrong-version and wrong-snapshotId frames reject with no
  writes; the Phase 3c chunk target is consistent with the control-frame
  exemption.
- **Import/L0 boundary (R12/R24):** crash-at-each-stage tests leave the live
  store untouched before `COMMITTED` and recover deterministically through the
  completion transaction after it, with no partial cross-store swap readable; `helper/check-layer-deps.sh`
  passes; the L0 release-boundary decision (pre-v6 pinned L0 image/core
  artifact or separately approved fresh L0 genesis) is recorded in §7/§15 and
  Phase 2/3c evidence, with no mixed v5/v6 L0 mesh.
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
10. **Header/root growth and permanent state.** R20 windows `blocks`/`txreward`
    and anchors pre-window headers with `hdrchain_anchor`, but `userdata`,
    `evm_receipt`, `security_snapshot`, `anchor` and `stake_bond_burns` remain
    permanently carried full-state (activity-driven). The Phase 0.5 baseline
    must measure them and explicitly ratify the 25% snapshot target; a silent
    assumption that "late" state is small is not allowed. The local floor
    membership image is the compact leaf-only `FloorMembershipImage` (O(N)
    leaves; no depth-256 internal-node image), and its size accounting/caps
    and startup/proof costs are measured in Phase 0.5/3b; B23 deletion also
    requires the durable `snapfloor/hdranchain_<anchorChainlength>` record.
11. **Below-floor membership.** R21 floor membership must be backed by a
    verified floor baseline and canonical transitions above `F`; a missing or
    inconsistent `snapfloor/floor`/`floor_<C>`/membership index defers, and a
    node must advance the floor before serving a root if its floor is older
    than `C.cl - W_confirmed`. This is the main remaining correctness risk for
    long-lived snapshot nodes.
12. **Wire/proof volume.** The manifest/proof/QC control frames have their own
    8 MiB caps (R26/A.11); proof pages can dominate full-import wire bytes, so
    full-module import verifies by rebuilding the module SMT root and reserves
    proof pages for light queries; Phase 3c records both separately.
13. **L0 scope and shared codec release boundary.** Applying any of this to L0 changes production settlement
    consensus/storage and requires explicit confirmation and a fresh L0
    genesis; L1 ORDER is the safer first proving ground. Because
    `bigt-ai-core` and `NetworkParameters` are shared, R12 requires either a
    pre-v6 pinned L0 image/core artifact or a separately approved coordinated
    L0 fresh-genesis cut; the shared parameter change includes both
    `snapshotRuleVersion` and the genesis-pinned `moduleSetAuthorityPubkey`
    (which changes the L0 `parametersDigest`/handshake); no mixed v5/v6 L0 mesh
    and no silent L0 rebuild from the v6 tree.

Open decisions to close in Phase 0 (kept explicit, not silently "resolved"):

- state-at-C mechanism (incremental authenticated tree vs checkpoint copy);
- root algorithm, proof/chunk implementation and performance budget sign-off;
- minimal vs full module carry and per-chain module selection;
- anchor source/rotation operational procedure and freshness override (may
  not exceed `WITHDRAWAL_DELAY_SLOTS`);
- future `AnchorChain` protocol for `C > A` (out of Phase 3c scope; separately
  specified and approved);
- R20 header/txreward/permanent-table size baseline and 25% target ratification;
- R21 floor-advancement operational procedure (when a running node must
  commit a new floor and how membership proofs are retained/rebuilt); the
  **cadence and retention** are fixed by R28 (`SNAPSHOT_INTERVAL_EPOCHS = 128`
  epochs = 1,024 chainlengths, `SNAPSHOT_KEEP = 8`, §5.3.1) — what remains
  open is the mechanics of the commit itself (scheduling, roll-out, metrics,
  and how a node that missed several snapshots recovers);
- R26 snapshot wire/proof paging limits and serving rate policy;
- retention/Kafka/archive policy and archive-preflight evidence format;
- L0 release-boundary choice (pre-v6 pinned L0 image/core artifact vs
  separately approved coordinated L0 fresh genesis) and whether L0 is approved
  after the ORDER L1 proving ground.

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
      metadata, never from a pruned body; `blocks.slot` canonical non-BEACON
      `-1` and legacy BEACON `-1` defer rules and legacy `posvalidators`
      exclusion/canonical `_chain` membership apply (R4/R27); missing retained
      slot or `snapfloor/floor` metadata defers (R4, R5). A pruned-body
      selector test exists.
- [ ] The snapshot root is reproducible by at least two independent nodes
      (and by a full replay on a test store) at different cleanup stages;
      manifests/chunks match; no tampered/missing rows; R15 window predicates
      are identical in the root and cleanup paths; R19 table/service domain
      tags and the A.8 namespace map are present and collision-tested; R22/A.13
      `stateCoverageDigest`/`schemaVersion` golden vectors match and every
      golden fixture entry is field-checked against its A.2/A.8 source row
      (fixture A 432 bytes / `2f78330d...1045`; fixture B 645 bytes /
      `4dd0cc72...a0ddc`; Mixed/per-prefix fixture C 1260 bytes /
      `997ab9a5...4a3c`; every A.8 service prefix has a kind-4 entry with a
      concrete class/window); R20 header/txreward window + `hdrchain_anchor`,
      durable `snapfloor/hdranchain_<n>` records, and the Phase 0.5 baseline
      ratify the size target.
- [ ] Every consensus reader (`AncestryFold`, finality/justification,
      election, leak, fork-choice) is snapshot-floor-aware and tested on a
      pruned store before any pruning job is enabled and terminates at a
      verified `floor_<C>` terminator (R17; no pre-floor bodies or pre-window
      `brfact` rows); the 200k confirmed-list cap and `cleanUpDo`
      finality/R15 bound are fixed (R1); R21 below-floor membership is backed
      by a verified `snapfloor/floor` + compact leaf-only O(N)
      `FloorMembershipImage` membership index (linear size formula/caps and
      1M-leaf scale benchmark) and the floor-advancement marker protocol is
      enforced; R23/A.9 lookback entries rebuild the `casper` caches
      deterministically; the 4687-hop floor-distance boundary test passes.
- [ ] Retention is >= max(attestation lookback, finality lag, bootstrap
      finality lag, leak windows, activation/churn, withdrawal/challenge
      window) plus margin; archive nodes and Kafka retention policy are
      agreed (R9).
- [ ] DB backup/export exists; pruning is batched, crash-safe and resumable;
      the floor ordering rule in R7 holds; rollback of the floor is impossible
      after commit, so the manifest/QC is retained.
- [ ] P2P advertises the real persisted pruned floor (dynamic, not static
      `p2p.prunedBelow=0`)/snapshot capability; peers never ask for a range
      below the floor; A.11/R26 snapshot wire frames and caps (normal leaf
      chunk <= 1 MiB, single oversize leaf <= `MAX_CANONICAL_LEAF_BYTES = 24
      MiB`, `snapchnk` <= 24 MiB + 4 KiB, proof pages <= 8 MiB or single-leaf <=
      24 MiB + 16 KiB, QC <= 8 MiB, `snapbod` <= 1,118,208 with the signed
      `ModuleSelectionManifest`; pagination; malformed rejection) are
      implemented and `NODE_SNAPSHOT` is advertised only while serving; a
      fresh node obtains and verifies the genesis-bundle or `snapbod`
      module-selection manifest; `snapvote` carries the exact canonical
      `SnapshotVote`; R25 snapshot-vote guard is durable and fail-closed;
      Kafka cannot replay pre-floor blocks into a pruned module store (R9).
- [ ] Preflight policy (R10) is implemented: archive report verified or
      explicit operator downgrade recorded with warning/metric.
- [ ] Snapshot import uses the R24/A.10 two-phase `snapfloor/journal` protocol
      with crash tests at each stage; no partial cross-store swap is readable;
      missing/corrupt/cleared `snapfloor/floor` or `floor_<C>` defers/pruned.
- [ ] B23 header/`txreward` deletion requires the durable
      `snapfloor/hdranchain_<max(0,C.cl-W_confirmed)-1>` `HeaderChainAnchor`
      committed before the delete transaction; a crash after root computation
      and before floor/anchor write recovers the digest; missing/mismatched
      anchor refuses deletion and defers restoration.
- [ ] L0 release boundary (R12) is decided and recorded: L0 production is
      pinned to a pre-v6 image/core artifact or a separately approved L0
      fresh-genesis cut is scheduled; the release manifest pins the L0 image
      digest/commit, its `parametersDigest` (which now includes both
      `snapshotRuleVersion` and the genesis-pinned `moduleSetAuthorityPubkey`)
      and the authority key itself (2592-byte ML-DSA-87, supplied at genesis,
      private key out of band); no mixed v5/v6 L0 mesh and no L0 production
      deploy from agent work (`AGENTS.md`).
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
| State-root non-determinism/implementation bug | High | Medium | Canonical codecs + R19 domain tags/A.8 namespace map + golden vectors/collision tests; R22/A.13 coverage digest/schemaVersion golden vectors; R15 deterministic root windows independent of cleanup progress; wall-clock columns excluded (`evm_receipt.inserttime`, `orderresult.inserttime`); retained `blocks.slot` with R27 canonical values; independent replay verifier; staged rollout |
| Root/snapshot grows O(chain length) from headers/txreward or permanent tables | High | High if not bounded | R20 windows `blocks`/`txreward` with `hdrchain_anchor`; permanently-carried `userdata`/`evm_receipt`/`security_snapshot`/`anchor`/`stake_bond_burns` measured in Phase 0.5 baseline and 25% target re-ratified; no silent "late" state assumption; snapshot-size evidence |
| Below-floor R18 membership undefined or node-dependent | High | High on long-lived snapshot nodes | R21 verified floor baseline + canonical above-floor transitions; `snapfloor/floor` authoritative and cross-checked with `floor_<C>`; missing/mismatched floor/index defers; floor-advancement rule (`F.cl` within `C.cl - W_confirmed`); below-floor token/UTXO/stake/sibling tests |
| Snapshot wire/QC/proof frame exceeds message caps or is underspecified | Medium | Medium | R26/A.11 message catalogue, caps (QC 8 MiB, manifest/proof 8 MiB, body 1 MiB, leaf chunk 1 MiB) below 32 MiB P2P default; manifest pagination/inclusion proofs; full-import root rebuild vs light-query proof pages; oversize/truncated/duplicate/wrong-index negative tests |
| L0 production breaks on shared `bigt-ai-core` v6 codec / `NetworkParameters` | High | Medium | R12 L0 release boundary: the shared parameter group change (v6 codec, `snapshotRuleVersion`, genesis-pinned `moduleSetAuthorityPubkey`) changes the L0 `parametersDigest`/handshake; pin L0 production to pre-v6 image/core artifact or approved coordinated L0 fresh-genesis cut; no mixed v5/v6 L0 mesh; `AGENTS.md` approval; release-manifest image digest/commit, parameter digest and authority key; L0 deploy is operator-only |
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

- restored validator whose snapshot carried no `duty`/`attestation_guard_*`
  rows (always) reconstructs its own chain-visible duty history or fails
  closed when history is incomplete; a per-validator out-of-band guard import
  for the local key only succeeds; a snapshot from validator A never supplies
  validator B's guard; two stores with different `duty` rows compute the same
  root;
- RANDAO `fseed`/`fsep` canonical singletons are computed from `C`'s
  ancestry (latest finalized checkpoint on `ancestry(C)`, zero/`0` when none),
  materialized on import and match full replay; `randao` `withheld_*` is
  Derived from included boundary attestations and excluded from the root/import
  (mutating or deleting a local `withheld_*` row leaves the root unchanged);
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
  `spendpendingtxhash`, mutable local validation flags `blocks.confirmed`,
  `blocks.solid`, `outputs.confirmed`, `txreward.confirmed` and the
  `confirmed` boolean on orders/tokens/contracts/orderresult/ordercancel/
  anchor, wall-clock `inserttime`/`inserted`/`createdtime`, surrogate `id`
  columns, md5 helpers) are absent from the root;
- R18 state-at-C test matrix: with a tip ahead of `C`, insert (a) connected
  unconfirmed blocks/rows, (b) orphan/side-branch blocks with `chainlength =
  -1`/negative, (c) `outputs`/`orders`/`tokens`/contract rows created above
  `C.cl`, and (d) an unconfirmed spender above `C` that flips raw `spent`/
  `spenderblockhash`; toggling `blocks.confirmed`, `blocks.solid` and
  `outputs.confirmed` in every combination must leave the root at `C`
  unchanged, and leaf bytes must not contain any mutable flag; two stores at
  different tip/confirmation stages and different cleanup progress compute
  the same `stateRoot` for `C`; `matching` without a planned owner link is
  excluded and with an owner link on `ancestry(C)` included; a missing header
  needed by an expected row defers;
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
- the R18+R15 root filter is identical across nodes at different cleanup
  stages and on a fresh snapshot import; deleted rows below `windowStart(C)`
  do not change the root; no Include row is pruned by wall clock; node-local
  cache cleanup (casper/attestation/pos sightings/duty) never changes the
  root;
- two-node/different-finality-stage/gossip-state root equality: two nodes at
  different local finality stages, restart histories and gossip receipt
  states, with different `casper` `vote_`/`src_`/`tgt_`/`beacon_`/
  `evotes_`/`eq_`/`ckpt_`/`ceq_`/`jstate_`, `attestation` `att_`, `duty`,
  `pos` `slotsight_`, `attestation_votes`, `social_groups`/`social_group_members`
  (the derived projection) and `subtangle_permission` rows, compute identical `stateRoot`,
  `snapshotBodyHash`, `snapshotId` and `snapshotCommitment` at `C`;
  mutating any of those node-local rows leaves the root unchanged;
- snapshot import resets node-local caches and never imports them; the
  snapshot carries no `casper`, `attestation`, `duty`, `pos` sightings,
  `attestation_votes` or subtangle rows; the social `social_group_ops` log is
  carried and its derived projection is rebuilt from it; derived `ckpt_`/`ceq_`/
  `jstate_` are rebuilt from canonical `lookback` entries and gossip caches
  start empty; `pos` bridge prefixes (`issuedlock_`/`issuedlockinfo_`/
  `bridgeburn_`) are carried and filtered by R18;
- seventh-pass classification/root matrix: `slash` rows recorded from a
  different gossip subset (including a stale/conflicting vote never included
  in a block), `valkey` rows written by side-branch STAKE blocks or lazy
  miss fallback, `stake_bonds` service `seeded_at_epoch`=`1`, `leak`
  `pending_<epoch>` at different local deferral stages, `withdraw` `cursor`
  and `randao` `withheld_*` (with one node missing a debug-swallowed write)
  all leave `stateRoot`/`snapshotBodyHash` unchanged; a fresh snapshot import
  carries none of them and recomputes `valkey` from on-ancestry
  `stake_deposits`; `consensusinvalid` rows (invalid block never on any
  ancestry) are never rooted or imported and are cleared/reset locally with
  deterministic revalidation still rejecting; deleting each node-local cache
  path (B20/B21/B22) leaves the root unchanged;
- every Include `pos_state` service/prefix has an A.7 row and passes its
  membership test: `withdraw/cursor` has no writer and is not rooted;
  `fee`/`fseed`/`fsep` canonical singleton leaves are present at C even when
  the local row is absent and equal across a fresh import and a full replay;
  `posslash`/`posexit` rows whose value chainlength does not map to an
  on-ancestry slash/exit block, `posslash_ev` rows for non-ancestry or
  superseded containers, `genseed`/`exitnonce` rows whose block hash is not
  on `ancestry(C)`, and `pos` bridge prefix rows whose value confirming block
  is off-ancestry are excluded; a key with no matching A.3/A.7 rule fails
  closed;
- branch-keyed `posslash`/`posexit` suffix keys pass their A.7 test:
  `<pubkeyHex>:<confirmingBeaconHash>` rows whose confirming beacon is on
  `ancestry(C)` with the confirmed slash/exit position and the on-ancestry
  generation are members of the root, while rows for a sibling/off-ancestry
  beacon, a non-matching position or another generation are excluded; the
  legacy `<pubkeyHex>` row is a member when the pubkey has no **on-ancestry**
  branch-keyed row, including the sibling-branch-row/legacy-only case (a
  sibling/off-ancestry branch row must not suppress a valid legacy row at C);
  current `slashChainlengthOnAncestry`/`ledgerHasPositionOnAncestry` set
  `sawBranchRecord` for any prefix row (`StakeService.java:4217,4236-4238,4271,4290-4292`)
  and must be canonicalized to the on-ancestry criterion, with the test
  asserting the canonicalized result; deleting branch rows via
  `clearBranchLedgersForBeacon`, `clearStakeConfirmationsForBeacon` or
  `clearBranchEffectFactsForBeacon` for an unconfirmed beacon never changes
  the root at finalized `C` (B10), and all three paths are refused at or
  below `C`;
- selector `checkpointSlot` comes from `blocks.slot`/floor metadata after the
  beacon body is blanked; missing slot/floor metadata defers and never
  commits `-1`;
- `TrustAnchor` validation recomputes `validatorSetRoot` from the pinned
  validator set (rejecting unsorted/duplicate/oversized sets), compares
  `checkpointSlot` and versions, and documents the operator-trusted-final
  assumption;
- Snapshot import seeds the `floor_<C>` `V|2` terminator record (R17/§5.2)
  and a node with no bodies or pre-window `brfact` rows below `C` terminates
  `walkFacts` and `finalityOnAncestry` at `C` instead of walking to genesis;
- `brfact` root filter includes only rows whose key block header chainlength
  `>= C.cl - W_confirmed`; pre-window rows are absent from the root and not
  imported by a snapshot;
- `SnapshotQC` canonical bitmap uses LSB-first bit `i` in byte `i/8`,
  padding bits rejected, signatures ordered by ascending validator index with
  the k-th signature mapped to the k-th set bit;
- `CasperService.pruneJustificationStatesBelow`,
  `SlotService.pruneLeakKeys` and `SlotService.pruneAttestationKeys` use their
  documented exceptions (`attestation`/`jstate_` Node-local; `delta_*`
  retained locally but root-filtered, `pending_*`/basis retention for local
  leak deferral); `pruneLeakKeys` never deletes `delta_*` or pending basis
  rows; `CasperService` `pending_<epoch>` writes/deletes (B21),
  `SlashingService` `slash` vote-history pruning (B20) and
  `BlockStoreService` `reject`/`consensusinvalid` cache retention (B22) are
  node-local and never change the root;
- `CasperService.pruneEpochVotes`, `pruneStaleEpochVotes` and
  `pruneEquivocationState` may prune `casper` cache rows at local floors; a
  node at each evaluation/finality stage computes the same root because all
  `casper` prefixes are Node-local and excluded (two-node root equality
  test);
- `SlotService.pruneLeakKeys` handles block-keyed `owner_<boundaryHash>` and
  deletes `leakburn_<blockHash>_<txHash>_<index>` rows by the `blocks`
  header chainlength boundary (not the `owner_` value epoch), retaining
  missing-header rows;
- the `floor_<C>` terminator has the exact `V|2` line format of R17/§5.2 and
  `AncestryCheckpointIndex.loadFloor` (not `load`) reads it; `walkFacts`,
  `AncestryFold.walk` and `finalityOnAncestry` stop at it with no pre-floor
  bodies and no pre-window `brfact` rows; a `positionBound` below
  `C.cl - W_confirmed` returns a deterministic pruned/deferred result;
- `brfact` is root-filtered by key block header chainlength
  (`>= C.cl - W_confirmed`), pre-window rows are not imported, and cleanup
  (B16) only deletes below the boundary once a fold/floor covers the range;
- `validatorSetRoot` (R16/Appendix A.5) golden vectors: `weight=1000`,
  `activationIndex=7` value bytes, empty-set root, single/two-entry SMT
  roots; negative tests for duplicate/unsorted/oversized sets, wrong
  `activationIndex`, non-canonical weight, and substituting
  `BridgeValidatorSetCommitment`; a snapshot validator absent from the pinned
  anchor set is refused;
- selector epoch-start never calls `SlotService.isEpochStartBeacon`: a
  blanked-body beacon with retained `blocks.slot` selects the same `C`; a
  missing retained slot or a `PubkeyLookupException` from a missing
  `ValidatorPubkeyIndex` defers instead of returning `NONE` (the exception is
  propagated as `TransientCheckException`, not converted to `NONE`/Invalid);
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
- R19 domain/namespace/collision tests: every table/service/prefix/synthetic
  entry appears once in A.8 with a namespace/module/domain tag and an apex
  consistency check reports 0 unclassified, 0 duplicate and 0 namespace-less
  rows; same-width keys (`blocks.hash` vs `txreward.blockhash` vs
  `tokens.blockhash` vs `anchor.blockHash` vs `contractevent.blockhash`) with
  the same raw bytes produce distinct `keyHash`/leafHash; a missing/unknown
  namespace or domain tag fails closed; two independent stores compute the
  same root and `stateCoverageDigest`.
- R20 header policy tests: `blocks` headers and `txreward` rows outside
  `chainlength >= C.cl - W_confirmed` are absent from the root and snapshot;
  `hdrchain_anchor` is a single canonical `lookback` leaf at
  `anchorChainlength = max(0, C.cl - W_confirmed) - 1` with the exact
  `headerChainDigest` recurrence; full-node incremental digest equals a
  snapshot-imported digest; missing/mismatched digest defers; Phase 0.5
  baseline separately records `blocks`/`txreward`/`userdata`/`evm_receipt`/
  `security_snapshot`/`anchor`/`stake_bond_burns` bytes and ratifies the 25%
  target.
- R21 below-floor membership tests: import a verified snapshot at `C0`,
  advance to `C1` and verify below-`C0` tokens, UTXOs and `stake_deposits`
  (and their canonical `spent`/lifecycle fields) follow the floor baseline
  plus `(C0, C1]` transitions; a tampered/extra below-floor row, a
  sibling/off-ancestry row, and a missing/corrupt floor membership index are
  excluded/defer as specified; a node with `F.cl` older than
  `C.cl - W_confirmed` defers/advances; a full node with a verified local floor
  computes the same root as a snapshot-import node; the floor-distance boundary
  is tested at `F.cl = C.cl - W_confirmed` (permitted): a row owned at
  `F.cl + 1` (4687 hops) is proven by the R18 walk (not limited to the
  4096-step per-segment `MAX_ANCESTRY_WALK`), a row owned at `F.cl` uses floor
  membership, a row owned below `F.cl` is excluded/floor-member per R21, a
  floor at `C.cl - W_confirmed - 1` defers/requires floor advance, and a
  missing header inside `(F.cl, C.cl]` defers. `AncestryFold.MAX_ANCESTRY_WALK`
  is asserted to be per-segment (`MAX_ANCESTRY_SEGMENTS = 1024`, total
  4,194,304 at `AncestryFold.java:439`) rather than the R21 bound.
- R22/A.13 coverage tests: the canonical coverage manifest byte layout has a
  golden digest vector, includes every table/service/prefix/synthetic entry
  with class, namespace, module, domain tag, window policy, key/value
  encoding and at-C predicate, emits a kind-4 `<service>/<prefix>` entry for
  every A.8 service prefix with a concrete non-Mixed class and non-mixed
  window policy (fixture C: `pos` service + 5 prefixes = 1260 bytes /
  `997ab9a5...4a3c`), and includes `schemaVersion`, `coreSchemaVersion`,
  `settingsVersionCode`, `moduleSetVersion` and module versions; `schemaVersion = (1 << 16) | moduleSetVersion`; `settings.version
  == "08"`/coreSchemaVersion 1 and additive probes are required; an unknown
  settings string, core/module version or extra/missing manifest entry fails
  closed; two independent manifests produce the same digest.
- R23 lookback golden tests: `lookback:ckpt`, `lookback:just`, `lookback:eq`,
  `lookback:finality` and `lookback:hdrchain` entries have fixed key/value
  encodings (A.9) and golden vectors; each is derived solely from
  `ancestry(C)` within its R15 window; two nodes with different node-local
  `casper` caches/vote states compute the same lookback root; unknown
  `lookback:<kind>` fails closed; import rebuilds `ckpt_`/`ceq_`/`jstate_`
  deterministically from these entries.
- R24 floor metadata/import-journal tests: `snapfloor/floor` round-trips the
  exact A.10 `SnapshotFloor` encoding; selector/floor-membership read path uses
  it; a floor with null finality expectations, negative checkpoint fields or
  inconsistent checkpoint epoch/chainlength is refused; a COMMITTED recovery
  with mismatched finality expectations is refused rather than accepted;
  missing, corrupt, cleared or mismatched `snapfloor/floor` vs
  `floor_<C>` defers; cleanup never clears `snapfloor/floor`; a failed or
  discarded pre-`COMMITTED` import discards staging only and leaves an existing
  `snapfloor/floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>`/`floor_<C>`
  untouched and authoritative (only operator full-DB reset clears them);
  replacement only by a strictly higher verified floor, which atomically
  removes the old `floor_<old>` terminator; a lower-floor or conflicting
  completion/import is refused before staging/completion, an identical
  checkpoint floor is an idempotent rewrite, and a strictly higher floor is
  accepted; per-store re-staging of the same `(snapshotId, storeName)` replaces
  the prior staged rows (superset then smaller re-stage leaves no stale key)
  and staging for a different snapshot id is isolated; `snapfloor/journal` crashes before
  `PREPARED`, during staging, after `PREPARED`, after `COMMITTED` before any
  store swap, between store swaps, after all stores applied before the
  completion transaction, and at the completion transaction each either leave
  live untouched (pre-`COMMITTED`) or recover idempotently through the atomic
  completion transaction (post-`COMMITTED`) with no partial cross-store swap
  readable;
  import at `S` then local floor advance (`floorSource=0`) updates every
  store's `snapshot_apply_state` marker to `(ZERO_HASH, target checkpoint
  hash/chainlength)` and crashes before and after the core floor commit
  recover with no stale imported marker and no fatal marker defer;
  journal lifecycle tests: the completion transaction clears `snapfloor/journal` (or writes a transient `ACTIVE` marker) and a node serves normally; an `ACTIVE` journal whose fields equal `floor` is cleared by recovery before serving while a mismatched `ACTIVE` journal defers; after an import completes, a local floor advance succeeds and leaves no `ACTIVE`/`PREPARED`/`COMMITTED` journal stale against the new floor; a local floor advance while a `PREPARED`/`COMMITTED` journal exists refuses/defers; a crash mid-staging of a new attempt while (a) an older transient `ACTIVE` marker or (b) a completed attempt's leftover `snapshot_staging` rows exist is recovered by clearing the matching marker and deleting **all** staging rows in every store (no journal `snapshotId` needed, no orphan staging row survives); `snapfloor/hdranchain_<anchorChainlength>` records the exact A.10
  `HeaderChainAnchor` for every floor/prune boundary, a missing/mismatched
  record refuses B23 deletion and defers restoration, and a crash after root
  computation/before floor write leaves the durable anchor recoverable;
  `H|` derivation tests: `floor_<C>` `H|` `highestFinalizedEpoch` equals
  `lookback:finality.highestFinalizedEpoch`, is never `checkpointEpoch`, and
  is `<= checkpointEpoch - 1` (canonical checkpoint + `finalityOnAncestry` cap
  check); the finality flag equals `1` only when `SnapshotFloor.flags` bit 0
  is set and equals `lookback:finality.finalityComplete`; a floor with bit 0
  clear defers, a missing/unreadable `lookback:finality` leaf or one that
  disagrees (`highestFinalizedEpoch` or `finalityComplete`) defers, and a
  mismatched `H|` line defers/pruned.
- R25 snapshot-vote guard tests: `duty/snapshot_vote_<sha256(pubkey)>_<epoch>` stores
  the A.12 record; restart preserves it and refuses a second/conflicting
  checkpoint digest; same digest is idempotent; unreadable guard fails closed
  (no signature); snapshot import resets the guard and refuses signing for
  checkpoints at/below the floor and for un-acknowledged other checkpoints
  until an explicit per-validator out-of-band import/ack; proposal/attestation
  duties are unaffected.
- R26 wire/control tests: worst-case `SnapshotQC` 4,738,294 bytes fits
  `snapshot.maxQcBytes = 8 MiB`; a leaf chunk <= 1 MiB, single oversize leaf
  chunk (value between 1 MiB and 24 MiB, e.g. a 20 MiB `userdata.data` /
  `evm_receipt.receipt` leaf) <= `MAX_CANONICAL_LEAF_BYTES = 24 MiB` in its
  own `leafCount=1` chunk with `snapchnk` cap 24 MiB + 4 KiB, and
  manifest/proof pages <= 8 MiB / body <= 1 MiB + manifest <= 64 KiB + 4 KiB
  pass; a canonical leaf record >24 MiB fails snapshot export closed (no
  truncated artifact); `snapprf` packs whole leaves up to the 8 MiB page cap
  and returns fewer than requested, a first leaf >8 MiB returns exactly one
  leaf <= 24 MiB + 16 KiB, and a page that cannot fit its first leaf rejects
  rather than truncates; over-cap, truncated, extra, duplicate-conflicting,
  wrong-version, wrong-snapshotId, wrong-module or out-of-range chunk-index
  frames reject with no writes; manifest entries verify against
  `chunkManifestRoot`; full-module import rebuilds the SMT root and compares to
  `modules[module].root`; a light query verifies `snapprf` pages; resume after
  a dropped chunk requests only missing indices; duplicate chunks with equal
  hash are idempotent and conflicting ones reject; `snapbod` carries and
  verifies the signed `ModuleSelectionManifest` for a fresh node and rejects
  a forged/absent/body-mismatched manifest; `snapvote` payload is exactly the
  canonical `SnapshotVote` (full 2592-byte pubkey + `checkpointChainlength`
  + signature, <= 8192 bytes) and mismatched checkpoint/module/body fields
  reject with no writes.
- R27 `blocks.slot`/legacy `posvalidators` tests: a BEACON block has signed
  `slot >= 0`; a non-BEACON block has canonical `slot = -1` (no body scan);
  a migrated/legacy BEACON row with `slot = -1` defers root/selector; migration
  default and retained-body backfill behavior tested; only
  `validators_<epoch>_<boundaryBeacon>_chain` rows whose boundary beacon is on
  `ancestry(C)` and in the R15 window are rooted; shared `validators_<epoch>`,
  legacy `validators_<epoch>_<boundaryBeacon>` and sibling-branch boundary
  rows are excluded; a missing canonical `_chain` row for an in-window epoch
  with a canonical boundary defers.
- R12 L0 release-boundary evidence: Phase 2/3c records the L0 image/commit and
  core artifact pin (or approved coordinated L0 fresh-genesis decision), the
  L0 parameter digest and the genesis-pinned `moduleSetAuthorityPubkey`, with
  no mixed v5/v6 L0 mesh and no L0 production deploy from agent work
  (`AGENTS.md`); a test verifies the shared parameter group change (v6 codec +
  `snapshotRuleVersion` + `moduleSetAuthorityPubkey`) changes the parameter/P2P
  handshake digest and that a genesis bundle without the authority key or the
  signed `ModuleSelectionManifest` is rejected.

- seventh-review A.8/A.4 window-policy consistency: a generated assertion
  compares every A.8 `Window policy` label with the A.4 derivation; `outputs`
  and `orders` are `partial-window` (unspent always rooted, spent rooted only
  when `spender.cl >= C.cl - W_confirmed`), `spend_index`, `posvalidators`,
  `slotmap`, `blocks`, `txreward` and `brfact` are `R15-windowed`, no A.8
  `full-state` row appears in the A.4 window table, and an unknown label or
  mismatch fails closed; the coverage manifest windowPolicy codes match
  (`partial-window` = 5).
- floor-membership index and floor-source tests: `snapfloor/membership`
  (`FloorMembership`) and `snapfloor/mtree_<module>` (`FloorMembershipImage`,
  compact leaf-only O(N) image: no stored depth-256 internal-node image)
  round-trip their exact A.10 encodings; `keySetDigest`/`leafCount`/
  `imageBytes`/`moduleRoot` match `floor.stateRoot` and module roots; every
  leaf's recomputed `keyMaterial`/`keyHash` is sorted ascending and unique and
  the recomputed SMT root equals the module root; a below-floor row whose
  `keyHash` is present in the verified sorted leaf set is a member (binary
  search) and an absent keyHash at/below `F.cl` is excluded; a corrupt/missing/
  mismatch `membership`/`mtree_<module>` or over-cap image defers; negative
  tests cover every A.10 validation mismatch: each `FloorMembership` header
  field against `floor`, missing/extra module in the module set, per-module
  `moduleRoot`/`leafCount`/`imageBytes`/`keySetDigest`, `FloorMembershipImage`
  header fields, unsorted/duplicate `keyHash`, a wrong/unknown namespace or
  domain tag, an extra `snapfloor/mtree_<module>` key for a module not in the
  floor, and a wrong `SnapshotFloor.stateRoot` reconstruction (module roots are
  never compared directly with `floor.stateRoot`); a 1M-leaf
  scale test asserts image size equals the A.10 linear formula
  (`42 + sum(36 + keyMaterialLen_i)` bytes) and contains no internal-node
  entries, with startup/proof benchmarks recorded in Phase 0.5/3b; `floorSource=0`
  (local floor) requires `snapshotId=snapshotCommitment=ZERO_HASH` and zero
  `chunkManifestRoot`/`chunkCount` (non-zero fails), `floorSource=1` requires
  non-zero values matching the imported body; the `floor_<C>` `D|` line
  carries `stateRoot|snapshotId|snapshotCommitment|coverageDigest` and a
  `snapshotCommitment`/`snapshotId` mismatch between floor and `floor_<C>`
  defers (both ZERO_HASH for a local floor).
- A.11 wire request/response tests: every command's REQUEST form, `frameKind`,
  `requestId` echo and `snapshotId` binding is tested; wrong frameKind,
  mismatched `requestId`/`snapshotId`, unknown module/index or over-cap request
  rejects with `snaprej` code 4/10 and no writes; `snapoff` puts
  `snapshotId = SHA256("BIGT-FSS-ID-V1" || snapshotBodyHash)` in the common
  header (the request header id is ZERO), the client recomputes/validates it,
  rejects a mismatch with code 2 and uses the validated id in the follow-up
  `snapbod` request; `snapprf` responses carry
  `keyMaterial` + `valueBytes` and the proof recomputes `keyHash`/`leafHash`
  against `modules[module].root`; `snapabs` requests carry the full
  domain-tagged `keyMaterial` and the response echoes it, with a boundary test
  accepting a `keyMaterialLen` of exactly `MAX_KEY_MATERIAL_BYTES = 64 KiB`
  (request <= `snapshot.maxAbsRequestBytes = 69,632`) and rejecting a larger
  length with code 3/4 and no writes; `snapvote` payload is
  the exact canonical `SnapshotVote` of §4.1 (commitment, checkpoint hash,
  `checkpointChainlength`, epoch, full 2592-byte `validatorPubkey`, 4627-byte
  signature), the digest is recomputed from the commitment, the full
  `validatorPubkey` is looked up in the pinned anchor set (signer identity =
  SHA-256 of the pubkey) and all checkpoint fields are reconstructed/validated
  against the verified body/anchor, accepts a duplicate identically,
  rejects an unknown signer/wrong digest/conflicting commitment/field
  mismatch with code 9/8/7 and logs equivocation, and QC assembly uses only
  verified votes for one digest in R14 order; vote frame cap 8192 bytes.
- staging-table and recovery tests: `snapshot_staging` rows round-trip
  `(snapshot_id, store_name, domain, row_ordinal, leaf_key, leaf_value,
  row_hash)` and `stagedHash` matches the exact row serialization;
  `snapshot_apply_state` is written in the same transaction as
  `swapStaged`; a crash before any durable `PREPARED` journal (including
  mid-staging) with orphan `snapshot_staging.snapshot_id` rows is recovered by
  enumerating distinct `snapshot_id` values and deleting all staging rows in
  every store (whether or not an older transient `ACTIVE` marker exists), then
  reconciling markers to current `snapfloor/floor` when no `PREPARED`/
  `COMMITTED` journal exists (idempotent rewrite, no stale-marker fatal defer);
  crashes after `PREPARED`, after `COMMITTED`, mid-swap, between stores and at
  the atomic completion transaction follow the A.10 matrix; staging rows for the
  applied snapshot are deleted only after the completion transaction; neither table is in
  root/import and cleanup never deletes them; import-then-local-floor-advance
  crash/restart tests (before and after core floor commit) leave no stale
  imported marker and serve the local floor.
- A.13 manifest/fixture and module-selection tests: a generated consistency
  check compares every golden fixture entry field-by-field with its A.2/A.8
  source row (`blocks` class/namespace/module/domain/windowPolicy `1`/key
  `A.1 + A.4`/value `A.1`/at-C `A.6/A.4/R27`, A.2 columns
  `["height","prevblockhash","prevbranchblockhash","blocktype",
  "chainlength","confirmingbeacon","slot"]` included,
  `["block","chainlengthlastupdate","confirmed","solid","inserttime"]`
  excluded; `lookback:hdrchain` A.9/A.8; `matching` ROW_HASH included list and
  `["id"]` excluded; `table:pos_state` keyColumns `["service","key"]`,
  included `["value"]`, excluded `["id","service_key_md5"]`; `fee` service;
  every table DDL column appears exactly once among key/included/excluded),
  fixture A (432 bytes, digest
  `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`),
  fixture B (645 bytes, digest
  `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`) and
  Mixed/per-prefix fixture C (1260 bytes, digest
  `997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`), with a
  generated check that every A.8 service prefix has exactly one kind-4
  `<service>/<prefix>` entry (concrete non-Mixed class, non-mixed window) and
  a negative test that reclassifying `pos/slotsight_` as Include/windowPolicy 0
  or `leak/pending_` as Include/windowPolicy 1 changes the manifest bytes/
  digest and is rejected;
  `keyColumns` for ROW_HASH tables equals the included columns list, for
  services is `["key"]`, and for container `table:pos_state` is
  `["service","key"]`; the fixture C `pos` service entry's `prefixes` list
  equals the sorted A.8 `pos` prefixes and the sorted suffix list of its five
  kind-4 children (and every other kind-2 service's `prefixes` equals its A.8
  cell or is empty for `none`); `table:pos_state` uses the concrete domain tag
  `pos_state` (no placeholder); the signed `ModuleSelectionManifest` verifies
  with the genesis-pinned authority key, requires chain/era/genesis/parameters
  match, is mandatory in the genesis bundle and accepted from authenticated
  `snapbod` for a fresh node with no local `settings/moduleSelection`, persists
  in Node-local `settings/moduleSelection`, derives `moduleSetVersion`/
  `MODULE_SCHEMA_SET_VERSION` and `schemaVersion`, and rejects a
  forged/missing/body-module-mismatched manifest, a non-monotonic version
  change, an unknown extra module or a module-version mismatch.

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
| 3: `snapshotId`/`prevCheckpoint` not canonical because `snapshotId` hashed QC | resolved (artifact), revised by fourth pass | R13, §4.1, §16.3 | `snapshotId = H("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)`, QC excluded; `prevCheckpoint` was removed from the signed body in the fourth pass (finding 3) because it was not deterministic; signer-subset test added |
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
| 4: state-at-C requirements conflict with cleanup and manifest include window | resolved (artifact), revised by sixth pass | R7, R11, R15, R18, §4.0, §4.2, §4.3, §4.4, Appendix A.4/A.6, Appendix B, §8 | R15 defines deterministic C-derived root windows (`W_confirmed`, `W_epoch`, `W_slot`) and the windowed Include set; R18 adds the committed-ancestry/upper-bound predicate and mutable-flag exclusion (sixth pass); root computation filters rows regardless of cleanup progress; cleanup uses the same R18+R15 predicate for Include rows; snapshot carries only filtered rows. Appendix A.4/A.6 + `coverage-manifest.md` |
| 5: anchor validity not verifiable as specified; missing slot/versions, no validator-set-root recompute | resolved (artifact) | R3, §5.1, §13.1, §15, §16.3 | Explicit operator-trusted-as-finalized trust model; anchor bundle gains `schemaVersion`/`ruleVersion`; equality includes `checkpointSlot` and all identity/version fields; `validatorSetRoot` recomputed from pinned sorted set; unsorted/duplicate/oversized rejected; negative tests |
| 6: `cleanUpDo` factual correction wrong (confirmed tip vs wall time) | resolved (artifact) | §3.2, §12, Appendix B B1/B2, `cleanup-inventory.md` | Restored accurate wording: `cleanUp` passes `getMaxConfirmedReward` (confirmed tip); `prunedClosedOrders` uses confirmed tip block time (not wall-clock), `prunedHistoryUTXO` uses confirmed tip `lastMiningRewardBlock - 500`; both must be rebound to finalized `C` per R15 |
| 7: snapshot-synced node cannot rebuild `ancckpt`; walk does not terminate | resolved (artifact), revised by fifth pass | R6, R17, §4.4, §5.2, §5.1 step 4, §8 Phase 1/3b/3c, Appendix A.3, §16.3 | Snapshot import seeds the deterministic `floor_<C>` `V\|2` terminator record (R17) at `C` derived from signed lookback state; `walkFacts`/`AncestryFold.walk`/`finalityOnAncestry` accept it; tests require termination without pre-floor bodies or pre-window `brfact` rows. `ancckpt` stays Derived |
| 8: cleanup inventory omits `pruneJustificationStatesBelow` and `pruneLeakKeys` | resolved (artifact), revised by sixth pass | Appendix B B14/B15, B7/B7a, `cleanup-inventory.md` | Added `pruneJustificationStatesBelow` (`CasperService.java:5639-5665`, called `:5404`) and `pruneLeakKeys` (`SlotService.java:2436`, explicit `delta_*`/pending-basis retention exceptions) with bounds, exceptions and transaction notes; `attestation`/`jstate_` are Node-local exceptions per the sixth pass (B7a/B14) |
| 9: `plan/consensus-era-rebase.md` still promises `A -> C` verification | resolved (artifact) | `plan/consensus-era-rebase.md` entry criterion 1, §6/R8 | Updated to parent plan semantics: mandatory pinned anchor, `C == A` only, `C != A` (both `<` and `>`) refused; future `C > A` requires its own `AnchorChain` protocol; no `A -> C` chain promised |
| 10: snapshot QC bitmap/signature canonical ordering unspecified | resolved (artifact) | R14, §4.1 (canonical bitmap and signature order), §16.3 | Defined validator index order (raw pubkey sort), LSB-first bitmap bit mapping `i/8`, `i%8`, zero padding bits, signatures in ascending validator index mapping k-th signature to k-th set bit, and byte-identical re-encoding requirement |

### 16.6 Fifth review pass findings (2026-12-28)

Findings from the fifth review pass are dispositioned here. Evidence and code
citations are in `plan/verification/2026-12-27-plan-review/latest-review-findings.md`
and `README.md`; cleanup/manifest evidence in `cleanup-inventory.md` and
`coverage-manifest.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: casper-state pruning contradicted R15/A.4 and omitted active cleanup paths; block-keyed `owner_`/`leakburn_` incomplete | resolved (artifact), revised by sixth pass | R7, R15, R18, Appendix A.3/A.4, Appendix B B7/B8/B8a/B8b/B8c/B15/B18/B19, §16.3 | Persisted `casper` rows are now **Node-local** (sixth pass finding 1) and excluded from the root; their cleanup uses local floors only and must retain lookback. Active prune paths `pruneEpochVotes` (`CasperService.java:2279-2287`, called `:7652`) and `pruneStaleEpochVotes` (`:2297-2309`, called `:7441`, floor `epoch-9`) remain documented; B15 parses block-keyed `owner_`/`leakburn_` by key block header chainlength and adds the missing `leakburn_` deletion. Tests updated to two-node root equality |
| 2: selector still called body-parsing `isEpochStartBeacon` and returned non-boundary instead of deferring | resolved (artifact) | R4, R5, §4.1 selector pseudocode/rules, §16.3 | Selector epoch-start now uses retained `blocks.slot` (or already-validated `SlotData.getSlot()`) and `slot % slotsPerEpoch == 0`; `isEpochStartBeacon` is explicitly forbidden because it catches `PubkeyLookupException` (`SlotDataCodec.java:429-438`) and blanked bodies as `false`; missing slot/body/pubkey state is `TransientCheckException`. Pruned-body and missing-pubkey-index tests added |
| 3: `validatorSetRoot` recomputation required without a canonical encoding; Appendix A had no validator-module leaf | resolved (artifact) | R3, R16, §4.1, §5.1, Appendix A.5, §16.3 | Added R16/Appendix A.5 exact SMT leaf encoding (namespace `validator`, `keyBytes = pubkey`, `valueBytes = u32(len(wb)) \|\| wb \|\| u64(activationIndex)`, empty root `SHA256("BIGT-SMT-EMPTY-V1")`), golden vector, negative tests, and explicit separation from `BridgeValidatorSetCommitment` |
| 4: `brfact` full-state Include contradicted the no-pre-floor-`brfact` terminator requirement; cumulative `Fold` terminator unspecified | resolved (artifact) | R6, R7, R15, R17, §4.4, §5.1 step 4, §5.2, Appendix A.3/A.4, Appendix B B16/B17, §16.3 | Reclassified `brfact` as windowed Include (key block header chainlength >= `C.cl - W_confirmed`; pre-window rows not imported; B16 cleanup); defined the `floor_<C>` `V\|2` terminator record (distinct from cumulative `Fold`), `loadFloor` reader path, consumption by `walkFacts`/`AncestryFold.walk`/`finalityOnAncestry`, and below-window `positionBound` pruned/deferred result. Tests updated |

### 16.7 Sixth review pass findings (2026-12-28)

Findings from the sixth review pass are dispositioned here. Evidence and code
citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/window evidence in `coverage-manifest.md` and
`cleanup-inventory.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: `casper` node-local vote caches (`vote_`/`src_`/`tgt_`/`beacon_`/`evotes_`, plus `eq_`/`ckpt_`/`ceq_`/`jstate_`) were full-state Include, so roots differ across finality/gossip/restart stages | resolved (artifact) | R6, R7, R15, §4, §4.4, §5.1 step 4, Appendix A.3/A.4, Appendix B B8/B8a/B8b/B8c/B14/B18/B19, §16.3 | Reclassified the entire `casper` service as **Node-local** and removed it from the root/window; `vote_`/`src_`/`tgt_`/`beacon_` are first-seen gossip (`CasperService.java:1993-2002`), `evotes_` is persisted from node-local maps with local finality floor (`:2252-2272`, reload `:238-254`), `eq_` is gossip evidence (`:2407-2445`), `ckpt_`/`ceq_`/`jstate_` are best-effort caches (`:752,7696,2481-2520,5580-5595`). Deterministic finality/justification/equivocation facts are canonical `lookback` module entries; import resets the cache and rebuilds derived prefixes. Two-node/different-finality-stage/gossip root equality test added to §16.3. `coverage-manifest.md` updated. |
| 2: `attestation`, `pos` `slotsight_`, and `duty` (`proposed_slot`/`attested`/`attestation_guard_*`) were Include though node/validator-local; snapshot from validator A cannot carry B's guard | resolved (artifact) | R6, R7, R15, §4, §4.3, §4.4, §5.1 step 4, §5.2, §5.4, Appendix A.2/A.3/A.4/A.6, Appendix B B7/B7a/B18/B19, §16.3 | `attestation` reclassified Node-local (gossip receive cache, `CasperService.java:2717-2722`, wall-clock prune `SlotService.java:2339-2355`); `pos` split: `slotsight_`/`usedslot_` Node-local (`StakeService.java:4935-4971`), chain-derived `issuedlock_`/`issuedlockinfo_`/`bridgeburn_` Include; `duty` Node-local validator guard (`ValidatorDutyService.java:215-227,293-297,604-686,1217-1232`) reset on import, rebuilt from committed history or per-validator out-of-band import, fail closed; snapshots never carry these rows. `attestation_votes`, `social_groups`/`social_group_members` and `subtangle_permission` also reclassified Node-local (gossip/optimistic/HTTP writes). §16.3 tests added. `coverage-manifest.md` updated. |
| 3: Full-state Include tables lacked a confirmed-ancestry/upper-bound filter and included mutable local columns (`blocks.confirmed`, `blocks.solid`, `outputs.confirmed`); unconfirmed/orphan/tip-ahead rows changed the root | resolved (artifact) | R11, R18, §4.0, §4.2, §4.3, §6 (Appendix A.1/A.2/A.4/A.6), Appendix B, §8 Phase 1, §16.3 | Added R18 and Appendix A.6: every Include table has an explicit owner/position predicate on `ancestry(C)` at `<= C.cl`, with canonical `spent`/`spenderblockhash`/`claimed`/`burn`/lifecycle values; mutable local flags removed from leaves and listed as excluded; unconfirmed/orphan/side-branch/above-`C.cl` rows excluded; planned additive `matching.blockhash`/`chainlength` (with `blocks.slot`) gives the one table lacking an owner link an R18 position. R15 window applies after R18. §16.3 adds the unconfirmed/side-branch/mutable-flag R18 test matrix and two-store parity. `coverage-manifest.md` updated. |

### 16.8 Seventh review pass findings (2026-12-28)

Findings from the seventh review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup evidence in `coverage-manifest.md` and
`cleanup-inventory.md`. The sixth-pass note that no stale Include
classifications remained was incorrect for the rows below; they are fixed
here.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: Include still contained node-local/derived `pos_state` rows whose presence depends on local events (`slash`, `valkey`, `randao` `withheld_*`, `stake_bonds` `seeded_at_epoch`, `leak` `pending_*`) | resolved (artifact) | R6, R7, R18, §4.3, Appendix A.3/A.4/A.7, Appendix B B20/B21/B22, §16.3, `coverage-manifest.md`, `cleanup-inventory.md` | `slash` reclassified **Node-local** (gossip vote history `SlashingService.java:47-48,259-290,305-358`, key `attv_...` has no on-ancestry owner, pruned by local chain epoch and `MAX_VOTE_HISTORY=4096`); `valkey` **Derived-recompute** from on-ancestry `stake_deposits` (lazy fallback/side-branch writes `ValidatorPubkeyStore.java:36-60`, `StakeService.java:695-715` ignored); `randao` **Mixed** (`fseed`/`fsep` Include canonical singletons, `withheld_*` Derived-recompute; `RandaoService.java:100-101,626-639` never read by consensus and swallows write failures); `stake_bonds` service **Node-local** (`seeded_at_epoch`=`1` local scan marker, `StakeService.java:2141-2193`); `leak` **Mixed** (`pending_*` Node-local deferral marker `CasperService.java:3785-3882,3995,6935`). A.7 defines canonical membership for every remaining Include service; seventh-pass root-equality/import tests added |
| 2: R18/A.6 predicate cannot be evaluated for Include `pos_state` keys with no block/beacon/epoch (`valkey`, `stake_bonds` marker, `randao` `fseed`/`fsep`, `fee`, `withdraw/cursor`) | resolved (artifact) | R18, Appendix A.6/A.7, §16.3, `coverage-manifest.md` | Added Appendix A.7 with one canonical position/membership row per Include service/prefix; `fee`, `randao` `fseed`/`fsep` defined as canonical singletons computed from `ancestry(C)` (always materialized; local values ignored; `fee` zero=`{0x00}`, `fseed` zero 32 bytes when no finality, `fsep` `0`); `withdraw/cursor` classified Node-local legacy (no main writer/caller, `StakeService.java:106,8793-8806`); `valkey`/`stake_bonds` service removed from Include; A.6 `pos_state` row now points to A.7 |
| 3: `consensusinvalid` misclassified as Include (invalid blocks are never on confirmed ancestry) while `reject` was Node-local | resolved (artifact) | R6, R7, Appendix A.3, Appendix A.4, Appendix B B22, §16.3, `coverage-manifest.md` | Reclassified `consensusinvalid` **Node-local**, matching `reject` (`BlockStoreService.java:1185-1198,1206-1268,1341-1376`); key formats documented; excluded from root/import; deterministic revalidation remains authority; cleanup/retention exception B22 added for both verdict caches |
| 4: Appendix B cleanup inventory omitted Include `pos_state` delete paths (`SlashingService` `slash` deletes, `CasperService` `leak/pending_*` deletes) and contradicted the no-delete rule | resolved (artifact) | R7, Appendix A.3/A.4, Appendix B B15/B20/B21, `cleanup-inventory.md`, §16.3 | Added B20 (`SlashingService.recordVote`/`deleteAttestation`: local chain-epoch prune `PRUNE_LOOKBACK_EPOCHS=20`, `MAX_VOTE_HISTORY=4096`, Node-local exception since `slash` is no longer Include), B21 (`CasperService` `pending_<epoch>` writes/deletes, Node-local deferral marker, reset on import), B22 (`reject`/`consensusinvalid` caches); B15 updated so `pending_*` is Node-local while Include `leak` rows keep their R18/R15 bounds; R7 now names `SlashingService` and B20-B22 |
| 5: Sixth-pass claim that no stale Include classifications remained was unsupported | resolved (artifact) | §16.7 note, §16.8, `latest-review-findings.md`, `coverage-manifest.md` | Recorded the correction; regenerated class counts (services: Derived 5, Include 18, Node-local 8, Mixed 4; tables unchanged 47) and mirrored all changes in the manifest/cleanup/acceptance artifacts |

### 16.9 Eighth review pass findings (2026-12-28)

Findings from the eighth review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup evidence in `coverage-manifest.md` and
`cleanup-inventory.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: Include `posslash`/`posexit` branch-keyed rows (`<pubkeyHex>:<confirmingBeaconHash>`) were missing from A.3, A.7 and the manifest, and under R6/A.6 an unknown key fails closed | resolved (artifact) | R6, R18, Appendix A.3/A.4/A.7, §16.3, `coverage-manifest.md` | `recordBranchPosition` writes `<hex(pubkey)>:<confirmingBeaconHash>` with value `<position>:<generation>` (`StakeService.java:4023-4038`), called for slash at `:3034` and exit at `:3066`; `slashChainlengthOnAncestry` (`:4206-4240`) and `ledgerHasPositionOnAncestry` (`:4261-4292`) read prefix `<hex(pubkey)>:` and set `sawBranchRecord` on any key under that prefix (`:4217,4236-4238,4271,4290-4292`), so current code suppresses the legacy row even when the only branch row is off-ancestry/sibling-branch. A.7 keeps the deterministic at-C rule (legacy member only when no **on-ancestry** branch-keyed row) and requires implementation to canonicalize that local check to the on-ancestry criterion; A.3 lists both key forms and distinguishes current local behavior from the A.7 criterion; A.7 requires the confirming beacon on `ancestry(C)` at `<= C.cl`, the position matching the on-ancestry confirmed slash/exit, and the generation equal to the on-ancestry generation (sibling-branch rows excluded; sibling-branch-row/legacy-only case covered in §16.3); manifest rows updated; §16.3 branch-key membership test updated |
| 2: Appendix B omitted the unwind delete path `StakeService.clearBranchLedgersForBeacon` (`StakeService.java:4077-4099`) for those branch rows, while A.4 says full-state Include rows have no cleanup path | resolved (artifact) | R7, Appendix A.3/A.4, Appendix B B10, §16.3, `cleanup-inventory.md` | B10 now lists all three branch-rollback unwind paths called at `PosTransitionService.java:343-349`: `clearStakeConfirmationsForBeacon` (`StakeService.java:1692-1719`, `stakeconf`/`stakeact` branch rows), `clearBranchLedgersForBeacon` (`StakeService.java:4077-4100`, `posslash`/`posexit` `:<beaconHash>` rows), and `clearBranchEffectFactsForBeacon` (`StakeService.java:4108-4175`, `brfact`/`refout`/`bridge_confirm`/`ancckpt`/`withdraw`/`slashout`/`slashprogress`/`posslash_ev`). A.4 names these as the explicit non-time-based exceptions on full-state Include rows (not a single exception) and requires all to refuse to unwind at or below finalized `C`; §16.3 test asserts all three paths never change the root at `C` and are refused at or below `C` |

### 16.10 Ninth review pass findings (2026-12-28)

Findings from the ninth review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup evidence in `coverage-manifest.md` and
`cleanup-inventory.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: A.4's exception sentence named only `StakeService.clearBranchLedgersForBeacon` as the branch-rollback exception on full-state Include rows, contradicting B10 and R7 which map several other non-time-based unwind deletes (`clearBranchEffectFactsForBeacon`, `clearStakeConfirmationsForBeacon`) | resolved (artifact) | R7, Appendix A.3/A.4, Appendix B B10, §16.3 | Rewrote A.4 to name all three branch-rollback unwind paths in B10 as the explicit non-time-based exceptions: `clearBranchLedgersForBeacon` (`posslash`/`posexit`), `clearStakeConfirmationsForBeacon` (`stakeconf`/`stakeact`), `clearBranchEffectFactsForBeacon` (`refout`/`bridge_confirm`/`withdraw`/`slashout`/`slashprogress`/`posslash_ev`, plus windowed `brfact` and Derived `ancckpt`), all refused at or below finalized `C`; removed the exclusivity wording; expanded B10 and `cleanup-inventory.md` B10 with `StakeService.java:1692-1719` and `PosTransitionService.java:343-349`; §16.3 now covers all three paths; §16.9 row 2 updated |
| 2: A.7 attributed the legacy-row rule (legacy `<pubkeyHex>` row included only without an on-ancestry branch row) to `slashChainlengthOnAncestry`/`ledgerHasPositionOnAncestry`, which actually set `sawBranchRecord = true` for any key under prefix `<pubkeyHex>:` before generation/ancestry checks, suppressing legacy for sibling/off-ancestry rows too; A.3 states the current code behavior | resolved (artifact) | Appendix A.3/A.7, §16.3, `coverage-manifest.md` | A.7 keeps the deterministic at-C rule (legacy member only when no **on-ancestry** branch-keyed row) and drops the "matching" claim: it cites `StakeService.java:4206-4240,4261-4292` and states that current code's `sawBranchRecord` (`:4217,4236-4238,4271,4290-4292`) must be canonicalized to the on-ancestry criterion during implementation. A.3 `posslash`/`posexit` notes distinguish current local behavior from the A.7 criterion; manifest rows updated; §16.3 adds the sibling-branch-row/legacy-only case and asserts the canonicalized result |

### 16.11 Tenth review pass findings (2026-12-28)

Findings C1-C12 from the tenth review are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/acceptance evidence in `coverage-manifest.md` and
`acceptance-checks.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| C1: rooted state unbounded because `blocks` and `txreward` were full-state; header root/snapshot O(chain length), plus full-state growth of `userdata`/`evm_receipt`/`security_snapshot`/`anchor`/`stake_bond_burns` | resolved (artifact) | R20, R15, §4, §4.3, §4.4, §5.2, §5.3, §8 Phase 0.5/1/3b/3c, Appendix A.2/A.4, Appendix B B23, §16.3 | `blocks` headers and `txreward` are windowed Include (`chainlength >= C.cl - W_confirmed`) with pre-window header history committed by one canonical `lookback` `hdrchain_anchor` digest (R20/A.9); `userdata`/`evm_receipt`/`security_snapshot`/`anchor`/`stake_bond_burns` are explicitly permanently-carried full-state with Phase 0.5 baseline bytes/rows and explicit 25% target ratification; header growth is no longer O(chain length) in the root/snapshot. B23 defines `blocks`/`txreward` window cleanup; manifest/acceptance updated |
| C2: R18 `ancestry(C)` undefined below the snapshot floor; pre-floor tokens/UTXOs/stake rows are full-state Include but a walk stops at `floor_<C0>`/`MAX_ANCESTRY_WALK` | resolved (artifact) | R21, R18, §4.3, §4.4, §5.2, §8 Phase 1/3b/3c, Appendix A.6, §16.3 | Added R21 floor-membership semantics: owner > `F.cl` uses the bounded R18 walk; owner <= `F.cl`/below the header window is a floor-member iff present in the verified floor baseline and canonical transitions in `(F.cl, C.cl]` apply; missing floor record/membership proof defers; floor must be within `C.cl - W_confirmed` or advanced/defer. `floor_<F>` terminates folds and `snapfloor/floor` + floor membership index replace ancestry proof below `F`; below-floor token/UTXO/stake/sibling tests added |
| C3: leaf keys lack table identity and the table/service→namespace/module map is missing; same-width keys can collide | resolved (artifact) | R19, R6, §4.2, §4.3, Appendix A.1/A.2/A.3/A.8/A.13, §16.3 | `keyMaterial = u16(len(domainTag)) \|\| domainTag \|\| keyBytes` with a table/service/module/lookback/manifest domain tag; namespaces/modules/domain tags assigned exactly once for every table/service/prefix/synthetic entry in A.8 and the A.2/A.3 Namespace columns; `blocks.hash`/`txreward.blockhash`/`tokens.blockhash`/`anchor.blockHash`/`contractevent.blockhash` collision tests; `stateCoverageDigest` commits the map |
| C4: `stateCoverageDigest` canonical encoding and `schemaVersion` composition/version source undefined | resolved (artifact) | R22, §4 field table, §4.2, §4.3, Appendix A.13, §16.3 | Defined exact canonical `coverageManifestBytes` layout (sorted entries with class/namespace/module/domain/prefix/window/encodings/columns/at-C predicate + schema/version map) and `stateCoverageDigest = SHA256("BIGT-COVERAGE-V1" \|\| coverageManifestBytes)`; `schemaVersion = (1 << 16) \| MODULE_SCHEMA_SET_VERSION`; compiled `coreSchemaVersion=1` mapped to `settings.version=="08"` plus additive probes; per-module compiled versions in `modules`/manifest; golden vector in A.13 and tests |
| C5: canonical `lookback` module entries had no schema/class/at-C predicate | resolved (artifact) | R23, §4, §4.3, §4.4, Appendix A.9, §16.3 | Added A.9 full leaf manifest for `lookback:ckpt`, `lookback:just`, `lookback:eq`, `lookback:finality` and `lookback:hdrchain` with fixed key/value encoding, namespace/module/domain tag, class Include, at-C derivation from `ancestry(C)`, R15 window and golden vectors; included in coverage digest/A.13; unknown kind fails closed |
| C6: snapshot floor metadata record undefined (service/key/class/clear rule/read path/relationship to `floor_<C>`) | resolved (artifact) | R24, R17, §4.1, §5.1 step 4, §5.2, Appendix A.3/A.10, Appendix B B17/B24, §16.3 | Added planned Node-local `pos_state` service `snapfloor` keys `floor`/`journal` (A.10) with exact `SnapshotFloor` and `ImportJournal` encodings; `floor` is authoritative for selector/R21, cross-checked with `floor_<C>`, cleared only by import rollback or higher-floor replacement, never cleanup; missing/corrupt/mismatch defers; read path and tests defined |
| C7: 1 MiB chunk cap contradicted the 4,738,294-byte worst-case QC; manifest/QC transport caps ambiguous | resolved (artifact) | R26, §4.1 QC size budget, §4.2 chunking, §5.3, §8 Phase 3c, Appendix A.11, §16.3 | Clarified 1 MiB is the **leaf chunk** cap only; QC (`snapshot.maxQcBytes=8 MiB`), manifest pages (`snapshot.maxManifestBytes=8 MiB`), proof pages (`snapshot.maxProofBytes=8 MiB`) and body (`snapshot.maxBodyBytes=1 MiB`) are separate control frames with their own caps below the 32 MiB P2P default; worst-case QC 4,738,294 fits; Phase 3c target rewritten accordingly |
| C8: snapshot transfer protocol/manifest transport/versioning/resume/capability bits under-specified | resolved (artifact) | R26, §4.2, §5.3, §8 Phase 3c, Appendix A.11, §16.3 | Added A.11 versioned wire catalogue (`snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc`/`snaprej`), `NODE_SNAPSHOT` (`1L << 11`), `(snapshotId,module,chunkIndex)` addressing, manifest pagination + SMT inclusion proofs, chunk/proof verification modes, resume/timeouts, duplicate/malformed rejection and capability-bit advertisement rules; negative tests listed |
| C9: "signs at most one snapshot-vote digest per checkpoint" had no durable guard or classification/restore rule | resolved (artifact) | R25, R14, §4, §4.1, §5.1 step 4, Appendix A.3/A.12, Appendix B B18, §16.3 | Added Node-local `duty` key `snapshot_vote_<sha256(pubkey)>_<epoch>` (A.12) with canonical guard record, atomic check/write before signature, conflict refusal, fail-closed unreadable behavior, restart survival and snapshot-import reset/out-of-band acknowledgement rule; B18 lifecycle; tests added |
| C10: `blocks.slot` non-BEACON/legacy values and legacy `posvalidators` at-C membership non-deterministic | resolved (artifact) | R27, R4, §4.1, §4.4, Appendix A.2/A.3/A.4/A.6/A.7/A.12, §16.3 | R27 fixes canonical `blocks.slot`: signed slot for BEACON, exactly `-1` for non-BEACON, BEACON `-1`/legacy defers, migration default/backfill rule; `posvalidators` roots only `validators_<epoch>_<boundaryBeacon>_chain` with canonical on-ancestry boundary; shared/legacy/sibling rows excluded, missing `_chain` defers; tests added |
| C11: cross-store snapshot "atomic swap" had no crash/journal protocol | resolved (artifact) | R24, §5.1 step 4/7, Appendix A.10, Appendix B B24, §16.3 | Added A.10 two-phase `snapfloor/journal` protocol: per-store staging, `PREPARED`, single `COMMITTED` commit point, per-store single-transaction idempotent swap + local applied marker, atomic completion (`floor` + journal clear or transient `ACTIVE` marker); reads/duty refused while a `PREPARED`/`COMMITTED` journal exists; pre-`COMMITTED` crash discards staging (live untouched), post-`COMMITTED` crash rolls forward; crash-at-each-stage tests |
| C12: shared `bigt-ai-core` v6 codec/`snapshotRuleVersion` change vs L0 isolation and ORDER-first proving ground | resolved (artifact) | R12, §2, §7 L0 row, §8 Phase 2/3c, §9.13, §13.1, §15, §16.3 | Added explicit L0 release boundary: v6 codec/parameter change must not reach a running L0 chain without explicit L0 approval and fresh L0 genesis; ORDER proving ground uses either a pre-v6 pinned L0 image/core artifact (not rebuilt from v6 tree) or a separately approved coordinated L0 fresh-genesis cut; no mixed v5/v6 L0 mesh; release manifest pins L0 image digest/commit and parameter digest; `helper/check-layer-deps.sh` does not enforce codec version |


### 16.12 Eleventh review pass findings (2026-12-28)

Findings from the eleventh review pass are dispositioned here. Evidence and
code citations are in `plan/verification/2026-12-27-plan-review/latest-review-findings.md`
and `README.md`; manifest/cleanup/acceptance evidence in
`coverage-manifest.md`, `cleanup-inventory.md` and `acceptance-checks.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: A.8 window policies contradicted A.4/R15 (`outputs`, `orders`, `spend_index`, `posvalidators`, `slotmap` marked `full-state`) and A.13 commits A.8 labels into `stateCoverageDigest` | resolved (artifact) | R6, R15, Appendix A.8/A.13, §16.3, `coverage-manifest.md` | A.8 now marks `outputs`/`orders` as `partial-window` (unspent always, spent R15-windowed) and `spend_index`/`posvalidators`/`slotmap` as `R15-windowed`; A.13 defines `windowPolicy` code 5 `partial-window` and the exact label mapping; A.8 adds an A.4-equivalence paragraph and mandatory consistency check (6) asserting every A.8 policy equals the A.4 derivation (no A.8 `full-state` row in the A.4 window table); §16.3 test added; golden fixture digests unchanged |
| 2: Floor contract incomplete/inconsistent: R21 membership index undefined in `snapfloor` (`floor`/`journal` only); `SnapshotFloor` requires snapshot fields for `floorSource=0` local floors; `snapshotCommitment` cross-checked against `floor_<C>` whose `D\|` line had no `snapshotCommitment` | resolved (artifact) | R17, R21, R24, §5.1 steps 4/7, §5.2, Appendix A.3/A.10, Appendix B B24, §16.3 | A.10 adds `snapfloor/membership` (`FloorMembership` layout: floor root/coverage/chainlength, sorted module roots with `leafCount`/`nodeCount`/`keySetDigest`) and `snapfloor/mtree_<module>` (`FloorSmtImage`: sorted leaf/internal node image verifying to `moduleRoot`); R21 branch gives the exact membership proof; conditional `floorSource` semantics fix `floorSource=0` to `snapshotId=snapshotCommitment=ZERO_HASH` + `chunkManifestRoot=ZERO_HASH`/`chunkCount=0`/local `leafCount` and `floorSource=1` to non-zero/imported values; §5.2/R17 `D\|` line becomes `D\|<stateRoot>\|<snapshotId>\|<snapshotCommitment>\|<coverageDigest>` so the floor cross-check is computable for both sources (both ZERO for local floors); B24/lifecycle/tests updated |
| 3: A.11 lacked client request frames/request-response discriminator, proof inputs (`snapprf` only siblings, `snapabs` only keyBytes), and a P2P message for R14 snapshot votes | resolved (artifact) | R14, R26, §4.2, §5.3, Appendix A.11, §16.3 | A.11 adds the common `(u16 version, u8 frameKind, u32 requestId, 32 snapshotId)` header and exact REQUEST/RESPONSE payloads for `snapreq`/`snapoff`/`snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc`/`snaprej`; `snapprf` leaves carry `keyMaterial` + `valueBytes` + siblings so `keyHash`/`leafHash` recompute; `snapabs` request/response carry full R19 `keyMaterial`; new `snapvote` frame (`signerPubkeyHash`, commitment, digest, epoch, checkpoint hash, 4627-byte signature, `snapshot.maxVoteBytes=8192`) with validation, idempotent duplicate, conflict code 9, and QC assembly rules; negative request/response tests added |
| 4: Staging storage and pre-`PREPARED` recovery undefined (`(snapshotId, storeName)` staging and `applied_snapshot_id` marker had no table/service/columns/classification; recovery had no `snapshotId` when the journal is absent) | resolved (artifact) | R6, R24, §5.1 step 4/7, Appendix A.2/A.8/A.10, Appendix B B24, §16.3, `coverage-manifest.md`, `cleanup-inventory.md` | Added planned Node-local tables `snapshot_staging` (`snapshot_id`, `store_name`, `domain`, `row_ordinal`, `leaf_key`, `leaf_value`, `row_hash`, PK `(snapshot_id, store_name, domain, leaf_key)`) and `snapshot_apply_state` (`store_name` PK, `applied_snapshot_id`, `applied_checkpoint_hash`, `applied_checkpoint_chainlength`), with exact `row_hash`/`stagedHash` serialization in A.10 and A.2/A.8 classification; pre-`PREPARED` recovery enumerates `SELECT DISTINCT snapshot_id FROM snapshot_staging` in every store, deletes all staging rows, and validates markers against `snapfloor/floor` (mismatch is a fatal defer); crash-matrix rows updated; table counts 47→49, A.8 entries 90→92 |
| 5: A.13 manifest not mechanically reproducible: `keyColumns` undefined for `ROW_HASH` tables/services; `table:pos_state` used placeholder domain tag `pos_state:<service> (per-service)`; `MODULE_SCHEMA_SET_VERSION` came from an undefined signed module-selection manifest | resolved (artifact) | R19, R22, Appendix A.8/A.13, §16.3, `coverage-manifest.md` | A.13 defines `keyColumns` rules (column-keyed tables; `ROW_HASH` tables = included columns with `keyBytes = ROW_HASH`; services = `["key"]` with raw key string; container `table:pos_state` = `pos_state` literal container tag, `keyColumns ["key"]`, etc.; synthetic empty); A.8 `table:pos_state` uses concrete domain tag `pos_state`, class container note, `mixed (A.4/A.7)` window policy; added exact `ModuleSelectionManifest` encoding, ML-DSA-87 authority signature with genesis-pinned `moduleSetAuthorityPubkey`, Node-local `settings/moduleSelection` persistence, and `moduleSetVersion`/`MODULE_SCHEMA_SET_VERSION` derivation; golden fixture B (ROW_HASH `matching`, service `fee`, container `pos_state`) = 634 bytes, digest `352b4d572ae98ae7e91701ff74f6ee94a1c6c87d2ff6e69f43b0bb9e6b84f5a3`; fixture A (291 bytes) unchanged |
| 6: Review evidence failed the stated acceptance criterion: README did not name the claimed implementation commit `0a551a7e0`, lacked artifact SHA-256 hashes, and still described later passes as working-tree edits on `f328db3`/`f18e109a7` | resolved (artifact) | `plan/verification/2026-12-27-plan-review/README.md`, `latest-review-findings.md`, `acceptance-checks.md` | README updated with the final implementation commit, exact verification commands and exit codes, artifact SHA-256 hashes, changed-file list, and final eleventh-pass status; earlier baseline text clarified |


**Twelfth-pass correction to the eleventh-pass rows above.** The `FloorSmtImage`
(`nodeCount` full depth-256 internal-node image) and the 291/634-byte fixture
A/B values in rows 2 and 5 are superseded: A.10 now uses the compact leaf-only
O(N) `FloorMembershipImage` (`imageBytes` instead of `nodeCount`), adds
`HeaderChainAnchor` durable records and the local-floor marker protocol, and
A.13 fixtures A/B were regenerated from the exact A.2/A.8 rows (432 bytes
digest `2f78330d...1045`; 645 bytes digest `4dd0cc72...a0ddc`). See §16.13.

### 16.13 Twelfth review pass findings (2026-12-28)

Findings from the twelfth review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup/acceptance evidence in
`coverage-manifest.md`, `cleanup-inventory.md` and `acceptance-checks.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1 (High): A.13 fixture A inconsistent with A.2/A.8 (`blocks` key/at-C labels and 2/2 abbreviated columns), so the pinned digest was not derived from the specified generator; README/acceptance claimed unchanged/verified | resolved (artifact) | Appendix A.2/A.8/A.13, §16.3, `coverage-manifest.md`, `acceptance-checks.md`, `README.md` | A.2 `blocks` excluded columns are in DDL order; fixture A now uses exact A.8 `Key encoding A.1 + A.4`, `At-C A.6/A.4/R27`, A.2 seven included columns (`height`, `prevblockhash`, `prevbranchblockhash`, `blocktype`, `chainlength`, `confirmingbeacon`, `slot`) and five excluded columns (`block`, `chainlengthlastupdate`, `confirmed`, `solid`, `inserttime`); regenerated fixture A = 432 bytes, digest `2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`; A.8 consistency check (7) and §16.3 add a generated field-by-field fixture-vs-A.2/A.8 comparison and digest pin; earlier digests marked historical |
| 2 (High): `snapfloor/mtree_<module>` stored a depth-256 SMT node image with `nodeCount ~ N*(256-log2 N)` (about 236M nodes / ~15 GB at 1M leaves) in one `pos_state` value written atomically on every floor change | resolved (artifact) | R21, R24, §4.3, §5.2, §8 Phase 3b, Appendix A.3/A.10, §16.3, `coverage-manifest.md`, `acceptance-checks.md` | A.10 replaces `FloorSmtImage` with the compact leaf-only `FloorMembershipImage`: `moduleRoot` + sorted `(keyMaterial, valueHash)` leaves, no stored internal nodes; exact linear size formula `42 + sum(36 + keyMaterialLen_i)` bytes; caps `snapshot.maxFloorImageBytes = 512 MiB` and `snapshot.maxFloorImageLeaves = 8,000,000`; `FloorMembership` commits `imageBytes`/`leafCount`/`keySetDigest`/`moduleRoot`; validation recomputes key hashes/sorted uniqueness/keySetDigest/SMT root; membership is binary search in the verified leaf set; Phase 0.5/3b benchmark at 10k/100k/1M leaves and 1M-leaf scale test added |
| 3 (High): no oversize-leaf rule; `CHUNK_MAX_BYTES=1 MiB`, `snapchnk=CHUNK_MAX_BYTES+4096` and 8 MiB proof pages cannot carry included values near `MAX_DEFAULT_BLOCK_SIZE=20 MiB` (`userdata.data`, `evm_receipt.receipt`) | resolved (artifact) | R26, §4.2, §5.3, §8 Phase 3c, Appendix A.11, §16.3 | Added canonical leaf record (`u32 keyMaterialLen \|\| keyMaterial \|\| u32 valueLen \|\| valueBytes`), `MAX_KEY_MATERIAL_BYTES = 64 KiB`, `MAX_CANONICAL_LEAF_BYTES = 24 MiB`; leaf > cap fails export closed; leaf >1 MiB and <=24 MiB is a single-leaf chunk (`leafCount=1`) never mixed; `snapshot.maxChunkMessageBytes = MAX_CANONICAL_LEAF_BYTES + 4096`; `snapprf` packs whole leaves up to 8 MiB with actual `leafCount` and a single-leaf proof-page cap `MAX_CANONICAL_LEAF_BYTES + 16384`; all caps below the 32 MiB P2P default; oversize/truncated/over-cap tests and Phase 3c target updated |
| 4 (Medium): `snapshot_apply_state` markers became permanently inconsistent when a local floor (`floorSource=0`) advanced after an import (markers still carried imported snapshotId/checkpoint; pre-`PREPARED` recovery treated mismatch as fatal) | resolved (artifact) | R24, §5.1 steps 4/7, §5.2, Appendix A.2/A.10/A.13, Appendix B B24, §16.3, `cleanup-inventory.md` | A.10/R24 define marker identity as the current floor (`(snapshotId, checkpointHash, checkpointChainlength)`, `snapshotId=ZERO_HASH` for `floorSource=0`); local floor advance upserts all store markers before the core floor transaction; when no non-ACTIVE journal exists marker mismatches are reconciled idempotently to the current floor (never fatal stale-marker defer); crash matrix/pre-PREPARED row and B24 updated; import-then-local-floor-advance crash/restart tests added before and after core floor commit |
| 5 (Medium): fresh snapshot-sync node had no authenticated source for `ModuleSelectionManifest` (`settings/moduleSelection` only potentially from genesis config; no anchor/FSS/wire carrier) | resolved (artifact) | R22, R26, §5.1 step 3, §8 Phase 3c, Appendix A.11/A.13, §16.3 | A.13 makes the signed manifest mandatory in the genesis/chain-parameter bundle and carries it authenticated in the `snapbod` response (`u32 manifestLen + bytes`, cap 64 KiB, total `maxBodyMessageBytes = 1,118,208`); fresh nodes verify the ML-DSA-87 signature with the genesis-pinned authority key, chain/era/genesis/parameters binding, equality with any local `settings/moduleSelection`, body `modules` map and installed modules, then persist; missing/forged/body-mismatched rejects no writes; tests added |
| 6 (Medium): A.13 container `table:pos_state` left the `service` DDL column unclassified (`keyColumns ["key"]`, excluded only `id`/`service_key_md5`) | resolved (artifact) | Appendix A.13, A.2/A.8, §16.3, `coverage-manifest.md` | A.13 container rule sets `keyColumns = ["service","key"]` (A.2 composite leaf key order; `service` classified as key/tag-source), included `["value"]`, excluded `["id","service_key_md5"]`; A.8/§16.3 assert every `pos_state` DDL column appears exactly once; fixture B regenerated to 645 bytes, digest `4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc` |
| 7 (Medium): `snapvote` frame disagreed with §4.1 `SnapshotVote`/`SnapshotQC` (`signerPubkeyHash` only, digest carried, missing `validatorPubkey` and `checkpointChainlength`) | resolved (artifact) | R26, §4.1, Appendix A.11, §16.3 | A.11 `snapvote` payload is now the exact canonical `SnapshotVote` of §4.1 (version, commitment, checkpoint hash, `checkpointChainlength`, epoch, 2592-byte validator pubkey, 4627-byte signature; 7305-byte payload, 7344-byte frame <= 8192 cap); validation recomputes `snapshotVoteDigest`, looks up the signer by full pubkey in the pinned anchor set, reconstructs/validates all checkpoint fields against the verified body/anchor (mismatch rejects code 7/8), binds `snapshotId`, and rejects conflicting votes code 9; tests updated |
| 8 (Medium): `headerChainDigest` had no durable anchor tied to B23 header deletion; a crash between computing the C root and writing a floor at/above C left headers deleted with no recoverable digest for `lookback:hdrchain` | resolved (artifact) | R20, §5.2, Appendix A.3/A.4/A.8/A.10, Appendix B B23/B24, §16.3, `coverage-manifest.md`, `cleanup-inventory.md` | A.10 adds immutable durable `HeaderChainAnchor` records at `snapfloor/hdranchain_<anchorChainlength>` (exact 82-byte layout: version, checkpointChainlength, checkpointHash, anchorChainlength, headerChainDigest), seeded atomically with floor on import/local floor commit and written in a durable core transaction before any B23 delete; missing/mismatched record refuses deletion and defers restoration; B23/B24/A.4/R20/§5.2/A.8 prefix `hdranchain_` updated; crash-after-root-compute/before-floor and missing-anchor tests added |
| 9 (Medium): R21 claimed the R18 walk was bounded by `MAX_ANCESTRY_WALK=4096` and called `W_confirmed=4688` larger, but the code budget is per-segment (`MAX_ANCESTRY_SEGMENTS=1024`, total 4,194,304), and a true 4096 bound could not prove retained owners in `(F.cl, C.cl-4096]` even with `F.cl >= C.cl-4688` | resolved (artifact) | R21, Appendix A.6, §16.3, `README.md` | R21/A.6 define the real floor-distance rule: minimum `F.cl >= C.cl - W_confirmed`, walk covers at most `W_confirmed - 1 = 4687` hops from C to highest owner `> F.cl`; their code budget per segment 4096 x 1024 segments = 4,194,304 (`AncestryFold.java:52,54,439`) and the R18 walk MUST support the full 4687-hop boundary or defer on a missing header; boundary tests at `F.cl = C.cl - W_confirmed` (`F.cl+1` owner succeeds across >4096 hops, `F.cl` floor member, `C.cl-W-1` floor defers, missing header defers) added |


### 16.14 Thirteenth review pass findings (2026-12-28)

Findings from the thirteenth review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup/acceptance evidence in
`coverage-manifest.md`, `cleanup-inventory.md` and `acceptance-checks.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1 (High): `snapfloor/journal` became invalid after a local floor advance, and the pre-`PREPARED` recovery row was not closed (a retained `ACTIVE` journal had fields differing from the new `floor`, and an older `ACTIVE` journal defeated the no-journal staging recovery) | resolved (artifact) | R24, §5.1 steps 4/7, §5.2, Appendix A.10, Appendix B B24, §16.3, `cleanup-inventory.md` | A.10 defines the journal lifecycle: the atomic completion transaction (step 5) writes floor/membership/mtree/hdranchain/`floor_<C>` and **clears `journal`** (preferred) or writes a transient `ACTIVE` marker equal to the committed floor; `PREPARED`/`COMMITTED` journals refuse reads/duty; a matching `ACTIVE` marker is cleared by recovery before serving (mismatch/unknown phase defers); a local floor advance requires no `PREPARED`/`COMMITTED` journal and deletes any matching `ACTIVE` marker in the same core transaction as the new floor, so no journal goes stale after an import-then-local-floor-advance; the no-`PREPARED`/`COMMITTED` recovery row first clears a matching `ACTIVE` marker and deletes **all** orphan `snapshot_staging` rows in every store (older completed-attempt rows and new-attempt rows), so an older `ACTIVE` marker cannot mask new orphan staging rows; crash-matrix rows rewritten around the atomic completion transaction and §16.3 tests updated |
| 2 (High): `CoverageManifest`/`stateCoverageDigest` did not commit the per-prefix classification of Mixed services (`leak`, `pos`, `randao`, `withdraw`), so two implementations could share a digest while rooting different prefixes | resolved (artifact) | R22, Appendix A.8/A.13, §16.3, `coverage-manifest.md`, `acceptance-checks.md` | A.13 adds canonical kind-4 entries named `<service>/<prefix>`, one for every prefix in the A.8 `Key prefixes` column, with a concrete non-Mixed class and non-mixed `windowPolicy` (inherited namespace/module/domain/encoding labels; empty column/prefix lists), an explicit per-prefix class/window table for the four Mixed services, and a mandatory A.8 consistency check (8). Golden fixture C (`pos` service + 5 prefixes, 1184 bytes, digest `aefd043516fcf81bfe23ae4b0f1926a0bac6d325c9e3804fedd2abf7417b1ba9`) pins it; fixtures A/B are unchanged (no service prefixes); a negative test reclassifying `pos/slotsight_` or `leak/pending_` changes the digest and is rejected |
| 3 (Medium): `SnapshotFloor` validation compared the `floor_<C>` `H\|` line's `highestFinalizedEpoch` and finality flag with fields the floor record does not contain | resolved (artifact) | Appendix A.10, §16.3 | A.10 adds the exact `H\|` derivation: `highestFinalizedEpoch = checkpointEpoch` (a recorded floor commits a finalized checkpoint `C`), finality flag `1` from `SnapshotFloor.flags` bit 0 (must be set; bit 0 clear defers), and agreement with `lookback:finality` (`highestFinalizedEpoch == checkpointEpoch`, `finalityComplete == 1`) when the lookback module is present; any derived-field mismatch defers/corrupt; §16.3 tests added |
| 4 (Medium): `snapabs` request cap (4 KiB) was smaller than the protocol maximum `keyMaterial` (`MAX_KEY_MATERIAL_BYTES = 64 KiB`) | resolved (artifact) | R26, §4.2, Appendix A.11, §16.3 | A.11 raises the `snapabs` request cap to `snapshot.maxAbsRequestBytes = MAX_KEY_MATERIAL_BYTES + 4096 = 69,632` bytes (64 KiB key material + framing/domain tag), keeps the response cap `snapshot.maxProofBytes = 8 MiB`, rejects `keyMaterialLen > 64 KiB` with code 3/4, and updates the cap summary; §16.3 adds the 64 KiB boundary accept/63 KiB+1 reject test |
| 5 (Medium): `snapprf` proof page format conflicted between §4.2 (deduplicated SMT siblings sorted by node) and A.11 (per-leaf `keyMaterial`+`valueBytes`+256 siblings) | resolved (artifact) | §4.2, Appendix A.11, §16.3 | §4.2 now specifies the A.11 per-leaf page layout exactly (each returned leaf carries its own `keyMaterial`, `valueBytes` and `256 * 32` siblings; no sibling deduplication in schema v1; whole-leaf packing to `snapshot.maxProofBytes = 8 MiB` with actual `leafCount`; single oversize leaf page cap `MAX_CANONICAL_LEAF_BYTES + 16384`; `firstLeafIndex + leafCount` continuation) and the `snapabs` request cap; tests updated |
| 6 (Medium): R12's L0 release boundary omitted the new shared `NetworkParameters` field `moduleSetAuthorityPubkey` | resolved (artifact) | R12, §5.1 step 3, §7 rows, §8 Phase 2/3c, §9.13, §13.1, §15, Appendix A.13, §16.3, `README.md` | R12, §7, §8, §9.13, §13.1, §15 and §16.3 now name both new shared parameters (`snapshotRuleVersion` and the genesis-pinned 2592-byte ML-DSA-87 `moduleSetAuthorityPubkey`) as changing `NetworkParameters.consensusDigest()` and the L0 parameter digest/P2P handshake; the genesis-bundle supply rule (genesis-only, no activation height, private key out of band) is written in R12/A.13; the release manifest pins the L0 image/commit, parameter digest and authority key; a missing authority key/manifest in the genesis bundle is rejected |
| 7 (Medium): `FloorMembership` validation was incomplete and compared a module root with `floor.stateRoot` | resolved (artifact) | Appendix A.10, §16.3 | A.10 replaces the verification paragraph with a complete exact checklist: strict parse/version, header equality with `floor` (`floorStateRoot`/`floorCoverageDigest`/`floorChainlength`/`moduleCount`), exact module-set equality, `SnapshotFloor.stateRoot` recomputed from the sorted `(moduleName, module.root)` map (§4.2) instead of comparing a module root with `floor.stateRoot`, per-module `moduleRoot`/`leafCount`/`imageBytes`/`keySetDigest`, presence of exactly one `mtree_<module>` per module (no extras), image header equality, per-leaf `keyHash` with the A.8 module namespace, strictly ascending unique hashes, recomputed module root and linear `imageBytes`; negative tests cover every mismatch |
| 8 (Low): `snapoff` common-header `snapshotId` semantics were ambiguous (`snapreq` sends ZERO while responses echo the request) | resolved (artifact) | R26, Appendix A.11, §16.3 | A.11 defines `snapoff` to carry the offered snapshot's derived id `SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)` in the common header (not an echo of the zero request id), the client to recompute/validate it, reject a mismatch with code 2 no writes, and use the validated id in the follow-up `snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc` requests; the echo rule in the header/versioning text is explicitly exempted for `snapoff`; §16.3 adds the `snapoff`-to-`snapbod` transition test |
| 9 (Low): Review evidence had a stale duplicate `posvalidators` row in `coverage-manifest.md` and stale §16.3 `signerPubkeyHash` wording; twelfth-pass artifact hashes/evidence needed regeneration | resolved (artifact) | §16.3, `coverage-manifest.md`, `cleanup-inventory.md`, `acceptance-checks.md`, `README.md`, `latest-review-findings.md` | Removed the obsolete duplicate `posvalidators` root-window row (keeping the canonical R27 `_chain` row); updated the `snapvote` test to validate the full 2592-byte `validatorPubkey` lookup (signer identity `SHA-256(pubkey)`) against the pinned anchor set rather than a `signerPubkeyHash` field; regenerated thirteenth-pass artifact SHA-256 hashes, commands/exit codes and verification evidence in README/acceptance/latest findings |

**Fourteenth-pass correction to the thirteenth-pass rows above.** Row 2's
1184-byte fixture C digest `aefd0435...b1ba9` is superseded: A.13 now
populates the parent `pos` service `prefixes` list, so fixture C is **1260
bytes** with digest `997ab9a5...4a3c`. Row 3's `H|` derivation
(`highestFinalizedEpoch = checkpointEpoch`) is superseded: A.10 derives it
from `lookback:finality` (`<= checkpointEpoch - 1`). See §16.15.

### 16.15 Fourteenth review pass findings (2026-12-28)

Findings from the fourteenth review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup/acceptance evidence in
`coverage-manifest.md`, `cleanup-inventory.md` and `acceptance-checks.md`.
This pass supersedes the thirteenth-pass `H|` derivation and the 1184-byte
fixture C values recorded in §16.14; it does not change R1-R27.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1 (High): A.10 derived `H\|` `highestFinalizedEpoch = checkpointEpoch` and required `lookback:finality` to agree, but A.9's `finalityOnAncestry(C.cl, E_chain(C))` caps at `(C.cl - 1) / slotsPerEpoch <= checkpointEpoch - 1` for every canonical checkpoint (`epochBoundaryHash` returns the first beacon with `cl <= epoch * slotsPerEpoch`), so every honestly built snapshot floor would defer | resolved (artifact) | R17, §5.2, Appendix A.10, §16.3 | A.10 derives `H\|` `highestFinalizedEpoch` from `lookback:finality.highestFinalizedEpoch` (`finalityOnAncestry(C.cl, E_chain(C))`, at most `checkpointEpoch - 1`), removes the `== checkpointEpoch` equality, requires `lookback:finality.finalityComplete == 1` and `flags` bit 0 set for the finality flag, and defers on a missing/unreadable/disagreeing leaf; §5.2 documents the field semantics; §16.3 adds the `<= checkpointEpoch - 1` and agreement tests |
| 2 (High): A.13 `CoverageManifest.prefixes` implied kind-2 service entries carry their A.8 prefixes, contradicting golden fixture C where service `pos` had all lists empty (two conforming implementations computed 1184 vs 1260 bytes for the same map); A.8 `randao` also labelled its Derived-recompute `withheld_` prefix "Node-local prefix" | resolved (artifact) | R22, Appendix A.8/A.13, §16.3, `coverage-manifest.md`, `acceptance-checks.md` | A.13 defines `prefixes` as the kind-2 service's A.8 `Key prefixes` sorted ascending UTF-8, empty for table/prefix/synthetic entries and services with `none`, and requires equality with its kind-4 children's suffix list; fixture C now includes `pos` `prefixes ["bridgeburn_","issuedlock_","issuedlockinfo_","slotsight_","usedslot_"]` and re-pins **1260 bytes** / `997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`; consistency check (8) and §16.3 assert parent/child prefix equality; A.8 `randao` labels become `A.3 (Derived-recompute prefix)`/`A.7 (Include prefixes); A.3 (Derived-recompute prefix)` |
| 3 (Medium): Floor clearance wording said `floor`/`membership`/`mtree`/`hdranchain`/`floor_<C>` may be cleared by "explicit import rollback before `COMMITTED`" (and R17 said "before `ACTIVE`"), contradicting the two-phase rule that pre-`COMMITTED` failure/discard leaves live untouched and the existing floor authoritative; B17 also seeded `floor_<C>` in the staging transaction instead of the completion transaction | resolved (artifact) | R17, R24, §5.2, Appendix A.10, Appendix B B17/B24, §16.3, `cleanup-inventory.md`, `coverage-manifest.md` | R17/R24/§5.2/A.10/B17/B24 state that `floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>`/`floor_<C>` are never cleared by a failed or discarded pre-`COMMITTED` import (staging only is discarded; the existing floor stays authoritative), are replaced (old `floor_<old>` terminator removed) only atomically on a strictly higher verified floor, and are cleared only by operator full-DB reset; B17 seeds `floor_<C>` in the atomic core-store completion transaction (A.10 step 5), not staging; `ACTIVE` remains only the transient completion marker (preferred: clear `journal`); tests added; `cleanup-inventory.md` mirrors B17/B24 and `coverage-manifest.md` mirrors the floor/journal rules (the latter completed in §16.16) |
| 4 (Low): Review evidence did not name the thirteenth-pass commit `4f815fc1f` (README said working tree; acceptance omitted package/verify rows and `Overall: PASS`) | resolved (artifact) | `README.md`, `acceptance-checks.md`, `latest-review-findings.md` | README baselines and thirteenth-pass verification/artifact-hash block now name commit `4f815fc1f` (hashes verified to match the commit); acceptance-checks thirteenth-pass section adds `mvn -q -DskipTests package`, `mvn -B verify`, `helper/check-layer-deps.sh` rows and `Overall: PASS`; fourteenth-pass evidence adds its own commit/commands/hashes |

### 16.16 Fifteenth review pass findings (2026-12-28)

Findings from the fifteenth review pass are dispositioned here. Evidence and
code citations are in
`plan/verification/2026-12-27-plan-review/latest-review-findings.md` and
`README.md`; manifest/cleanup/acceptance evidence in
`coverage-manifest.md`, `cleanup-inventory.md` and `acceptance-checks.md`.
This pass changes only the review artifacts and the §16.15 row 3 mirror note;
it does not change R1-R27.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1 (Medium): `coverage-manifest.md` still contradicted the corrected floor-clearance and journal rules: `snapfloor` `floor` said "cleared on explicit rollback/operator reset", and `snapshot_apply_state` said "when no non-ACTIVE journal exists" | resolved (artifact) | R17, R24, §5.1, Appendix A.10, Appendix B B17/B24, §16.3, `coverage-manifest.md`, `acceptance-checks.md` | Both `coverage-manifest.md` rows now mirror R17/R24/A.10/B17/B24 exactly: `floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>` are never cleared by a failed or discarded pre-`COMMITTED` import or by time cleanup, are replaced atomically (old `floor_<old>` terminator removed) only by a strictly higher verified floor, and are cleared only by operator full-DB reset; marker reconciliation applies when no `PREPARED`/`COMMITTED` journal exists; a recheck grep for `non-ACTIVE`/`explicit rollback` over the manifest returns nothing; §16.15 row 3 now names `coverage-manifest.md`; acceptance-checks fifteenth-pass section records the check |
| 2 (Low): artifact revision headers in `coverage-manifest.md`, `cleanup-inventory.md` and `acceptance-checks.md` still said thirteenth pass while `README.md` said third through fourteenth | resolved (artifact) | `README.md`, `acceptance-checks.md`, `cleanup-inventory.md`, `coverage-manifest.md` | Headers and re-check lists advanced to the fifteenth pass; README baseline/date line says third through fifteenth; hashes in the fifteenth-pass evidence block recomputed from the fifteenth-pass resolve commit |

### 16.17 Snapshot review findings C1-C7 (2026-12-30)

Findings from the 2026-12-30 snapshot review are dispositioned here. Evidence,
commands, exit codes and artifact hashes are in
`plan/verification/2026-12-30-consensus-reset-review/README.md`. This pass does
not change R1-R3, R5-R23, R25-R27; the affected implementation details are
reflected in R4, R24, A.7, A.10 and the §16.3 regression list.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| C1: snapshot collection could not use the canonical logical checkpoint epoch selected for a boundary (`checkpointEpoch` differs from `chainlength / slotsPerEpoch` at a missed-slot boundary) | resolved (implementation) | R4, R24, §16.3 | `SnapshotStateCollector.collect(checkpoint, logicalEpoch)` and `SnapshotComputation.compute(..., logicalCheckpointEpoch, ...)` validate the canonical logical epoch (allowing only the missed-slot boundary case `logicalEpoch == derivedEpoch + 1` with non-exact chainlength and checking the canonical boundary hash) before using it; `SnapshotCommitmentService` and `SnapshotRootCache` pass the selected logical epoch; `LookbackStateBuilder` requires `highestFinalizedEpoch <= checkpointEpoch - 1`; missed-slot DB test in `SnapshotCommitmentDbTest` |
| C2: candidate selector had a candidate-only `epoch - 2` exact-boundary special case that disagreed with the stored-beacon path | resolved (implementation) | R4, §16.3 | Removed the special case; candidate and stored paths both select strictly below `e = chainlength / slotsPerEpoch` using inclusive upper bound `e - 1`, with the candidate tip `rewardParentHash` when present else beacon hash; parity tests at exact and off-boundary chainlengths for slots/epoch 8, 32 and 6 in `SnapshotCommitmentServiceTest` |
| C3: floor verification accepted null finality expectations and did not structurally bind checkpoint fields; verified expectations were not carried through import/recovery | resolved (implementation) | R24, A.10, §16.3 | `SnapshotFloorVerifier.verify` requires non-null `expectedHighestFinalizedEpoch` and `expectedFinalityComplete`, positive `slotsPerEpoch`, non-negative checkpoint fields and epoch/chainlength consistency (including the bounded missed-slot case); verified expectations are threaded through `SnapshotFloorAssembler.Bundle`, `SnapshotImportCoordinator.ImportRequest/Completion`, `LocalFloorService` and `SnapshotSyncService`; structural, null-finality and COMMITTED-recovery mismatch tests added |
| C4: leak bond/creation checks were permissive when bond creation block/type, confirmation position or boundary ancestry was unknown | resolved (implementation) | A.7, R18, §16.3 | `bondExistsAtBoundary`, `beaconBondExistsAtBoundary` and `beaconOnBoundaryAncestry` fail closed with `TransientCheckException` on unknown creation block/type, unknown position, missing ancestry step, terminal ancestry or cycles; tests assert no `delta_` and an explicit defer reason for each case |
| C5: non-snapshot seat fallback and snapshot leak replay did not share epoch-basis stake identity, so fallback could carry mutated C-tip identity or lifecycle flags | resolved (implementation) | A.7, §16.3 | Added `EpochBasisStakeIdentity` and delegated `CasperService.canonicalBasisStake`/`basisGenerationAt` to it; `SlotService` fallback and derived boundary reads use `canonicalSeatCopies`, restoring the canonical generation/seed identity and clearing slashed/exiting/withdrawable flags; snapshot validation reads only probe confirmation position when a configured seed needs it; seed fallback assertions expanded and the non-seed generation fallback/consumer parity test covers the same identity through `canonicalLeakOutcome` |
| C6: import completion could replace the authoritative floor with a lower or conflicting floor | resolved (implementation) | R24, A.10, §16.3 | Added `SnapfloorCoreJournal.validateFloorMonotonic`: a lower checkpoint chainlength or same-chainlength conflicting floor is refused; an identical floor is an idempotent rewrite; a strictly higher verified floor replaces. Enforced in `SnapshotImportCoordinator` before staging/journal mutation and in `SnapfloorCoreJournal.writeCompletion`; coordinator/journal tests cover refusal, idempotent rewrite and higher-floor acceptance |
| C7: staging upsert merged with prior staged rows, so re-staging a smaller set for the same `(snapshotId, storeName)` retained stale keys | resolved (implementation) | R24, A.10, §16.3 | `PostgreSQLSnapshotImportStore.stage` deletes existing rows for `(snapshotId, storeName)` before inserting the new set; DB test covers superset-to-smaller re-stage and isolation from another snapshot id |

### 16.18 Snapshot follow-up review findings F1-F8 (2026-12-30)

Findings from the follow-up snapshot review
(`plan/consensus-review-2026-12-30-followup.md`) are dispositioned here.
Evidence, commands, exit codes and artifact hashes are in
`plan/verification/2026-12-30-consensus-reset-review-followup/README.md`. This
pass supersedes the C1 "matching canonical boundary hash" detail in §16.17 with
the witness rule below; it does not change R1-R3, R5-R23, R25-R27.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| F1: the missed-slot logical checkpoint epoch check compared the checkpoint with itself (`canonicalEpochBoundaryHash(logicalEpoch, checkpoint, boundary + 1)`) and was therefore vacuously true for any block at or below the boundary | resolved (implementation) | R4, R24, §16.3 | `resolveContext` accepts the canonical logical epoch only at an exact chainlength boundary, at the ordinary mid-epoch derived epoch, or at a missed-slot boundary proven by `CasperService.canonicalEpochBoundaryHash` from a `SnapshotSelector.Witness` above the boundary; without that proof the claim defers. `SnapshotComputation` threads the witness into the collector and the lookback builder |
| F2: `ValidatorModuleBuilder.build` always derived `chainlength / slotsPerEpoch`, seating the derived-epoch active set while the lookback module and floor used the canonical logical epoch | resolved (implementation) | A.7, R24, §16.3 | `ValidatorModuleBuilder.build(..., logicalEpoch)` validates the epoch against the checkpoint chainlength (exact, mid-epoch, witnessed missed-slot) and seats validators for that epoch; `SnapshotComputation` passes the collector's canonical epoch; the missed-slot seat set differs from the derived-epoch set in `ValidatorModuleBuilderTest` |
| F3: `SnapshotFloorVerifier` checked terminator internal consistency but never bound the `floor_<C>` rows, header finality or `highestFinalizedEpoch` to the authenticated `lookback:floorterm`/`lookback:finality` leaves | resolved (implementation) | R24, A.9, A.10, §16.3 | `verify` requires `LookbackEvidence` (decoded finality, floorterm and checkpoint-epoch ckpt entries), recomputes their value hashes and requires exactly one matching leaf each in the authenticated `lookback` membership image; terminator rows must equal the authenticated beacon/confirmed/event rows, expectations must equal `lookback:finality`, and the ckpt entry must bind the epoch boundary position. `SnapshotFloorAssembler`, `Completion`/`ImportRequest`, `LocalFloorService` and `SnapshotSyncService` carry the evidence |
| F4: `recover()` discarded staging, swapped stores and wrote markers before `writeCompletion` could refuse a non-monotonic floor | resolved (implementation) | R17, R24, A.10, §16.3 | `SnapfloorCoreJournal.validateFloorMonotonic` and staged-row integrity are validated before any staging discard, store swap or marker write; a refused roll-forward leaves every live store, marker, journal and the installed floor unchanged (`committedRecoveryRefusesLowerFloorAndLeavesEverythingUnchanged`) |
| F5: staged rows were hash-checked individually but never bound to the membership images, and `ImportJournal.StoreEntry` counts/hashes were never re-verified before a swap | resolved (implementation) | R24, A.10, §16.3 | `validateStagedStoreNames` rejects unowned store keys; `validateStagedRowsMatchMembership` requires staged rows to equal the floor membership images exactly (domain to module, key material, recomputed value hash, no missing/extra/duplicate row); durable staging must equal the request rows and, before any swap, re-hash to the `COMMITTED` journal's `stagedRowCount`/`stagedHash` (`verifyStagedRowsMatchJournal`); `cleanupPreCommitted` keeps staging and the verified completion when the journal is `COMMITTED` or unreadable |
| F6: `AncestryCheckpointIndex.loadFloor` trusted weak parsing (nullable mandatory fields, no window/order/header validation, chainlength-only B\| sort) and the result fed `CasperService.finalityOnAncestry` | resolved (implementation) | R17, §5.2, §16.3 | `loadFloor(store, checkpoint, slotsPerEpoch)` validates through `SnapshotFloorVerifier.verifyTerminator` and fails closed with `TransientCheckException`; `B\|` rows sort by canonical `BEACON_ORDER`; `CasperService`, `AncestryFold`, `HistoryWindowPruner` and `LookbackStateBuilder` pass `slotsPerEpoch`; `AncestryCheckpointIndexFloorTest` covers corrupt, truncated, mismatched and mis-sorted terminators |
| F7: `SnapshotSelector.select` passed `epoch - 1` as the exclusive cap, excluding the latest finalized epoch `epoch - 1` that production `defaultSelector` selects | resolved (implementation) | R4, §16.3 | `select` passes `epoch` as the exclusive cap and `Selection` carries the witness; `SnapshotSelectorTest` and `SnapshotCommitmentServiceTest` prove parity with `defaultSelector` at exact and off-boundary chainlengths |
| F8: `BoundaryCache.resolve` returned null when `checkpointChainlength < epoch * slotsPerEpoch`, silently omitting `ckpt`/`just` entries for the checkpoint's own missed-slot logical epoch | resolved (implementation) | R4, A.9, §16.3 | `LookbackStateBuilder` accepts the witness and the logical checkpoint epoch; the checkpoint's own logical epoch resolves to the checkpoint itself only when a witness proves the missed-slot boundary, and is omitted (fail closed) when the boundary cannot be proven; deterministic in `LookbackStateBuilderTest` and consistent with `SnapshotComputation` and the floor verifier |


### 16.19 Snapshot follow-up review 2 findings R1-R4 (2026-12-30)

Findings from the second snapshot follow-up review
(`plan/consensus-review-2026-12-30-followup2.md`) are dispositioned here.
Evidence, commands, exit codes and results are in
`plan/verification/2026-12-30-consensus-reset-review-followup2/README.md`.
This pass supersedes the F1/F8 witness detail in §16.18: a witness must be
authenticated against chain state.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| R1: missed-slot witness proof trusted the caller's `Witness.chainlength()`, so a self-witness claiming a chainlength above the boundary passed | resolved (implementation) | R4, A.9, §16.3 | `CasperService.witnessedEpochBoundaryHash` loads the witness hash's actual reward chainlength (`CanonicalConfirmation.rewardChainlengthOf`), requires equality with the claimed chainlength and strictly above `epoch * slotsPerEpoch`, then walks the boundary. Collector and lookback builder use it; negative self-witness tests added |
| R2: the production local-floor path dropped the canonical logical epoch and witness (`LocalFloorAdvanceHook` called the epoch-less `LocalFloorService` overload) | resolved (implementation) | R4, R24, §16.3 | `LocalFloorService` gained logical-epoch + witness overloads (row source and PostgreSQL); `LocalFloorAdvanceHook` passes `finalizedEpoch` and resolves a crossing reward-tip witness for missed-slot checkpoints, deferring when none exists; real-PostgreSQL missed-slot production-path test in `SnapshotCommitmentDbTest` |
| R3: `SnapshotImportCoordinator.recover()` bound staged rows only to the COMMITTED journal, not to `completion.membershipImages()` | resolved (implementation) | R24, A.10, §16.3 | `verifyStagedRowsMatchJournal` re-validates row hashes and returns staged rows; recovery calls `validateStagedRowsMatchMembership` against the completion membership images before any discard, swap, marker or completion write; jointly stale journal+staging recovery test added |
| R4: `SnapshotFloorVerifier` rejected authentic mid-epoch `lookback:ckpt` boundary ancestors when the epoch boundary chainlength was skipped | resolved (implementation) | R24, A.9, A.10, §16.3 | Mid-epoch ckpt entries accept an authenticated boundary ancestor chainlength at or below `epoch * slotsPerEpoch` and strictly below the checkpoint; exact and missed-slot own-boundary checkpoints keep exact chainlength and hash binding; tests accept `CL - 1` and reject `CL + 1` |

### 16.20 Snapshot review R5 findings (2026-12-30)

Findings from the R5 snapshot review
(`plan/consensus-review-2026-12-30-followup3.md`, implementation commit
`9706be9d0`) are dispositioned here. Evidence, commands, exit codes and
artifact hashes are in
`plan/verification/2026-12-30-consensus-reset-review-followup3/README.md`.
This pass extends the §16.19 cross-cutting rule with the candidate-path witness
chainlength and the mid-epoch `lookback:ckpt` canonicality checks.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| R5.1: candidate-path commitment witness used the candidate beacon's declared chainlength instead of the stored reward parent's actual chain-state chainlength, so `CasperService.witnessedEpochBoundaryHash` rejected every missed-slot finalized anchor and proposal/validation deferred | resolved (implementation) | R4, A.9, §16.3 | `SnapshotCommitmentService` derives the reward parent chainlength through `CanonicalConfirmation.rewardChainlengthOf`, defers when the parent is unreadable or below a missed-slot boundary, passes the actual tip chainlength to ancestry finality and the witness, and emits a witness only when the tip strictly crosses the selected checkpoint's logical epoch boundary; `SnapshotCommitmentServiceTest` and `SnapshotCommitmentDbTest` cover the accepted and deferred cases |
| R5.2: arbitrary signed mid-epoch `lookback:ckpt` boundary chainlengths/resources were accepted (`boundaryChainlength < 0` or an all-zero boundary hash passed the upper-bound-only check) | resolved (implementation) | R24, A.9, A.10, §16.3 | `SnapshotFloorVerifier.verifyLookbackEvidence` rejects a negative mid-epoch boundary chainlength and an all-zero boundary checkpoint hash before the ancestor threshold checks; `SnapshotFloorVerifierTest.midEpochCheckpointBindsItsEpochBoundaryAncestor` covers both negative cases alongside the valid exact, mid-epoch, skipped-boundary, above-threshold and self-boundary cases |

Cross-cutting rule after R1/R4/R5: a missed-slot logical epoch claim is only
accepted when a reward-ancestry witness hash names a reward block whose actual
chain-state chainlength crosses `logicalEpoch * slotsPerEpoch` and the
canonical boundary walk from it lands on the checkpoint. On the candidate path
that actual chainlength is the stored reward parent's chain-state chainlength,
never the candidate beacon's declared chainlength; a parent that has not
crossed the boundary defers. In the authenticated `lookback:ckpt` leaf, a
checkpoint at or below its logical epoch threshold binds itself (hash and
chainlength); a mid-epoch checkpoint binds an ancestor with a non-negative
chainlength at or below the threshold and strictly below the checkpoint, with
a non-zero block hash.

R5 deliberate deferrals (tracked, not silently dropped): the earlier R1-R4
deferrals remain open (optional Phase 5 monotonic ancestry hardening and the
"when available" terminator/floor-identity cross-check); a reward parent that
exists but has no readable chainlength defers; and a parent that has not
crossed a missed-slot epoch boundary defers until a later block can witness it.

### 16.21 Snapshot review follow-up S1-S5 findings (2026-12-30)

Findings from the consensus-reset snapshot/floor review
(`plan/consensus-review-2026-12-30-followup4.md`, implementation commit
`39efc8db3`) are dispositioned here. Evidence, commands, exit codes and
artifact hashes are in
`plan/verification/2026-12-30-consensus-reset-review-followup4/README.md`.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| S1: snapshot import/recovery verified a floor against a `ChainIdentity` built from the floor itself; direct coordinator callers and `recover(Completion)` did not compare chainId/genesis/parameters/era/schema/rule or the pinned anchor against a trusted local expectation | resolved (implementation) | R24, A.10, §16.3 | Added `SnapshotImportCoordinator.ChainExpectation` (local chain identity/schema/rule/parameters/era/genesis/slots plus pinned anchor checkpoint hash/chainlength/slot/epoch). `SnapshotSyncService` builds it from config + pinned trust anchor; `SnapshotRuntimeBootstrap` derives it from local parameters/genesis + configured trust anchor; `importSnapshot` and `recover`/`recover(Completion, expectation)` fail closed without one, compare floor identity and checkpoint to it before verification, and use it as the verifier `ChainIdentity`. Negative tests cover each mismatched field, missing expectation and COMMITTED recovery refusal leaving floor/journal/staging/markers/live stores unchanged |
| S2: authenticated `lookback:ckpt`/finality evidence did not check `ckpt.justified`, `finality.highestFinalizedCheckpointHash`, or the `lookback:just` records; semantically impossible `finalized => !justified` or epoch-0 unjustified sets could pass | resolved (implementation) | R24, A.9, A.10, §16.3 | `SnapshotFloorVerifier.LookbackEvidence` now carries the checkpoint-epoch `JustEntry`, highest-finalized-epoch `CkptEntry` and its `JustEntry`; `verifyLookbackEvidence` requires each authenticated leaf exactly once, checks `finalized => justified`, epoch-0 justification, justification target/source shape, `ckpt.justified` against its `lookback:just`, and `highestFinalizedCheckpointHash` zero iff no finalized epoch and otherwise equal to the finalized boundary ckpt hash. `SnapshotFloorAssembler` collects the entries by epoch; `LookbackStateBuilder` keeps the highest-finalized boundary entry even if it lags the lookback window. Negative tests added in `SnapshotFloorVerifierTest`, `SnapshotFloorAssemblerTest` and `SnapshotImportCoordinatorTest`; all lookback fixtures updated |
| S3: `ValidatorModuleBuilder.build(..., logicalEpoch)` accepted a missed-slot `derivedEpoch + 1` claim without any witness, so a public caller could seat validators for an unproven epoch | resolved (implementation) | A.5, A.7, R24, §16.3 | Added a witness-aware `ValidatorModuleBuilder.build(..., logicalEpoch, witness)`; a missed-slot claim without a witness defers and a forged or non-landing witness defers, using `CasperService.witnessedEpochBoundaryHash`. `SnapshotComputation` threads the collector-validated witness; derived/mid-epoch behavior is unchanged. `ValidatorModuleBuilderTest` covers missing, forged self, wrong-boundary and valid witness paths |
| S4: R5 review/disposition trail was missing (no R5 review record, no plan §16.20, followup3 README lacked review record, cross-cutting rule lacked R5 details) | resolved (documentation) | §16.19, §16.20, review/evidence records | Added `plan/consensus-review-2026-12-30-followup3.md`, plan §16.20, updated `plan/verification/2026-12-30-consensus-reset-review-followup3/README.md` with review/plan links and verified artifact hashes, and updated the cross-cutting rule with R5 details |
| S5: local-floor/terminator live-identity cross-check and Phase 5 monotonic ancestry hardening remain tracked deferrals | deferred (tracked) | §16.3, R24, B16/B17 | Not changed or claimed fixed by this pass; both remain explicit deferrals in the R1-R5 verification records and here |

### 16.22 Consensus-reset snapshot review T1-T6 findings (2026-12-30)

Findings from the follow-up consensus-reset snapshot/floor/import review
(`plan/consensus-review-2026-12-30-followup5.md`, baseline commit
`151f59520`) are dispositioned here. Evidence, commands, exit codes and
artifact hashes are in
`plan/verification/2026-12-30-consensus-reset-review-followup5/README.md`.
This pass adds validation-only fail-closed checks; it changes no consensus
rule, genesis rule, production script or deployment.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| T1: `COMMITTED` recovery had no production completion source (`CompletionResolver` was `null`) | resolved (implementation) | R24, A.10, §16.21 | `SnapshotImportCoordinator.CoreJournal` gained pending-completion hooks; `importSnapshot` persists the verified completion before PREPARED/COMMITTED, recovery clears it on discard/cleanup, and `SnapfloorCoreJournal` writes/clears it with completion. Added `SnapshotCompletionRecord` codec and `SnapfloorState.pendingcompletion`; bootstrap wires the resolver from the persisted artifact. `SnapshotImportCoordinatorTest` covers configured-resolver roll-forward and fail-closed missing resolver/artifact with no mutations; `SnapfloorStateTest` covers round-trip, clear and corrupt bytes |
| T2: `SnapshotStateCollector.FloorView` and `SnapshotFeeAccounting` trusted a partially validated persisted floor | resolved (implementation) | R21, A.10, R24, §16.21 | Added `VerifiedFloorBaseline.load`: validates chainId, parameters digest, schema/rule/era, genesis, floor/membership/images/anchor/terminator bundle, missed-slot witness, and reward-chain ancestry from C to the floor; rejects floors above C or older than `W_confirmed`. Collector `FloorView`, fee accounting and canonical position baseline reads use the verified view. `SnapshotFloorVerifier.verifyStoredFloorBundle` validates the bundle. `VerifiedFloorBaselineTest` covers identity, ancestry/window, tampered image, missing artifact and missed-slot witness rejections with zero store writes |
| T3: negative `CkptEntry` boundary accepted; highest-finalized boundary, zero hashes and duplicate `ckpt`/`just` leaves unchecked | resolved (implementation) | R24, A.9, A.10, §16.21 | `LookbackCodec.CkptEntry` rejects negative `boundaryChainlength`. `SnapshotFloorVerifier` validates highest-finalized boundary range, rejects all-zero floor/anchor/terminator hashes, and rejects duplicate/non-canonical/negative `lookback:ckpt`/`lookback:just` leaves. Tests in `SnapshotFloorVerifierTest` and `LookbackCodecTest` |
| T4: `derivedEpoch + 1` floor epoch accepted without a witness/canonical-boundary proof | resolved (implementation) | R4, A.9, §16.21 | Added `SnapshotFloorVerifier.BoundaryProof` requiring either a crossing reward-ancestry witness (non-zero, strictly above boundary, not the floor hash) or an explicit operator-pinned anchor expectation. Assembler, coordinator, computation, local floor, sync and verified-floor-baseline paths thread the proof; accept/reject tests added |
| T5: bootstrap expectation and local-floor hook hardcoded era/schema/rule and disagreed with snapshot sync | resolved (implementation) | R24, A.10, §16.21 | `SnapshotRuntimeSettings` carries `eraId`, `schemaVersion`, `ruleVersion`; `SnapshotRuntimeBootstrap` derives the expectation from those settings, local parameters/genesis and the configured trust anchor, validating identity agreement. `LocalFloorAdvanceHook` gained `EraAdvancer` and passes the configured era. Bootstrap/sync parity and hook era tests added |
| T6: `plan/fresh-reset-l0-order.md` stale/unsafe (removed gates, manual reset steps, stale ORDER carry-over, missing 100B staking/bridge genesis rules) | resolved (documentation) | fresh-reset plan record | Marked §2–§8 superseded as an operating procedure with a disposition table and current sources (`helper/prod/l0-reset.md`, `helper/prod/reset-order.md`, `AGENTS.md`, `plan/staking-economics-100b.md`, `plan/staking-bridge-committee-design.md`), and called out the mandatory fixed-100B supply/staking/bridge genesis inputs. Added `plan/consensus-review-2026-12-30-followup5.md`, this section and the followup5 verification record |

Latest follow-up review (second pass, 2026-12-30) disposition:

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| Stored floor bundle verifier did not bind the stored terminator/header-chain anchor to the authenticated lookback image leaves or require the finality/checkpoint leaves | resolved (implementation) | R21, A.9, A.10, §16.22 | `SnapshotFloorVerifier.verifyStoredFloorBundle` now runs the epoch-leaf validation, requires the finality/floorterm/hdrchain and checkpoint ckpt/just leaves exactly once with non-zero value hashes, and recomputes `FloorTermEntry`/`HdrchainEntry` value hashes against the image. Coherent fixtures in `VerifiedFloorBaselineTest` cover tampered terminator/header-digest and missing required leaves with zero store writes; collector fixtures now install coherent lookback metadata |
| Non-default `schemaVersion`/`ruleVersion` settings could never match a produced/imported floor | resolved (fail-fast) | R24, A.10, §16.22 | Coverage schema is fixed by `CoverageManifest` and the rule version is committed in `NetworkParameters.consensusDigest()`. `SnapshotRuntimeSettings.validateSupportedProtocolVersions` rejects conflicting overrides; `SnapshotRuntimeBootstrap` fails closed before recovery with no writes and `LocalFloorAdvanceHook` refuses before any advancer call. Tests cover default/equal values, unsupported schema/rule rejection and a non-default `NetworkParameters` rule-version floor round trip |
| `plan/fresh-reset-l0-order.md` still had operative-looking stale gate/manual/carry-over text | resolved (documentation) | fresh-reset plan record | Rewrote the file as an explicitly historical decision record with current dispositions and pointers to `helper/prod/l0-reset.md`, `helper/prod/reset-order.md`, `AGENTS.md`, `plan/staking-economics-100b.md` and `plan/staking-bridge-committee-design.md`; removed the obsolete gate matrix/manual procedure and retired carry-over setting |
| Duplicate/non-canonical lookback-leaf tests did not reach the epoch-validation branch; corrupt `pendingcompletion` bytes untested | resolved (tests) | A.9, A.10, §16.22 | `SnapshotFloorVerifierTest` now builds coherent bundles for non-canonical/negative epoch-key rejection and asserts the specific duplicate `ckpt`/`just` epoch error through the package-private validator; `SnapfloorStateTest` covers corrupt `pendingcompletion` bytes |

Cross-cutting rule after T1-T5: a persisted floor is trusted only through
centralized fail-closed `VerifiedFloorBaseline` validation, never its
`FLAG_VERIFIED` bit alone. `COMMITTED` recovery requires a trusted chain
expectation plus a configured persisted completion or fails closed without
mutating floor/journal/staging/markers/live stores. A `derivedEpoch + 1` floor
requires an authenticated crossing witness or pinned anchor proof, and
bootstrap/hook schema/rule/era must come from the same configured values as
snapshot sync; conflicting explicit schema/rule overrides fail fast.

### 16.23 Consensus-reset snapshot review U1-U6 findings (2026-12-31)

Findings from the follow-up consensus-reset snapshot/floor/import review
(`plan/consensus-review-2026-12-31.md`, baseline commit `43539dfd3`) are
dispositioned here. Evidence, commands, exit codes and artifact hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`. Implementation
commit: `d64fe3335`; follow-up test fixture commits: `63f0e39e8`,
`9e7767729`, `1acf2d3c6` (history-window and L1 security tests now seed a
coherent verified floor baseline instead of raw floor/terminator records).
This pass is validation-only and chain-agnostic; it changes no consensus rule,
genesis rule, production script or deployment.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| U1: Serving/source validation trusted `FLAG_VERIFIED` or partial floor fields instead of `VerifiedFloorBaseline` | resolved (implementation) | R21, R24, A.10, §16.22 | `SnapshotServingSourceRebuilder`, `SnapshotRuntimeBootstrap`, `SnapshotRuntimeCoordinator` and `SnapshotCommitmentService.retainedSlotOrNull` now verify through `VerifiedFloorBaseline` with locally expected params/genesis/era and clear serving without writes on refusal. `SnapshotRuntimeService`/`SnapshotRuntimeCoordinator` accept configured era and bootstrap propagates it; retained-slot resolution has an era-aware overload. Tests cover coherent acceptance, era isolation, tampered identity, missing evidence and zero writes |
| U2: Snapshot commitment production hardcoded era 0 in provider, cache key, default selector retained-slot lookup and root-cache persistence | resolved (implementation) | R4, R12, R13, §16.22 | `SnapshotCommitmentService` provider gained an era-aware overload (legacy providers fail closed for non-default eras); configured era is threaded into cache keys, retained-slot baseline lookups and PostgreSQL computation. `SnapshotRootCache.snapshotCommitment` includes era in the cache key, persisted lookup and computation. Tests cover provider era propagation, era-isolated cache entries, legacy provider refusal, negative-era validation and root-cache key separation |
| U3: Live floor verification lacked authenticated `lookback:hdrchain` binding, singleton key canonicality and persisted floor evidence for restart re-verification | resolved (implementation) | R21, A.9, A.10, §16.22 | `SnapshotFloorVerifier.LookbackEvidence` carries `hdrchain`; live verify binds anchor chainlength/digest and requires the authenticated leaf. `verifyLookbackEpochLeaves` rejects non-empty singleton keys for finality/hdrchain/floorterm. `SnapshotCompletionRecord` v2 encodes hdrchain (legacy v1 decodes and fails closed at live verification), `SnapfloorState`/`SnapfloorCoreJournal` persist `floorevidence` atomically with completion, and `VerifiedFloorBaseline` requires evidence matching the stored bundle. Tests cover missing/mismatched hdrchain, singleton keys, v1/v2 round-trips, missing/corrupt/mismatched evidence and duplicate/non-canonical leaves |
| U4: Refused import poisoned coordinator chain expectation/slots before preconditions and durable COMMITTED | resolved (implementation) | R24, A.10, §16.22 | `SnapshotImportCoordinator.importSnapshot` adopts `slotsPerEpoch`/`expectation` only after all preconditions and durable PREPARED/COMMITTED journal writes. Tests refuse a lower floor and a mismatched expectation, assert no staging/journal/floor mutation and unchanged expectation/slots, then verify `COMMITTED` recovery without explicit expectation fails closed while an accepted import adopts its expectation |
| U5: Local missed-slot floor lacked a store-verified boundary witness check before writes | resolved (implementation) | R4, A.9, R24, §16.22 | `LocalFloorService.verifyLocalBoundaryProof` rejects missing/pinned/self witnesses, resolves the actual reward-chain chainlength and requires the canonical `CasperService.witnessedEpochBoundaryHash` walk to land on the floor checkpoint before any marker/journal/floor write. Tests cover canonical acceptance and missing/pinned/self/forged/non-crossing/wrong-ancestry refusal with zero writes |
| U6: `AncestryCheckpointIndex.loadFloor` could use a stale/orphan terminator and resolved slots without local parameters | resolved (implementation) | R17, R21, R24, §16.22 | `loadFloor` returns only the terminator belonging to the current verified floor baseline, validates canonical rules including authenticated lookback binding, returns null for stale/orphan terminators, fails closed on mismatch/corruption and resolves slots from local `NetworkParameters`. Tests cover orphan/stale shortcut refusal, missing current floor, tampered finality/digest/rows and canonical loading |

Cross-cutting rule after U1-U6: every persisted-floor consumer compares the
floor with local chain identity/era through the centralized fail-closed
`VerifiedFloorBaseline`, including the persisted completion evidence, and
refuses with zero writes. Snapshot commitment production threads the
configured era through provider, cache, persisted lookup and computation.
Local missed-slot floors require a non-pinned, non-self crossing witness whose
canonical store walk lands on the floor checkpoint, and import expectations
are adopted only once an import is durably accepted.

Compatibility: node-local floors written before this pass lack
`snapfloor/floorevidence` and now fail closed at baseline load. This is
intended; applying the build to an existing chain requires explicit operator
confirmation (re-seeding or re-importing a verified floor) and was not
performed in this pass.

### 16.24 Consensus-reset follow-up review findings F1-F2 (2026-12-31)

Findings from the post-U1-U6 review of the consensus-reset tree are
dispositioned here. Evidence and artifact hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`; review record
is `plan/consensus-review-2026-12-31.md`. Implementation commit: `ab8560c5e`
(`fix(snapshot): thread configured era into floor terminator reads`). This
pass is validation/refusal-only and chain-agnostic; it changes no consensus
rule, genesis rule, production script or deployment.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| F1: `AncestryCheckpointIndex.loadFloor` hardcoded era `0L`, so an era-N chain threw in finality/fold/lookback/window-pruner reads | resolved (implementation) | R17, R21, R24, §16.23 | `loadFloor` gained explicit `expectedEraId` (and nullable no-era) overloads: explicit mismatch fails closed, no established era ignores a non-default-era terminator and returns `null` so the deterministic walk remains the fallback, era-0 behavior unchanged. Configured era is threaded through `CasperService.finalityOnAncestry`, `AncestryFold.walk`/derive, `LookbackStateBuilder.build`, `HistoryWindowPruner.pruneFinalizedWindow`, `SnapshotComputation`, `SnapshotStateCollector`, `SnapshotCanonicalPosRules` and `SnapshotFeeAccounting`. Tests cover era-7 loader/finality/fold acceptance, mismatch refusal, unknown-era fallback and era-0 regression, plus era-7 pruner coverage/deferral |
| F2: A refused `SnapshotRuntimeBootstrap.rebuildServingFromFloor` left a previously installed serving source/advertisement and cached rebuild artifacts in place | resolved (implementation) | R24, R26, §16.23 | Every rebuild refusal path and the public hook's absence/error paths now call `clearServingOnRefusal`, dropping `cachedServingSource`/`cachedFloorEncoding` and invoking `runtimeService.onFloorCleared()` with zero store writes. `SnapshotRuntimeBootstrapTest.explicitRebuildRefusalClearsPreviouslyInstalledServingWithoutWrites` installs serving, tampers the floor, and asserts `false`, no advertisement, one clear hook call and zero writes |

Cross-cutting rule addition after F1-F2: every floor-terminator consumer
passes the locally configured snapshot era through the verified floor
baseline; an explicit mismatch fails closed, and a caller with no established
era leaves a non-default-era terminator unused (deterministic walk fallback,
never a transient throw into finality reads). A serving rebuild refusal
always clears the installed serving source/advertisement and cached rebuild
artifacts with no writes.

### 16.25 Consensus-reset follow-up review findings G1-G2 (2026-12-31)

Follow-up findings from the post-F1-F2 review of the consensus-reset tree are
dispositioned here. Evidence and artifact hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`; review record
is `plan/consensus-review-2026-12-31.md`. Implementation commit: `a849f6b63`
(`fix(snapshot): thread configured era into finality anchors and pruner
callers`). This pass changes no consensus rule, genesis rule, production
script, image or chain reset.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| G1: Finality-anchor wrappers (`CasperService.finalizedAnchorOnAncestry` Block/hash forms and `finalizedAnchorOnAncestryBelow`) lacked the configured-era overload, and the commitment default provider / collector randao singleton did not pass it, so era-N floors were ignored on pruned stores | resolved (implementation) | R17, R20, R24, A.7, §16.24 | Added `long` and nullable `Long` `expectedEraId` overloads with `loadFloor` semantics (explicit mismatch fails closed; `null` keeps the deterministic-walk fallback). `SnapshotCommitmentService.defaultAncestryProvider` passes the configured era to both the anchor read and `retainedSlotOrNull`; `SnapshotStateCollector.produceCanonicalSingletons` passes `ctx.eraId`. `AncestryCheckpointIndex.loadFloorBaseline` exposes the verified baseline, `VerifiedFloorBaseline` exposes the authenticated lookback finality anchor, and pruned-store anchors resolve from that evidence without pre-floor block/branchfact reads; era 0 is unchanged. Tests: `CasperServiceFinalizedAnchorEraTest`, `SnapshotStateCollectorTest#eraNVerifiedFloorProducesRandaoFinalitySingletonWithoutDeferral` |
| G2: Production `HistoryWindowPruner` callers (`BlockPruneService`, `BlockStoreService`) used the no-era overload, so an era-N verified floor terminator could not cover the brfact window | resolved (implementation) | R20, R15, §16.24 | Both callers accept an optional `SnapshotRuntimeSettings` injection (era 0 when absent) and pass its configured era into `HistoryWindowPruner.pruneFinalizedWindow`; `BlockPruneService.pruneFinalizedWindow` is the helper used by the scheduled pass. Test: `HistoryWindowPrunerProductionEraTest` (era-7 deletion through both production callers, era-0 and absent-settings deferral with no deletion) |

Cross-cutting rule addition after G1-G2: a finalized anchor read on a pruned
store uses the authenticated `lookback:finality` fact of the current verified
floor for the floor's highest finalized epoch rather than reading pre-floor
blocks or branch facts, and every production window-pruner caller passes the
locally configured snapshot era. An explicit era mismatch still fails closed;
no established era never trusts a non-default-era floor.

### 16.26 Consensus-reset follow-up review finding H1 (2026-12-31)

The post-G1-G2 review finding is dispositioned here. Evidence and artifact
hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`; review record
is `plan/consensus-review-2026-12-31.md`. Implementation commit: `bde091125`
(`fix(snapshot): resolve pruner finalized checkpoint with configured era`).
This pass changes no consensus rule, genesis rule, production script, image or
chain reset, and adds no consensus activation epoch.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| H1: Production `HistoryWindowPruner` callers (`BlockPruneService.prune`, `BlockStoreService.cleanUpDo`) still resolved the finalized checkpoint through the no-era `CasperService.getLastFinalizedCheckpoint(BlockStoreInterface)`; on an era-N snapshot-imported store with no pre-floor bodies the no-era finality walk failed incomplete before the era-aware pruner ran, and the mocked-`CasperService` production test did not exercise that path | resolved (implementation) | R17, R20, R15, §16.25 | Added era-aware `CasperService.getLastFinalizedCheckpoint` overloads taking an explicit `expectedEraId` (plus explicit local params/slots) and delegating to the era-aware `finalizedAnchorOnAncestry`; both production callers pass the configured snapshot era (default 0) and `BlockStoreService.cleanUpDo` defers on `TransientCheckException`. `AncestryCheckpointIndex.loadCurrentFloorBaseline` loads and verifies the current floor at its own checkpoint, and `HistoryWindowPruner` accepts a below-floor finalized anchor as brfact coverage only when it exactly matches that verified floor's authenticated `lookback:finality` boundary hash and chainlength. `HistoryWindowPrunerProductionEraTest` uses a real `CasperService` over an era-N `VerifiedFloorFixture` store with no pre-floor bodies and asserts era-N deletion through both callers, era-0/absent-settings deferral, and unchanged era-0 floor behavior. |

Cross-cutting rule addition after H1: every production window-pruner caller
resolves the finalized checkpoint with the locally configured snapshot era, and
a finalized anchor below the verified floor is accepted as brfact cleanup
coverage only through the current `VerifiedFloorBaseline` and an exact match to
its authenticated `lookback:finality` boundary hash and chainlength.

### 16.27 Consensus-reset review findings C1-C8 (2026-12-31)

Follow-up review findings C1-C8 on the `consensus-reset` tree (including the
uncommitted I1/I2 work) are dispositioned here. Evidence, commands and artifact
hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`; review record
is `plan/consensus-review-2026-12-31.md`. C1 is intentionally **not**
implemented: both candidate designs change block acceptance and require
explicit user approval before any code is written. C2-C8 are validation/
fail-closed fixes in chain-agnostic `bigt-ai-servercore`; no production reset,
upgrade, deployment, image push or chain re-cut was performed.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| C1 (I3): a snapshot-imported floor terminates live history at the `W_confirmed` window while withdrawal delay is longer; an imported validator can decide with a short history | **OPEN: design decision required** | R15, R18, §16.27, `plan/consensus-review-2026-12-31.md` I3 | Both candidates are block-acceptance-affecting and need explicit user approval: (a) seed pre-window stake generations, exits/slashes and receiver release state into the live fold from authenticated `VerifiedFloorBaseline` membership images plus canonical transitions above the floor; or (b) gate imported nodes out of validation/attestation/proposal until the floor is at least one withdrawal delay old (with a defined observable condition and runbook). No approved code remains for C1: the unapproved preliminary seeding (`ImportedStakeHistory`, `Fold.seeded`, import-completion seeding and seeded-checkpoint acceptance) added during the C2-C8 pass was removed in `6deeb536f`; import completion writes no `fold_<C>` and a snapshot-imported floor defers for live consensus reads. Do not run a snapshot-imported node as a validator until this is resolved |
| C2: a floor-window fold was persisted as a cumulative checkpoint (`historyStart == 0`) and `ensureSnapshot` wrote it into `fold_*` | resolved (implementation) | R15, R17, A.7, §16.27 | `AncestryFold.fromFloor` records `historyStart = max(0, floor.chainlength - W_confirmed(slots))`; `AncestryCheckpointIndex.ensureSnapshot` skips persisting any fold with `historyStart > 0` and returns whether a cumulative snapshot exists; `Fold` has no seeded mode and its `usableForLiveConsensus()` requires `historyStart == 0`. Tests: `snapshotImportedFloorDoesNotUseOrPersistAWindowedFold`, `snapshotImportDoesNotSeedPreWindowHistory`, `snapshotImportCompletionDoesNotSeedAStakeHistoryFold` |
| C3: live walk trusted a shortened persisted `fold_*` checkpoint | resolved (implementation) | R15, R17, §16.27 | For live reads (`endAtFloor == false`) `checkpointFold` ignores any checkpoint not `usableForLiveConsensus()` (every `historyStart > 0` row), and the same shared predicate is used by `DatabaseFullBlockStore` active-set ancestry, `HistoryWindowPruner` brfact coverage and `CasperService` finality scans. `recordConfirmedBeacon` no longer writes a dangling index pointer when `ensureSnapshot` refuses. Pre-fix shortened `fold_*` rows are ignored, not trusted; an operator rebuild from full history remains required. Tests: `shortenedPersistedCheckpointIsIgnoredByLiveWalk`, `localFloorDoesNotHideStakeHistoryBelowItsWindow`, `shortenedFoldDoesNotAuthorizeBrfactCleanup`, `shortenedFoldDoesNotChangeActiveSetMembership` |
| C4: `completeHistoryBelow` accepted any lower checkpoint and a local floor with missing lower history silently fell back to the window; snapshot-root floor identity was read raw | resolved (implementation) | R15, R17, R21, §16.27 | A local `FLOOR_SOURCE_LOCAL` floor continues below only when the lower checkpoint is cumulative (`historyStart == 0`); missing/pruned lower block throws `PrunedAncestryException`, unreadable/missing history throws `TransientCheckException` (no window fallback). Snapshot-root `floorAtOrBelow` verifies the floor through era-aware `AncestryCheckpointIndex.loadCurrentFloorBaseline` instead of raw `SnapfloorState.loadFloor()`. A snapshot-imported floor without an approved live history defers. Tests: `floorWithoutLowerHistoryDefersAndSnapshotRootKeepsTheWindow`, `unreadableLowerHistoryDefersInsteadOfFallingBackToTheWindow`, `snapshotRootDoesNotTrustAnUnverifiedFloor` |
| C5: `BranchIssuance` trusted the node-local issuance index on imported windows | resolved (implementation) | R10, R21, §16.27 | No local-index decision on a windowed fold: every non-confirmed local issuer is resolved through authenticated `tokens` floor membership regardless of whether the issuer block row is present (late replay), and a missing local index row is resolved by scanning the authenticated floor `token` module image (unique match, proven absence, or defer when the member row is unreadable/missing/ambiguous). Membership/baseline absence or mismatch defers. Tests: `BranchIssuanceFloorMembershipTest` (sibling absent defers; member accepted with/without local block; missing local index resolves; proven absence allows; unreadable row defers; mismatched token defers; public live path defers on imported floor) |
| C6: configured snapshot era was not threaded into live `AncestryFold.walk`/branch-fold call sites | resolved (implementation) | R17, R24, §16.27 | `AncestryFold.walk` gained explicit `Long`/`long` era overloads and resolves the store-configured era through `AncestryCheckpointIndex.resolveExpectedEraId` (explicit wins, negative rejected, `null` falls to `store.snapshotExpectedEraId()`, unsupported fixture stores fall back to `null`, other runtime errors defer). `BlockStoreInterface` gained `snapshotExpectedEraId()`; `DatabaseFullBlockStoreBase` stores it; `StoreService` copies the configured `SnapshotRuntimeSettings` era onto every created store, so `StakeService.branchFold`, `SlotService`, `CasperService`, `DatabaseFullBlockStore`, `AncestryCheckpointIndex.ensureSnapshot` and the live `walk` call sites inherit it. Explicit/configured mismatch fails closed; era 0/unknown behavior is unchanged. Tests: `storeConfiguredEraIsThreadedIntoLiveFoldAndEnsureSnapshot`, `slotServiceSeatBasisWalkUsesStoreConfiguredEra`, `storeConfiguredEraIsUsedByNoEraLiveFinalityAndMismatchFailsClosed`, `StoreServiceFactoryTest` (configured era copied/absent unset), `DatabaseFullBlockStoreFloorEraDbTest` (era-7 accepted, mismatch fails, era-0 unchanged on the real store live path) |
| C7: Kafka pre-floor skip used an unverified header claim and over-broad floor check | resolved (implementation) | R9, §16.27 | `BlockService.isPreFloorKafkaRecord` now suppresses only when the marker decision is not the replay fallback, the marker is valid with a positive floor chainlength and the record partition is explicitly bound (`offsetFor(partition) != null`), and the block has a known position strictly below the floor (`0 <= lastMiningRewardBlock < marker.floorChainlength()`). Equality is retained (`a beacon at the floor` or a non-beacon container built on the floor is stored), an unbound partition falls through to the persisted prune-floor replay guard, and unknown positions never suppress. Tests: `BlockServiceKafkaMarkerTest` (below-floor beacon incl. late replay suppressed; non-beacon on floor processed; floor+1 processed; unbound partition processed; unknown chainlength processed) |
| C8: `completeHistoryBelow` accepted `getRewardChainLength(cursor) == 0` as genesis without the `walkFacts` confirmed-genesis criterion | resolved (implementation) | R15, §16.27 | `completeHistoryBelow` now requires `getRewardChainLength == 0` **and** `CanonicalConfirmation.isConfirmed(cursor, store, 0L)` before ending without a genesis block, matching `walkFacts`; otherwise it defers. The lower-history verdict is not cached (a floor advance or a late confirmation invalidates it; the cumulative checkpoint is at most one stride away), noted here as a deliberate cost trade-off. Covered by `AncestryFoldFloorHistoryTest` local-floor history tests |

Compatibility after C2-C8: a node that already ran with
`snapshot.localFloorAdvanceEnabled=true` before this fix may hold shortened
`ancckpt/fold_*` rows (including rows written by the removed preliminary
seeded fold). The live walk now ignores them, but they are
not repaired in place; rebuild such a node from full history before validating.
Applying this build to any existing chain's node-local floor state still
requires explicit operator confirmation (see U3 compatibility note). C1 remains
the one open block-acceptance-affecting item and needs the user's design
selection before implementation.

### 16.28 Consensus-reset review follow-up on C1-C8 fixes (2026-12-31)

A read-only review of the C1-C8 implementation found six follow-up issues
(K1-K6); all are dispositioned here in commit `6deeb536f`
(`fix(consensus): tighten floor-history live reads and issuance membership`).
Evidence, commands, counts and artifact hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`; review record
is `plan/consensus-review-2026-12-31.md`. This pass is validation/fail-closed
and chain-agnostic; no L0 deployment/consensus rule, genesis rule, production
script, image, chain reset or new activation epoch was added.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| K1 (C1/I3): unapproved imported stake-history seeding was implemented in the tree while C1 was documented open; import completion wrote `fold_<C>` and live `checkpointFold` accepted seeded windowed checkpoints | resolved by removal (C1 still open) | R15, R18, §16.27, §16.28 | Removed `ImportedStakeHistory`, the `SnapfloorCoreJournal` completion call, `Fold.seeded` and all seeded-checkpoint acceptance. Import completion writes only the verified floor terminator; a snapshot-imported floor defers for live consensus reads. `LocalFloorServiceTest.snapshotImportCompletionDoesNotSeedAStakeHistoryFold` drives `SnapfloorCoreJournal.writeCompletion` and asserts no `fold_<C>`; `AncestryFoldFloorHistoryTest.snapshotImportedFloorDoesNotUseOrPersistAWindowedFold` proves a legacy seeded-looking `W|start|1` fold is neither used nor persisted. C1 remains open pending user design approval |
| K2 (C5): imported issuance still fell through to `null` when the local issuer block row was present, and never consulted floor membership when the local index was missing | resolved (implementation) | R10, R21, §16.28 | `BranchIssuance.resolveIssuer`/`importedIssuer` decide below-window only from the fold window (`historyStart > 0`) and authenticated floor `tokens` membership, never from local block absence. Every non-confirmed local issuer resolves through membership; a missing local index scans the authenticated floor `token` image for the unique matching token row, allows proven absence, and defers on unreadable/missing/ambiguous membership. Tests: `BranchIssuanceFloorMembershipTest` (7 tests including issuer block present, missing local index, proven absence, unreadable row, mismatched row, public live deferral) |
| K3 (C3): `DatabaseFullBlockStore`, `HistoryWindowPruner` and `CasperService` still trusted any shortened `ancckpt/fold_*`; `recordConfirmedBeacon` left a dangling index pointer when `ensureSnapshot` refused | resolved (implementation) | R15, R17, A.7, §16.28 | One shared predicate `AncestryCheckpointIndex.Fold.usableForLiveConsensus()` (`historyStart == 0`) is used by live `checkpointFold`, the active-set ancestry shortcut, brfact pruning coverage and finality scans. `ensureSnapshot` returns whether a cumulative checkpoint is stored; `recordConfirmedBeacon` only points at it and does not propagate unusable parent pointers. Tests: `HistoryWindowPruneUnitTest.shortenedFoldDoesNotAuthorizeBrfactCleanup`, `FoldLedgerEquivalenceTwoStoreDbTest.shortenedFoldDoesNotChangeActiveSetMembership`, `AncestryFoldFloorHistoryTest.shortenedPersistedCheckpointIsIgnoredByLiveWalk` |
| K4 (ImportedStakeHistory): unapproved seeding trusted pre-window `pos_state` rows without proving confirming-beacon ancestry and validated only deposit rows | resolved by removal | R15, R21, §16.28 | Moot after K1 removed `ImportedStakeHistory`; no imported pre-window lifecycle is trusted or derived. Imported issuance uses only the authenticated floor `tokens` image (K2); live stake history defers until an approved C1 design adds row-level ancestry proofs |
| K5 (C6 tests): no test proved `StoreService` copies the configured snapshot era onto created stores, and no era-7/era-0 test covered the `DatabaseFullBlockStore` live path | resolved (implementation/tests) | R17, R24, §16.28 | `StoreServiceFactoryTest` verifies the configured era is copied onto a created `DatabaseFullBlockStoreBase` and absent settings leave it null. `DatabaseFullBlockStoreFloorEraDbTest` (real PostgreSQL) accepts an era-7 verified floor with no pre-floor bodies on `getActiveStakeDepositsOnAncestryForValidation`, fails closed on an era mismatch, and keeps era-0/no-era behavior unchanged |
| K6 (verification evidence): full-reactor `mvn -B verify` was missing, no commit or commit-bound hashes existed, and the targeted test count was inconsistent | resolved (evidence) | §16.28, `plan/verification/2026-12-31-consensus-reset-review/README.md` | Full `mvn -B verify` with PostgreSQL, all-module package, layer guard and `git diff --check` run on commit `6deeb536f`; results, shared commit and SHA-256 hashes are recorded in the README with corrected per-class test counts |

### 16.29 Consensus-reset review findings CR-1 to CR-4 (2026-12-31)

A read-only review of the consensus-reset tree after `5663f48ec` found four
critic classes. CR-2 and CR-3 are validation/fail-closed fixes implemented in
commit `701bef813` (`fix(consensus): require fold completeness proof and verify
imported token rows`), with bridge fold fixtures updated in follow-up
`c4ccbc706` (`test(bridge): update fold fixtures to proven V2 format`);
evidence, commands, per-class counts and commit-bound
hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`, and the review
record is `plan/consensus-review-2026-12-31.md`. CR-1 and CR-4 change block
acceptance / validator eligibility and require an explicit user choice between
design Option A (authenticated pre-window seeding) and Option B (imported
validator exclusion gate with an observable reason); no code for either was
added in this pass. No L0 deployment/consensus rule, genesis rule, activation
epoch, production script, image, chain reset or unrelated working-tree change
was introduced.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| CR-1 (C1/I3): a snapshot-imported floor has no live stake history below its `W_confirmed` window, while other consensus paths can still proceed from local tables | **OPEN: design decision required** | R15, R18, §16.27, §16.29 | Both candidate designs change block acceptance and need explicit user approval: (A) seed pre-window generations/exits/slashes/release state from `VerifiedFloorBaseline` plus canonical above-floor transitions with row-level ancestry proofs, or (B) gate imported-floor nodes out of validation/attestation/proposal until the approved threshold with a deterministic observable refusal. No approval was received, so no CR-1 code, activation epoch or legacy fallback was added. Existing deferral of live consensus reads on an imported floor remains |
| CR-4: no observable runtime status or operator enforcement for imported-floor validator exclusion | **OPEN: design decision required** | §16.27, §16.29 | Delivered with CR-1 Option B; held with CR-1 pending the same user design approval |
| CR-2: legacy windowed `ancckpt/fold_*` rows written before the `W|` marker (or any pre-fix cumulative-shaped row with no proof) were trusted as complete live checkpoints | resolved (implementation) | R15, R17, A.7, §16.29 | `AncestryCheckpointIndex.Fold` now carries an explicit `completeHistory` proof; `saveFold` writes format `V|2` with a `G|1` completeness line only for a fold proven complete from genesis/a proven cumulative checkpoint; `load` parses `V|1` as unproven and ignores `G|` outside `V|2`; `usableForLiveConsensus()` requires `completeHistory && historyStart == 0`. `AncestryFold` tracks proof through walks (`fromFloor` never sets it) and `ensureSnapshot` refuses any fold without proof. Live `checkpointFold` (including snapshot-root reads), `DatabaseFullBlockStore` active-set ancestry, `HistoryWindowPruner` coverage and `CasperService.finalityOnAncestry` all consume the same predicate. Compatibility: every pre-fix `V|1` `fold_*` row is ignored for live consensus; rebuild from full history if a node holds one. Tests: `legacyWindowedFoldWithoutCompletenessProofIsIgnoredByLiveWalk`, `completeCumulativeFoldCarriesCompletenessProof`, `ensureSnapshotDoesNotWriteCompletenessProofForWindowedFold`, `legacyWindowedFoldWithoutCompletenessProofIsIgnoredByFinalityScan`, `legacyWindowedFoldWithoutCompletenessProofDoesNotAuthorizeBrfactCleanup`, plus the active-set legacy check in `FoldLedgerEquivalenceTwoStoreDbTest`; existing shortened-fold tests still pass |
| CR-3: `BranchIssuance` downgraded every floor-membership/read/mismatch failure into "not a member" and never compared the local token row canonical value hash with the authenticated floor image | resolved (implementation) | R10, R21, §16.29 | `authenticatedFloorMember` returns an explicit `MEMBER`/`NOT_MEMBER` result; only proven key absence is `NOT_MEMBER`, while unreadable baseline/module/row, local index/row disagreement, identity mismatch and value-hash mismatch propagate as `TransientCheckException`. Local canonical `tokens` rows are read through the `SnapshotStateRowSource` capability (PostgreSQL production path uses the store connection) and accepted only when their A.1 leaf value hash equals the authenticated image value; the identity is decoded from that proven row. The indexed candidate loop continues past a genuine non-member sibling into the authenticated floor scan, never swallowing other errors. Tests: `BranchIssuanceFloorMembershipTest` (11 tests, including `missingLocalIndexWithMismatchedFloorMemberDefers`, `missingLocalIndexWithUnreadableFloorMemberDefers`, `floorImageValueHashMismatchDefers`, `siblingNotMemberFallsThroughToAuthenticatedFloorScan`) |

### 16.30 CR-1/CR-4 imported-floor decision brief (2026-12-31)

CR-1 and CR-4 are still the only open items from the CR-1 to CR-4 review. No
CR-1/CR-4 code, gate, activation epoch or fold format change was added in this
pass. This section is the decision brief the operator needs to answer with one
word (A or B); nothing below is implemented.

Independent re-verification at `683f0a4f4` (no code change): `mvn -q
-DskipTests package` exit 0; the CR-2/CR-3 classes plus the floor-era and
pruner DB classes re-run against PostgreSQL (`DB_PORT=55432`) as 52 tests, 0
failures, 0 errors, 0 skipped; `helper/check-layer-deps.sh` OK; `git diff
--check` clean. The only `V|1` literal left in main code is the legacy-reject
branch in `AncestryCheckpointIndex.load`. CR-1/CR-4 do not block CR-2/CR-3.

**Current enforced state (both options change it).** A node whose verified
floor is `FLOOR_SOURCE_SNAPSHOT` has no live history below
`checkpointChainlength - W_CONFIRMED`, while the consensus lookback that matters
is the withdrawal/lease horizon:

- own window `SnapshotConstants.W_CONFIRMED = 4688` chainlengths
  (`W_EPOCH = 15`, `W_SLOT = 120` at the 8-slot pin);
- `StakeService.WITHDRAWAL_DELAY_SLOTS = 8192` slots, derived per network as
  `withdrawalDelayEpochs(slotsPerEpoch) = ceil(8192 / slotsPerEpoch)` (256
  epochs at 32 slots/epoch); `StakeWeights.SEAT_LEASE_EPOCHS = 256`.

Today the exclusion is incidental, not a decision. On an imported floor
`AncestryFold.walk` defers (`TransientCheckException`), so
`SlotService.selectionValidators` -> `ValidatorDutyService.performDuty` throws
on every slot tick; `SlotTickService.tick` logs a warning only on the first
consecutive failure, then backs off and logs at debug. `isCurrentBlockBuilder()`
swallows the same exception and returns `false` silently. There is no
deterministic reason, counter or status surface: that is CR-4. Because the
deferral is an exception raised inside read paths rather than an eligibility
decision, the reviewed CR-1 concern (other consensus paths can still proceed
from local tables) is not excluded by construction.

**Option A — authenticated pre-window seeding.** Rebuild the live fold for
`(floor.chainlength - W_CONFIRMED, floor.chainlength]` stake generations, exits,
slashes and receiver release state from the authenticated
`VerifiedFloorBaseline` membership images plus canonical above-floor
transitions, with a per-row ancestry proof, and let live `AncestryFold.walk`
continue through that seeded segment.

- Touches: `VerifiedFloorBaseline` (expose authenticated pre-window membership),
  a new seeded provenance mode in `AncestryCheckpointIndex.Fold`/`AncestryFold`,
  the `usableForLiveConsensus()`/completeness proof, `ensureSnapshot`
  persistence format (next `V|` bump), and every consumer of the live fold
  (active set, withdrawals, slashing, issuance, finality).
- Risk: the seeded fold must be bit-identical to the derivation a full-history
  node computes over the same interval, or the imported node forks. This is the
  path attempted and removed in K1/K4 (unapproved, and trusted pre-window
  `pos_state` rows without confirming-beacon ancestry). It needs equality tests
  against a full walk, golden vectors, and a fresh re-review of the whole fold
  format.
- Cost: large. No validator downtime once landed.

**Option B — imported-floor validator exclusion gate with observable refusal.**
Add one deterministic eligibility predicate, computed from local
`NetworkParameters` and the current verified floor only: duty (propose,
attest, block building) is refused while the floor is
`FLOOR_SOURCE_SNAPSHOT` and
`currentEpoch < floor.checkpointEpoch + withdrawalDelayEpochs(slotsPerEpoch)`
(equivalently the max lookback used by any live consensus read, currently 256
epochs from the withdrawal delay and seat lease). Once the floor is that old,
the node's own window and every lookback it needs are covered by blocks it has
itself, and duty resumes without a restart.

- Touches: `ValidatorDutyService.performDuty` (before
  `selectionValidators`/signing) and `isCurrentBlockBuilder()`, plus the beacon
  proposal path and an optional `SnapshotLiveReadiness.SIGNING` probe.
- Observable surface: a single reason string naming
  `floorSource`, `floor.checkpointEpoch`, `currentEpoch`, the required epoch
  and the remaining epochs, a monotonic refusal counter (mirroring
  `ConsensusHistoryPreflightPolicy`'s `AtomicLong` counters), a
  warn-once-then-debug log, and a startup log line so an operator sees "this
  node is an imported-floor follower, validator duty blocked until epoch N".
- Risk: validator eligibility only, and only on nodes holding a
  snapshot-imported floor. Full-history nodes, local-floor
  (`FLOOR_SOURCE_LOCAL`) nodes and `snapshot.enabled=false` are unchanged; no
  fold format, block acceptance rule, genesis rule or activation epoch changes.
  An imported node still follows the chain and cannot sign until it qualifies.
  Threshold must be the maximum consensus lookback (re-confirm 256 epochs
  before hard-coding), and an unreadable floor must fail closed (refuse duty),
  not assume eligibility.
- Cost: small, with unit tests for the predicate (young imported floor, old
  imported floor, local floor, no floor, unreadable floor, era mismatch) and a
  duty/builder test asserting no signature plus the counter/log.

**Recommendation: Option B first.** It is the only one that closes CR-1 and CR-4
without adding a second consensus-visible history representation that must be
proven equal to the full walk, and it is strictly fail-closed for the node that
holds the imported floor. Option A is the right answer only if imported nodes
must validate immediately (validator set too small to wait 256 epochs, timing
constraints). Both remain unapproved; the interim operational rule stands: do
not run a snapshot-imported node as a validator.

### 16.31 CR-1/CR-4 Option B implementation (2026-12-31)

The operator selected Option B on 2026-12-31 (imported-floor validator
exclusion gate with an observable refusal). This section records the
implementation; the §16.30 brief above is kept as the decision record.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| CR-1 (C1/I3): a snapshot-imported floor has no live stake history below its `W_confirmed` window | resolved for validator eligibility (Option B) | §16.30, §16.31 | `ImportedFloorValidatorGate` refuses propose/attest/block-building on a `FLOOR_SOURCE_SNAPSHOT` node until its chain epoch reaches `floor.checkpointEpoch + StakeService.withdrawalDelayEpochs(slotsPerEpoch)`. No block acceptance rule, genesis rule, activation epoch, fold format or storage schema changed; follower reads keep the existing fail-closed deferral |
| CR-4: no observable runtime status or operator enforcement for the imported-floor validator exclusion | resolved (implementation) | §16.30, §16.31 | Deterministic reason string on every decision, monotonic `refusalCount()`/`allowanceCount()`, `lastDecision()`/`lastRefusalReason()`, one WARN on a refused state change and one INFO when the gate opens, and the L0 `getValidatorKey` diagnostic carries `validatorDutyAllowed`/`validatorDutyGateReason`/`validatorDutyGateRefusalCount` |

**Predicate** (`bigt-ai-servercore`,
`net.bigtai.server.service.ImportedFloorValidatorGate`). One read-only
evaluation, computed from local parameters and the current verified floor,
that never throws (every unreadable/unverified state is a REFUSE):

- ALLOW when the store exposes no snapshot floor capability
  (`UnsupportedOperationException` on the floor read), has no persisted floor,
  or holds a `FLOOR_SOURCE_LOCAL` floor. These are the unchanged nodes: full
  history, local floors and `snapshot.enabled=false`.
- For a `FLOOR_SOURCE_SNAPSHOT` floor: load the current floor through
  `AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch,
  eraId)` (the centralized fail-closed `VerifiedFloorBaseline`: chain identity,
  parameters digest, schema/rule version, era, genesis, membership plus module
  images, durable header-chain anchor, `floor_<C>` terminator and persisted
  completion evidence). Any verification failure, missing baseline or
  unreadable `snapfloor` state REFUSES.
- Then compare `SlotService.currentChainEpoch(store, slotsPerEpoch)` with
  `floor.checkpointEpoch + StakeService.withdrawalDelayEpochs(slotsPerEpoch)`.
  The threshold is the deepest live consensus lookback: `WITHDRAWAL_DELAY_SLOTS
  = 8192` (`256` epochs at 32 slots/epoch) and `SEAT_LEASE_EPOCHS = 256`
  against the fold window's `W_EPOCH = 15`. REFUSE while the chain epoch is
  short (the reason names the floor epoch, the chain epoch, the required epoch
  and the shortfall); ALLOW at or after it, because the node's own blocks then
  cover every lookback it needs. An unreadable chain epoch also REFUSES.

**Enforcement** (`ValidatorDutyService`):

- `performDuty`: the gate runs before `SlotService.selectionValidators`,
  proposer election and any signature (`recordProposed`/`proposeBeaconBlock`/
  `attest`). A refusal consumes the slot like the warmup skip (one evaluation
  and one counter increment per slot, no retry storm and no backoff), so
  `SlotTickService` no longer sees a `TransientCheckException` from
  `selectionValidators` every tick.
- `isCurrentBlockBuilder()`: same predicate before slot/proposer election, so
  both beacon proposals (reachable only through `performDuty`) and non-beacon
  batch building (`BlockBatchService.builderGateWithWarmup`) are refused.
- The gate is read-only in every branch; no store write, marker, journal or
  schema is touched.

**Observability** (CR-4): `refusalCount()`, `allowanceCount()`, `lastDecision()`
and `lastRefusalReason()` expose the latest deterministic reason; a refused
state change logs one WARN naming the floor epoch, required epoch and that the
node must not propose/attest/build (duty resumes automatically, no operator
action), and opening the gate logs one INFO. `layer0-server`
`DispatcherController` `getValidatorKey` now also returns
`validatorDutyAllowed`, `validatorDutyGateReason` and
`validatorDutyGateRefusalCount` (a read-only diagnostic response addition; no
consensus, startup, storage or deployment change and the layer guard still
passes).

**Tests** (`ImportedFloorValidatorGateTest`, 14 tests): no floor capability /
no persisted floor / local floor are allowed; a young snapshot floor refuses
(reason, required epoch, counter, `lastRefusalReason`, zero writes), one epoch
short still refuses, at the withdrawal delay it allows (zero refusal delta,
zero writes); unreadable floor, missing completion evidence (unverified after
the tip passed the delay), unreadable chain epoch, non-positive slotsPerEpoch
and an explicit era mismatch all refuse; `performDuty` refuses a young imported
floor exactly once per slot without selecting a proposer; `isCurrentBlockBuilder`
refuses before reading the slot; a local-floor node still reaches the normal
builder path. Regression set (93 tests) also green: `DutySlashingFailClosedTest`,
`DutyStateRetryTest`, `ValidatorDutyGuardRegressionTest`,
`PosConsensusHardeningTest`, `DutyRestoredDatabaseReplayDbTest`,
`AncestryCheckpointIndexFloorTest`.

**Compatibility / operations.** No-floor and local-floor nodes are unchanged.
A snapshot-imported node that holds a validator key now stays deterministically
silent until the gate opens instead of failing inside consensus reads; the
operator needs no action and the resume epoch is in the WARN log and the
`getValidatorKey` response. Do not rely on an imported node for finality before
the gate opens; giving such a node a validator key is permitted but costs the
missed slots until `requiredEpoch`. Follower reads on an imported floor keep
the existing fail-closed deferral (`C4`/`I1`); no new block acceptance
behaviour was added.

### 16.32 CR-1/CR-4 Option B follow-up CR-5 to CR-8 (2026-12-31)

A read-only review of the implemented Option B gate (`b4ac673ca`) found four
critics, CR-5 to CR-8. All four are resolved in validation-only, fail-closed
code in commit `9ab0d6396`
(`fix(consensus): require proven live fold and verified floor for imported-floor duty`).
The review record is `plan/consensus-review-2026-12-31.md`; commands, exit
codes, per-class counts and commit-bound SHA-256 hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`
("CR-5 to CR-8 verification"). No consensus rule, block acceptance rule,
genesis rule, activation epoch, fold format, storage schema, production script,
image, chain reset or L0 deployment behaviour changed; no production command
was run.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| CR-5: the gate allowed on epoch arithmetic alone while the gated live read (`AncestryFold.checkpointFold`) still deferred for every `FLOOR_SOURCE_SNAPSHOT` floor | resolved (fail-closed) | §16.30, §16.31, §16.32 | `ImportedFloorValidatorGate` now proves the live fold before ALLOW: resolve the confirmed reward tip and run `AncestryFold.walk(anchor, tipChainlength, store, params, era)`, requiring `isComplete() && completeHistory() && historyStart() == 0`. Any deferral, incomplete or windowed fold refuses with a stable `live-history-deferral` log key and a reason naming the cause; the probe is read-only and memoised per (floor checkpoint, chain epoch, slotsPerEpoch, era). The WARN/INFO text no longer promises resumption at an epoch; duty resumes only after the age check AND the fold proof. Tests: `snapshotFloorAtTheWithdrawalDelayStillRefusesWithoutProvenLiveFold`, `snapshotFloorAtTheDelayAllowsOnlyWithProvenLiveFold`, `snapshotFloorAtTheDelayStillDefersWhenOnlyAnUnprovenFoldExists`, `performDutyRefusesImportedFloorWhoseLiveFoldStillDefers` |
| CR-6: the gate trusted the raw persisted `floorSource` flag and allowed any value other than SNAPSHOT without verification | resolved | §16.29 cross-cutting rule, §16.31, §16.32 | Any persisted floor is verified through `AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slotsPerEpoch, eraId)` before its source decides; missing/unverified refuses (`baseline-missing`/`baseline-unverified`), only verified `FLOOR_SOURCE_LOCAL` allows, and any other source refuses (`unknown-floor-source`). Tests: `tamperedLocalFloorRefusesEvenThoughRawFlagSaysLocal`, `persistedUnknownFloorSourceTwoRefusesValidatorDuty`, `persistedFloorSourceNegativeOneRefusesValidatorDuty`, `verifiedLocalFloorAllowsValidatorDutyWithCompleteHistory`, `noPersistedFloorAllowsUnchanged`, `noSnapshotFloorCapabilityAllowsUnchanged` (zero writes asserted) |
| CR-7: the threshold used only `withdrawalDelayEpochs(slotsPerEpoch)`, below the fixed 256-epoch seat lease for `slotsPerEpoch > 32` | resolved | §16.30, §16.32 | `ImportedFloorValidatorGate.requiredLookbackEpochs(slotsPerEpoch) = max(withdrawalDelayEpochs(slots), StakeWeights.SEAT_LEASE_EPOCHS)` with the horizon list in javadoc, used for the gate threshold and reason. Tests: `requiredLookbackIsTheMaximumConsensusLookback` and `seatLeaseLookbackDominatesAtSixtyFourSlots` |
| CR-8: the L0 `getValidatorKey` diagnostic mutated gate state (`evaluate`) and could NPE on null `networkParameters` | resolved | §16.31, §16.32 | `evaluate` remains the enforcing entry (counters, `lastDecision()`, one state-change log); `peek` shares the private decision method with no side effects or logging. `DispatcherController.getValidatorKey` null-guards `networkParameters`, reports `not-applicable` and skips evaluation without a validator key, and reports the gate's last enforced decision without probing (W-2 adds `validatorDutyGateRole`); response field names are unchanged. Tests: `peekDoesNotCountPublishLogOrPopulateAMemo`, `ValidatorKeyDiagnosticTest` (4) |

**CR-5 decision and Option A deferral.** The minimal, fail-closed fix keeps a
snapshot-imported node refused with an accurate observable reason when its
live fold still defers, even past `requiredEpoch`. Actually resuming validator
duty on an imported floor requires an authenticated pre-window history (Option
A: seeded fold rows, or a horizon-bounded live fold proven equal to the full
walk). That changes consensus reads and the fold representation, needs a fresh
review and a documented genesis/activation plan, and was not implemented in
this pass; the operator's Option B selection and the interim rule (do not run a
snapshot-imported node as a validator) still stand until Option A is approved.

**Tests and compatibility.** `ImportedFloorValidatorGateTest` now has 23
tests (was 14) and `ValidatorKeyDiagnosticTest` adds 3 layer0 tests; the
targeted duty/floor regression set is 144 tests, all passing. No-floor,
no-capability and verified local-floor nodes are unchanged. A node whose
persisted floor predates the durable completion evidence now fails closed at
gate evaluation, consistent with the existing U3 compatibility rule.

### 16.33 CR-5 to CR-8 gate follow-up F-1/F-2 (2027-01-01)

A second read-only review of the implemented gate (`9ab0d6396`, §16.32) found
two remaining defects in the delivered code. Both are resolved in
validation-only, fail-closed code in commit `357dd75ac`
(`fix(consensus): log every gate refusal and prove the boundary-anchored live fold`).
The review record is `plan/consensus-review-2026-12-31.md` ("Follow-up review of
the CR-5 to CR-8 gate fixes"); commands, exit codes, per-class counts and
commit-bound SHA-256 hashes are in
`plan/verification/2026-12-31-consensus-reset-review/README.md`
("F-1 and F-2 verification"). No consensus rule, block acceptance rule,
genesis rule, activation epoch, fold format, storage schema, production script,
image, chain reset or L0 deployment behaviour changed; no production command
was run.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| F-1: `record()` filtered the state-change log on `floorSource`, so the fail-closed refusals CR-6 added for an unverifiable *local* floor refused duty every slot with no WARN and no state transition (only a counter bump and the HTTP field) | resolved | §16.31 (CR-4 observability), §16.32, §16.33 | Every refusal is logged whatever floor source it names; only an allowed node without an imported floor stays out of the log, and its state is still recorded so a later refusal logs again. The snapshot-floor WARN no longer prints `required epoch -1` when the epoch is unknown, and the baseline refusal states carry the floor epoch so a different broken floor logs again. `ImportedFloorValidatorGate.lastLoggedState()` is package-visible for tests. Tests: `tamperedLocalFloorAnnouncesItsRefusalStateChange`, `allowedLocalFloorRecordsItsStateSoALaterRefusalLogsAgain` |
| F-2: the CR-5 probe walked from the confirmed reward tip while the gated duty read folds from the previous-epoch selection boundary beacon, so a proven tip fold could open the gate while the boundary-anchored walk still deferred at the imported floor | resolved | §16.30, §16.32, §16.33 | The probe resolves that boundary beacon from the same confirmed tip (`RandaoService.boundaryHashAtOrBelowSlotEpoch(tipBlock, chainEpoch - 1, slotsPerEpoch, store)`) and requires both the confirmed-tip fold and the boundary-anchored fold to be complete, proof carrying and genesis anchored; an unresolvable boundary, unreadable block, unknown boundary chain position or boundary deferral refuses with the existing `live-history-deferral` reason naming the cause. Still read-only and memoised per (floor checkpoint, chain epoch, slotsPerEpoch, era). Tests: `provenTipFoldStillRefusesWhenTheSelectionBoundaryWalkDefers`, `provenTipFoldWithoutAStoredTipRefusesBecauseTheBoundaryIsUnprovable`, and the updated `snapshotFloorAtTheDelayAllowsOnlyWithProvenLiveFold` |

**CR-5 decision unchanged.** The fail-closed fix still keeps a snapshot-imported
node out of duty with an accurate observable reason; resuming duty on an
imported floor still requires the unapproved Option A design (authenticated
pre-window seeding, or a horizon-bounded live fold proven equal to the full
walk), which changes consensus reads and needs a fresh-genesis note and
explicit operator approval (§16.30, §16.32).

**Tests and compatibility.** `ImportedFloorValidatorGateTest` now has 27 tests
(was 23); the targeted duty/floor regression set is 148 tests, all passing. No
floor, no capability and verified local-floor nodes are unchanged; an allowed
node without an imported floor still logs no INFO line.

### 16.34 Consensus-reset review M-1 to M-7: probe parity, enforced reads, local floors, per-node gate state (2027-01-01)

A third read-only review of the imported-floor gate (`357dd75ac`, §16.32,
§16.33) found seven remaining critics (M-1 to M-7), two of them in the F-2
probe. A second read-only review on 2027-01-01
(`plan/consensus-review-2027-01-01.md`, V-1 to V-8) reopened M-1 and put M-2
to M-6 in review: the claimed delivery was not recorded and the gate still had
V-1, V-2, V-3, V-6, V-7 and V-8 defects. Those fixes landed and were delivered
in commit `4050711e1`
(`fix(consensus): close V-1 to V-8 on the imported-floor duty gate and probe`)
on top of `357dd75ac`; `plan/verification/2026-12-31-consensus-reset-review/README.md`
now carries "F-1 and F-2 verification" with commit-bound hashes for both
commits and the real PostgreSQL `mvn -B verify` result (45:06, 0 failures), so
M-1 to M-6 are resolved and delivered. M-7 is a documented decision brief; the
operator selected **defer** (Option A direction) on 2027-01-01 after the V-5
PostgreSQL experiment showed a missing-`stakeconf` state shortens the active
set. The M-7 block-acceptance change is **not** implemented: it needs the
fresh-genesis note and the authenticated pre-window history design. Commit
`4050711e1` changes no consensus rule, block acceptance rule, genesis rule,
activation epoch, fold format, storage schema, production script, image, chain
reset or L0 deployment behaviour; no production command was run.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| M-1: the F-1/F-2 record cited commit `357dd75ac` and a README evidence section ("F-1 and F-2 verification") that did not exist in the tree; the same class as K6 | resolved | §16.33, §16.34 | Resolved by delivery commit `4050711e1` and `plan/verification/2026-12-31-consensus-reset-review/README.md` ("F-1 and F-2 verification"): commit-bound hashes for `357dd75ac` and `4050711e1`, real PostgreSQL `mvn -B verify` (45:06, 0 failures), `mvn -q -DskipTests package`, layer-deps and diff-check all exiting 0. No doc cites an absent commit or section |
| M-2: the F-2 probe resolved the selection boundary with `RandaoService.boundaryHashAtOrBelowSlotEpoch(tipBlock, chainEpoch - 1, ...)`, but the gated read (`SlotService.selectionValidators`) resolves it with `boundaryHashForSnapshot(tip, slot, ...)` at `slot / slotsPerEpoch - 1`. With the wall-clock slot epoch ahead of the chain epoch (the normal case) the two name different beacons, and the deeper chain-epoch walk cannot resolve on an imported floor | resolved | §16.32, §16.33, §16.34 | The gate takes the duty slot (`evaluate(store, slotsPerEpoch, eraId, LongSupplier)`; `ValidatorDutyService` passes the slot, lazily in `isCurrentBlockBuilder` so a refusal that needs no slot never reads it) and the probe resolves the boundary with the exact call the read makes, `RandaoService.boundaryHashForSnapshot(tipBlock, slot, slotsPerEpoch, store)`. A missing slot refuses fail-closed ("current slot is unavailable"). Tests: `slotAnchoredBoundaryAllowsWhenTheSlotEpochLeadsTheChainEpoch`, `slotAnchoredBoundaryRefusesWhenThatFoldsHistoryIsUnproven`, `snapshotFloorRefusesWhenTheDutySlotIsUnknown`, `provenTipFoldStillRefusesWhenTheSelectionBoundaryWalkDefers`, `probeReEvaluatesWhenTheSlotEpochAdvances` |
| M-3: the probe proved only two `AncestryFold.walk` anchors while `performDuty`/`attest`/`isCurrentBlockBuilder` perform further independent live reads that can defer (`selectionValidators` active-set fallback, `selectProposer` seed derivation, `AttestationScheduleService.forSlot`, `getEffectiveStake`, `CasperService` ancestry/checkpoint reads, `GhostService` head read) | resolved | §16.34 | One read-only seam, `ValidatorDutyReadProbe` (`bigt-ai-servercore`), installed by `ValidatorDutyService` bound to the SAME service instances and methods the duty uses. The gate dry-runs, in enforcement order: the two ancestry folds, `SlotService.selectionValidators` (including its active-set ancestry fallback), then the seam: `selectProposer`, `AttestationScheduleService.forSlot`, `getEffectiveStake`, `currentChainEpoch`, `getJustifiedCheckpoint`, `highestConfirmableEpoch`, `attestationCheckpoint`, `highestJustifiedEpochOnAncestry`, `boundaryOnAncestry`, `isCanonicalCheckpoint`. Any non-GHOST deferral refuses with `live-history-deferral|<cause>` naming the failing call; GHOST reads are not probed because both callers tolerate a GHOST deferral (V-3). Minimum reduction also applied: `ImportedFloorValidatorGate.recordEnforcedReadDeferral` publishes a counted refusal state (`lastDecision()`, one WARN per state) and drops the probe memo when `performDuty` or `isCurrentBlockBuilder` catch a deferral after the gate allowed duty, instead of a debug line; W-1 bounds live-read retries to three attempts per slot per role and W-3 attributes the schedule read to ATTEST. Tests: `deferralInSelectionValidatorsRefusesNamingThatCall`, `deferralInGetEffectiveStakeRefusesNamingThatCall`, `deferralInCasperAttestationReadRefusesNamingThatCall`, `ghostHeadReadDeferralIsToleratedByTheGate`, `deferralAfterTheGateAllowedPublishesARefusalState` |
| M-4: a verified `FLOOR_SOURCE_LOCAL` floor was allowed on the source flag alone, although a local-floor store can legitimately lack lower history (H1 pruning, C3/C4) and `performDuty` would then throw on every tick (exactly CR-5) | resolved | §16.26 H1, §16.27 C3/C4, §16.34 | A verified local floor runs the same live-read proof and refuses with `local-floor-deferral\|<floorEpoch>` (the reason names `local-floor-deferral`) when it cannot be proven; the allow path and its `local-floor` reason are unchanged once proven. `no-floor` and `no-capability` are untouched. Tests: `localFloorWithoutProvenLiveHistoryRefusesWithLocalFloorDeferral`, `verifiedLocalFloorAllowsValidatorDutyWithCompleteHistory`, `isCurrentBlockBuilderStillRunsForAProvenLocalFloor`, `allowedLocalFloorRecordsItsStateSoALaterRefusalLogsAgain` |
| M-5: `LIVE_PROBE`, the counters, `lastDecision()`, `LAST_LOGGED_STATE` and the log state were JVM-static and the probe memo key had no slot epoch or chain identity, so two stores/chains in one JVM shared decisions and an HTTP `peek` could populate the shared memo | resolved | §16.31, §16.32, §16.34 | `ImportedFloorValidatorGate` is now a per-node instance: counters, `lastDecision()`, `lastLoggedState()` and both memos are instance fields; `ValidatorDutyService` owns one (`validatorGate()`, `currentDutySlot()`), and the L0 `getValidatorKey` diagnostic reports that instance's `lastDecision()` (W-2: any-role refusal and role) without probing. The probe memo key carries the slot epoch and tip hash `(floorCheckpoint, chainEpoch, slotEpoch, slotsPerEpoch, era, tipHash)`; W-4 reuses a proof only while a new tip strictly extends the proven tip in the same epoch/floor/era, and re-probes fully on a reorg or epoch change. `peek` neither counts, publishes, logs nor populates a memo. Tests: `twoGatesInOneJvmKeepIndependentCountersAndDecisions`, `peekDoesNotCountPublishLogOrPopulateAMemo`, `probeReEvaluatesWhenTheSlotEpochAdvances`, `w4ExtensionReusesTheProvenTipAndAReorgReProbes`, `ValidatorKeyDiagnosticTest` (4) |
| M-6: the probe read the tip with `store.getMaxConfirmedReward()` while the duty path reads `SlotService.confirmedTipBlock` (via `cacheBlockService`), and every `evaluate` re-ran the full fail-closed baseline verification | resolved | §16.34 | The tip is resolved through the duty path's own accessor (`SlotService.confirmedTipBlock`, installed as the gate's confirmed-tip reader); the duty service's probe always proves the enforced reads. The verified floor baseline is memoised per (floor/evidence/membership/membership-images/terminator/anchor row digests, slotsPerEpoch, era) and the memo is cleared on any verification failure, so repeated evaluations in one slot verify once while a replaced or tampered floor re-verifies. Tests: `peekDoesNotCountPublishLogOrPopulateAMemo`, `repeatedEvaluationsInOneSlotVerifyTheBaselineOnce`, `tamperedFloorReVerifiesAndRefuses` |
| M-7: the compatibility note says an imported-floor node "still follows the chain", but the follower validation path (`ServiceBaseCheck.validatorsForEpoch` -> `activeStakeDepositsAtAnchor` -> `getActiveStakeDepositsOnAncestry`) stops at missing pre-floor blocks and drops non-seed candidates instead of deferring, so a snapshot-imported follower can validate against a truncated active set (the C1 divergence on the acceptance side) | open (defer selected, implementation pending) | §16.30, §16.34 (decision brief below) | Not implemented. The brief below was rewritten after the real-PostgreSQL V-5 experiment, which showed that a missing `stakeconf` row shortens the active set; the operator selected **defer** (Option A direction) on 2027-01-01. W-6 committed `ImportedFollowerActiveSetDbTest` (4 real-PostgreSQL cases) and `SnapshotSyncDbTest.realPostgresSnapshotSyncPreservesAPreFloorStakeconfRow`, which exports and imports a real snapshot with a pre-floor deposit and finds the `stakeconf`/`stakeact` rows preserved; the tested valid path does not produce the absent-row state, so rejecting such an import may suffice instead of a block-acceptance change. That scope decision and any implementation need explicit operator approval. The block-acceptance change needs the fresh-genesis note and the authenticated pre-window history design; the current compatibility note and interim rule stand until it is implemented |

**M-7 decision brief (follower-side imported-floor read).**

- *What is enforced today.* Only validator eligibility is gated (Option B):
  a snapshot-imported node does not propose, attest or build blocks, and M-2 to
  M-6 make that refusal accurate and observable. A node that does not validate
  (no validator key) is untouched by the gate.
- *The gap.* `ServiceBaseCheck.validatorsForEpoch` resolves the election set
  through `activeStakeDepositsAtAnchor` -> `store.getActiveStakeDepositsOnAncestry`.
  Whether that read defers or truncates depends on the imported row state; the
  earlier brief assumed it always truncates.
- *PostgreSQL experiment (2027-01-01, V-5).* A scratch test against a real
  PostgreSQL store compared a snapshot-imported store with a full-history node
  on the same synthetic reward chain for a deposit confirmed below the floor.
  Four tests ran, 4 passed, 0 failures, 0 errors, 0 skipped (`DB_HOSTNAME=localhost
  DB_PORT=5432 DB_USERNAME=root DB_PASSWORD=test1234`, targeted scratch
  `ImportedFollowerActiveSetDbTest`; not part of the delivery tree):
  1. `stakeconf` present, confirming-beacon block/txreward/brfact row absent
     below the snapshot window: `getActiveStakeDepositsOnAncestry` throws
     `TransientCheckException`; the imported follower **stalls**.
  2. `stakeconf` present, reward and branch-fact rows present, block bodies
     pruned (within the snapshot window): the active set and weights **match**
     the full-history node exactly.
  3. `stakeconf` absent, both within and below the window: the branch-fact
     window can still locate the STAKE reference, but the bond weight is zero
     and `capActiveValidators` drops the validator; the imported active set is
     **shortened** (truncation).
- *Option A (change acceptance / defer).* Make the follower active-set read
  defer (`TransientCheckException`) whenever the requested position descends
  below the imported floor and no proven pre-window history covers it, and
  whenever the confirmation ledger needed to place the deposit on this branch
  is absent. Effect: an imported node stops accepting and following blocks
  until a proven history exists, so it is no longer a follower. Blast radius:
  block acceptance and connect/validation on every imported node; needs a
  fresh-genesis note, the whole ~170-site deferral surface of `CasperService`
  re-audited for the same truncation, and a new verification pass. It needs the
  same authenticated pre-window history as the unapproved Option A validator
  design (§16.30).
- *Option B (keep the read, correct the note).* Keep the current mix of stalls
  and zero-weight truncation, replace the "still follows the chain" wording
  with "an imported-floor node is not a validating follower", and report it in
  the `getValidatorKey` diagnostic (reason text, no new field). No acceptance
  change. This is **not recommended** while row state 3 can occur: a
  snapshot-imported follower would silently drop a deposit and validate against
  a short set, the C1 divergence on the acceptance side.
- *Recommendation.* **Defer** (Option A direction), not Option B: row state 3
  truncates, so accepting a short set cannot be the documented behaviour. This
  changes block acceptance and needs explicit operator approval plus a
  fresh-genesis note; no block-acceptance code was changed. Until then the
  interim rule stands: do not run a snapshot-imported node as a validator.
  **Operator decision (2027-01-01): defer selected.** Implementation is a
  separate follow-up; no block-acceptance code has been changed.

**Compatibility / operations (M-1 to M-7).** `no-floor`, `no-capability` and a
verified local floor *with a proven live history* produce the same verdicts and
reasons as before, and an allowed node without an imported floor still logs no
INFO line. A verified local floor whose live history is missing now refuses with
`local-floor-deferral` instead of allowing duty that throws on the first read.
A snapshot-imported node past `requiredEpoch` is still refused until both the
tip and the slot-anchored boundary folds and the enforced duty reads succeed.
Resuming duty on an imported floor still requires the unapproved Option A
design (§16.30, §16.32, §16.33, §16.34). C1 (imported low-level stake history)
remains open by design: a node holding pre-fix shortened or legacy `V|1`
`fold_*` rows, or a pre-U3 floor without `floorevidence`, must be rebuilt or
re-imported before it validates.

**Tests.** `ImportedFloorValidatorGateTest` now has 49 tests (was 40 in the
earlier M-series tree); `ValidatorKeyDiagnosticTest` has 4. No-floor,
no-capability and proven local-floor nodes are unchanged. The V-5 experiment
was a scratch test (4 tests, 0 failures) and is not in this tree.

### 16.35 L1 SOCIAL group state: from Node-local to chain-derived (2027-01-02)

The operator requirement was that L1 SOCIAL group state be the same on every
node and survive a reset snapshot. The plan classified `social_groups` /
`social_group_members` Node-local (R6), which matched the code: the state
machine ran at submission time (`DispatcherController.promoteSocialRecord ->
SocialGroupStore.apply`), so two nodes admitted different subsets and no
snapshot carried the state. The operator chose the chain-derived design; R6a
records the rule.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: L1 SOCIAL group state was node-local and admission-time, so nodes disagreed and a reset-snapshot node started with an empty group table | resolved (code) | R6, R6a, §4, §5.4 step 5, Appendix A.2/A.3, §16.3 | New Include/full-state table `social_group_ops` (append-only log of the accepted `social.group*` records of confirmed blocks, key `(blockhash, txindex)`, position `chainlength`, at-C by owning block); `social_groups`/`social_group_members` reclassified Derived-recompute (rebuilt from the log); `social_group_projection` Node-local rebuild marker. Manifest `CoverageEntries` (51 tables), collector `TABLE_ORDER` + owner predicate, import table-writer rule list, `SnapshotTableDomainWriter` empty-rule case. |
| 2: There was no block-type-independent confirmation seam, and the records ride in ordinary TRANSFER blocks | resolved (code) | R6a, §5.1 step 4 | New `BlockConfirmationExtension` + `BlockConfirmationExtensionRegistry` (idempotent per class) dispatched from `ServiceBaseConfirmation.confirmBlockTransactionWithType` for every block: `checkPreConfirm` vetoes a block whose op the state machine rejects at that point of the chain, `confirmBlock` applies or unwinds (unwind is highest-first, matching the existing reorder). `l1-social-server` `SocialGroupConfirmation` implements it and is registered in `SocialHandlerConfiguration`; the admission check is now read-only (`SocialGroupStore.validate`). |
| 3: No test covered L1 SOCIAL data on the reset-snapshot path | resolved (tests) | §16.3 | `l1-social-server` `SocialGroupSnapshotDbTest` (7 tests, local PostgreSQL): manifest classification and manifest-vs-DDL columns, collected op log with no projection leaves, side-branch op excluded at C, import + rebuild round trip, confirmation idempotency/unwind/cross-node determinism, read-only admission. servercore `BlockConfirmationExtensionDispatchTest` (3 tests) pins the seam. `bigt-ai-core` `CoverageManifestTest` table count updated to 51. |
| 4: The IDIF app's anchored records do **not** survive the L1 SOCIAL reset by themselves. Prod `l0-pg/social` (2027-01-02) holds 6 `social_groups` (all `invite` policy) and 6 `social_group_members` (owner = admin, `active`), and 24 confirmed blocks carry `social.group` records (each group id in 3-7 blocks; 219 blocks carry the `SocialRecord` data class, 13 `social.anchor` commitment envelopes, 22 `social.project`, 27 `social.ip-register`, 3 `social.campaign`). But the live image wrote that state at admission into the then-Node-local tables: `social_group_ops` and `social_group_projection` do not exist in prod. `prod-social.sh reset` drops the `social` database and purges its Kafka topics, so the new chain starts with an empty op log and an empty projection, and a state snapshot taken from the current DB would carry no log rows either. The IDIF backend (`../idif-mobile-app/idif-backend`) will not republish on its own: `anchorPending` selects `chain_txid IS NULL` and the group rows already have a chain txid; there is no re-anchor command | note (operator action) | R6a, §16.35, `helper/prod/l0-reset.md` step 4 and §7 | `helper/prod/l0-reset.md` step 4 now states what the IDIF backend publishes (verbatim for `social.group-create`/`social.ip-register`/`social.campaign*`/public `social.project`, `social.anchor` commitments for the rest, anonymous pledges not at all), that the cut carries none of it, and how to re-anchor after the cut: clear `chain_txid`/`chain_anchored_at`/`chain_confirmed_at` on the `idif_records` rows and let the worker publish them, `social.group-create` before any `social.group-invite`, since an invite for a group the empty projection does not know is vetoed at confirmation and costs the block. §7 gained a checklist item. Nothing is lost off-chain: `idif_records` is authoritative |

The change is a consensus-state classification change for L1 SOCIAL: it needs
the fresh genesis (every node the same image) and it changes the state root,
`stateCoverageDigest` and therefore the snapshot id/commitment for that chain.
No L0 rule, L0 store, block-acceptance rule or production script is touched.
`PostgreSQLSnapshotImportStore.swapStaged` still does not clear Node-local
tables/services or seed `floor_<C>` (§5.4 step 5 status note); the SOCIAL
projection needs no post-import hook because it rebuilds from the imported log
on first use.

### 16.36 L1 order reset-snapshot review (2027-01-02)

The reset snapshot for **L1 ORDER** was reviewed end to end: the A.8 manifest
against the live order schema, module selection in the collector, `pos_state`
service classification, the import/runtime wiring and the production facts
(`l0-pg/ordermatch`). L1 order provisions the core, bridge, token, stake,
payment, order, contract/EVM and security tables in one PostgreSQL database and
never installs `module:social`; the review found that collection failed closed
before it could produce a snapshot at all, for two independent reasons, and
that no test covered the order schema.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 1: The collector selected every A.8 module (`SnapshotStateCollector.defaultSelectedModules()` in `SnapshotComputation.compute`), so the `module:social` Include table `social_group_ops` (R6a, §16.35) failed L1 order collection closed with `required Include table social_group_ops is absent`; the same all-modules selection failed on L0 and L1 SOCIAL for `contractevent`/`security_*`/`social_group_ops` | resolved (code) | R6, §4, §5.4, A.8 | `SnapshotStateRowSource.tablePresent` presence probe (`PostgreSQLSnapshotStateRowSource` answers from `SELECT * ... LIMIT 0`, no rows read); `SnapshotStateCollector.provisionedModules(rowSource)` selects exactly the modules a store provisions, and `SnapshotComputation.compute` uses it. Whole-module absence is an `absent:<table> (module <m> not selected)` diagnostic (never a signed-module Drop); a partially provisioned module stays selected so a missing sibling table still fails closed. Tests: servercore `SnapshotStateCollectorProvisionedModulesTest` (6 tests), `SnapshotStateCollectorDbTest.presenceProbeReadsTheCatalogueWithoutRows` |
| 2: Two live `pos_state` services on L1 order were unclassified in A.8 (`bridge_certificate` 278 rows, `bridge_light_client` 12 rows), so the collector failed closed on an unknown `pos_state` service | resolved (code + manifest) | A.3, A.8, R6 | Both classified **Node-local / not-in-root** in `CoverageEntries` (services 36 -> 38) with their A.3/A.8 rows. They mirror the **external** L0 chain, not this chain's blocks: `bridge_light_client` is written by the light-client sync (`BridgeLightClientStore.java:1676`) and `bridge_certificate` is a proof-certificate cache over L0 data (`BridgeProofService.java:237,516-523`). Nodes at different sync points differ, so they are excluded from the root, are not carried by a snapshot, and a node that joins from a reset snapshot re-syncs/re-mints them from L0 |
| 3: There was no L1 order snapshot test: nothing checked the manifest against the order DDL, and nothing collected on an order schema (the import side already had coverage: `SnapshotImportTableSwapDbTest` imports `orders`/`contractevent` domain rows, `SnapshotImportCoordinatorTest`/`SnapshotImportStoreDbTest`/`L1SharedSnapshotRuntimeStoreProviderTest` cover the coordinator and the shared order store provider) | resolved (tests) | §16.3 | `l1-order-server` `OrderSnapshotStateDbTest` (4 tests, local PostgreSQL): the order store provisions all 27 Include/Mixed tables except `social_group_ops` and `provisionedModules` selects `{core, bridge, token, stake, lookback, validator, orders, contract, payment, security}`; every manifest key/included column exists in the live order DDL; collection completes with the social log as an `absent:` diagnostic and no `dropped:` module; dropping `orderresult` still fails closed. `bigt-ai-core` `CoverageManifestTest` service count updated to 38 |
| 4: The manifest spells `accountBalance` while PostgreSQL stores `accountbalance` (unquoted identifiers fold to lower case) | accepted (no change) | A.2 | The manifest records the DDL spelling (`CREATE TABLE accountBalance`) and the row source resolves manifest columns case-insensitively; the entry is Derived-recompute, so it is never read as a leaf and the folded name cannot change a root. Renaming would churn `stateCoverageDigest` for no behavioural gain |
| 5: Production `l0-pg/ordermatch` lacks `snapshot_staging`/`snapshot_apply_state` (and the `notification_*`/`social_*` tables it should not have) | note (migration) | §5.4 step 1 | The two Node-local snapshot tables are created by `PostgreSQLFullBlockStore.ensureSnapshotTables()` on the first start of the new image, so an import cannot run on the current production image; no code gap. The import path itself is wired for L1 order: `L1SharedSnapshotRuntimeStoreProvider` yields exactly one import store (`core` store name) over the shared database, and `SnapshotRuntimeBootstrap` (`@Component`, `ApplicationReadyEvent`) opens it through `SnapshotRuntimeStoreProvider.openStores` on startup |
| 6: Production L1 order's light client is pinned to the **previous** L0 generation | note (production state) | `helper/prod/resetsimu.md` | `current:L0` is epoch 22 checkpoint `8b1df148…` with a bootstrap anchor of L0 genesis `f404fc2e…`, while live L0 is genesis `6cbfd401…`; `resetsimu` therefore reports `generation=MISMATCH` (and reproduces the L1 reference exactly, `final_result=MATCH`, against the pre-reset L0 dump). The reset re-bootstraps the order node (`helper/prod/reset-order.md`); not a code defect |
| 7: L0 and L1 SOCIAL production databases lack `spend_index`, `stake_bonds` and `stake_bond_burns` (their images predate those `updateDatabse()` ensures), so state collection there fails closed on `spend_index` (a **core** table, always selected) and on the partial `stake` module; and a fresh core store creates `orders`/`matching`/`ordercancel` for the reward pipeline's order-book read but **not** `orderresult` (that DDL lives in `OrderPostgreSQLFullBlockStore`), which makes `orders` a partially provisioned module and fails L0 collection closed | resolved (code, operator decision: **L0 carries no order module**) | R6, §5.4, A.2 | A fresh store creates `spend_index`/`stake_bonds`/`stake_bond_burns` via `getCreateTablesSQL()`/`updateDatabse()`, so the reset removes the schema part. For the order module the operator decided L0 has no order state: `SnapshotStateCollector.MODULE_DOMAINS` scopes `orders` to the `ORDER`/`ALL` store domains and `contract`/`security` to `ORDER`/`CONTRACT`/`ALL`, and `SnapshotComputation.compute` passes `store.getStoreDomain()`. On L0 (`CORE`) the order-book tables are recorded as `dropped:orders`/`dropped:matching`/`dropped:ordercancel` and `absent:orderresult` diagnostics instead of failing the collection closed; on an `ORDER` store the same schema stays a partially provisioned module and still fails closed. The tables stay in the core DDL because `ServiceBaseOrder.generateOrderMatching` reads the order book on every layer (`getOrderMatchingIssuedOrders`) and `calculateBlockOrderMatchingResult` can write virtual order records on a beacon; L0 writes none in practice (`l0eu-pg/layer0`: `orders`/`matching`/`ordercancel`/`orderresult` all 0 rows) and `insertCancelOrder` is called only from l1-order (`OrderValidationSupport:470`). Caveat recorded with the decision: with the order module out of L0's root, an L0 chain that ever accepted order payloads would have order rows that no snapshot commits, so L0 must carry no order transactions (it carries none today). Tests: `SnapshotStateCollectorProvisionedModulesTest.l0CoreDomainCarriesNoOrderModule`, `SnapshotStateCollectorDbTest.coreDomainCollectorCompletesWithoutTheOrderModule`, `OrderSnapshotStateDbTest` (both domains) |

The manifest change in row 2 changes `stateCoverageDigest` and therefore the
snapshot id/commitment, exactly like §16.35: the reset already re-cuts the
chains from genesis, and every node must run the same image. No L0 consensus
rule, L0 block-acceptance rule, L0 store behaviour or production script is
touched; row 7 is settled by the operator decision that L0 carries no order
module, implemented as domain-scoped module selection (no L0 schema change).

### 16.37 L1 order reset-snapshot review, round 2 (2027-01-02)

Round 1 (§16.36) fixed what blocked *collection*. Round 2 followed the path
from a produced snapshot to a restarting order node and looked at the
deployment side: runtime enablement, the startup guards an imported node
triggers, and the end-to-end evidence.

| Finding | Status | Plan location | Resolution / artifact |
|---|---|---|---|
| 8: The snapshot runtime is **not enabled or configured for L1 order**. `SnapshotRuntimeSettings.enabled` defaults `false` (§`snapshot.enabled`), `helper/prod/prod-order.sh` passes no `snapshot.*` flag (its "snapshot" commands are the BIG-ledger diagnostic), `helper/prod/reset-order.md` had no snapshot step, and prod `l0-pg/ordermatch` holds no `snapfloor` `pos_state` row: no order node has ever produced or imported a state snapshot. The ORDER reset therefore syncs from genesis; the reset snapshot is code-ready but not part of that procedure | resolved (doc, operator decision pending on whether to enable) | §5.4, R24, `helper/prod/reset-order.md` | `helper/prod/reset-order.md` now carries a "State snapshots on L1 order" section: what a cut needs to serve/import a snapshot (`--snapshot.enabled=true`, `snapshot.serving.trustAnchorPath` trust anchor, signed module-selection manifest and snapshot QC, `localFloorAdvanceEnabled` kept off until the chain is live, `snapshot_staging`/`snapshot_apply_state` created by `ensureSnapshotTables()` on the new image's first start) and what a snapshot-joined node needs on restart (rows 9 and 10). Nothing in code is missing; enabling it on the reset is the operator's call |
| 9: A snapshot-imported order node **cannot restart** without a pruned-history artifact. The import writes every `blocks` row with a blanked body (`SnapshotTableDomainWriter` excluded rule `blocks.block`), and `ConsensusHistoryPreflight.assertReplayCompatible` refuses to start when stored bodies are blanked or a history floor exists, unless `-Dbigtai.preflight.archiveReport=<path>` or `-Dbigtai.preflight.pruneDowngrade=true` (`ConsensusHistoryPreflightPolicy.evaluate`). For L1 order that preflight runs from `OrderMatchBeforeStartup` (`@PostConstruct`, `OrderMatchBeforeStartup.java:33`), i.e. **before** `SnapshotRuntimeBootstrap`'s `ApplicationReadyEvent` import/refresh, so the refusal happens on the very next restart after a successful import. Neither property was named anywhere in `helper/prod/*.md` | resolved (doc + test) | R10, §5.4 step 5 | `helper/prod/reset-order.md` gained a "State snapshots on L1 order" section that documents both properties (archive report from an archive node, or the recorded operator-approved downgrade) and states the ordering. `OrderSnapshotImportRoundTripDbTest.importedStoreRefusesRestartWithoutThePreflightArtifact` imports a snapshot, asserts `assertReplayCompatible` refuses with the pruned/blanked message, then asserts it accepts under `bigtai.preflight.pruneDowngrade=true` (property restored afterwards). The gate itself is the intended R10 fail-closed behaviour |
| 10: The bridge light-client state is Node-local and the startup guard is strict. The state snapshot neither carried nor cleared `bridge_light_client` (§16.36 row 2), while `BridgeLightClientStore.assertStoredBootstrapMatches` refuses startup when stored light-client state conflicts with `BRIDGE_BOOTSTRAP_STATES` (`BridgeLightClientStore.java:1735-1786`, called from `OrderMatchBeforeStartup`). After the L0 reset an order node whose database still holds old-generation rows (`current:L0` epoch 22 on bootstrap `f404fc2e…`) refuses to start; a node joining from a state snapshot kept its own rows | resolved (code + doc) | R6, §16.36, §5.4 step 5 | Post-import Node-local reset: `SnapshotNodeLocalReset` (manifest-driven: every Node-local `pos_state` service and Node-local key prefix is deleted, every Node-local table emptied, `snapfloor` and the node configuration/import-protocol tables preserved) registered as the `reset-node-local-state` hook in `SnapshotPostImportHooks.standard(cacheBlockService, storeSource)`, wired from `SnapshotRuntimeService.coordinator()`. It clears `bridge_light_client`/`bridge_certificate` together with the gossip caches, so a snapshot-joined order node re-syncs from L0 instead of holding stale rows. Tests: servercore `SnapshotNodeLocalResetDbTest` (5: Node-local services/prefixes/tables cleared, Include+Derived rows and preserved tables kept, idempotent, missing tables skipped, non-JDBC refused), `OrderSnapshotImportRoundTripDbTest` (light client cleared, imported order rows kept). `helper/prod/reset-order.md` documents both the re-cut path and the snapshot-join path |
| 11: There was no end-to-end evidence for the order domain: collect -> build body -> import -> compare roots. Coverage existed only in pieces: `OrderSnapshotStateDbTest` (collection on the order schema), `SnapshotImportTableSwapDbTest` (staged `orders`/`contractevent` swap, 2 of the 27 module tables), `SnapshotCommitmentDbTest` (two-store root parity on a core store with synthesized Include tables), `SocialGroupSnapshotDbTest` (social import round trip) | resolved (test) | §16.3 | `l1-order-server` `OrderSnapshotImportRoundTripDbTest` (local PostgreSQL): seeds the order domain (`orders` unspent + spent-in-window, `matching` ROW_HASH, `orderresult` owned by an on-ancestry block, `contractevent`), collects at the checkpoint, builds the canonical body, stages and swaps the snapshot into a second order store that has its own stale order rows, then re-collects there and requires byte-identical leaves, identical module roots and the same state root. `evm_receipt`, `security_snapshot`/`security_entitlement` and the remaining contract tables are still covered only by the servercore swap test |

Findings 8-11 do not change any manifest or root bytes; they were about the
procedure around the snapshot, the post-import Node-local reset and the
end-to-end evidence. Rows 8-10 are now documented in `helper/prod/reset-order.md`
and rows 10-11 are pinned by tests (`SnapshotNodeLocalResetDbTest`,
`OrderSnapshotImportRoundTripDbTest`). The only thing left to the operator is
the decision in row 8: whether the cut serves/imports a state snapshot at all.

**`resetsimu` for L1 ORDER (2027-01-02).** The reset-snapshot rehearsal run
against L1 ORDER (`helper/prod/resetsimu.md`, "L1 ORDER run (2027-01-02)") says
the same thing from the L0-history side: against live L0 (genesis `6cbfd401…`)
the simulation syncs 405,674 reward blocks and completes 50,709 steps, all `ok`,
`local_deferred=0`, then reports `generation=MISMATCH` / `final_result=MISMATCH`
(exit 1) because ORDER's light client (`current:L0` epoch 22, checkpoint
`8b1df148…`) was never re-bootstrapped on the current L0 generation; against
ORDER's own generation (`--l0-dump` of the pre-reset L0 snapshot, 22 steps) it
reproduces the stored reference with `matched=5 mismatched=0`,
`final_result=MATCH` (exit 0). So the ORDER snapshot path is a code/procedure
gap that is now closed (§16.36, §16.37), while the remaining failure in
production is a **state** gap closed by the `helper/prod/reset-order.md`
re-cut/re-bootstrap, not by a snapshot change. Running against L1 SOCIAL emits
`NO-OVERLAP` (no light client on that chain), as documented there.

## Appendix A. Complete state coverage manifest

Generated from every `CREATE TABLE`/`ALTER TABLE ADD COLUMN` in the store

modules (47 baseline distinct tables plus the planned Node-local
`snapshot_staging`/`snapshot_apply_state` tables plus the L1 SOCIAL
`social_group_ops` Include log and `social_group_projection` Node-local marker =
**51 tables**) and every `pos_state` service used in main code

(35 baseline services plus the planned Node-local `snapfloor` service plus the
two Node-local bridge light-client caches `bridge_light_client` and
`bridge_certificate` = **38 services**), and the 86 `pos_state` service prefixes (each emitted once as a
kind-4 coverage entry, A.13). Every name appears exactly once and every DDL column is

classified. Classes follow R6; every table/service/prefix and synthetic module
entry has exactly one namespace, module and domain tag in A.8 (mirrored in the
Namespace columns); `stateCoverageDigest` commits this class/namespace/domain
map plus `schemaVersion` exactly as defined in R22/A.13; an unknown table,
service, column, namespace, domain tag or schema version fails closed. Source
lines: `PostgreSQLFullBlockStore.java`,

`OrderPostgreSQLFullBlockStore.java`, `ContractStoreBase.java`,

`SocialGroupStore.java`, `NotificationStore.java`, and the service constants

in `bigt-ai-servercore`/`l1-order-server`.

The same generated manifest with class counts is

`plan/verification/2026-12-27-plan-review/coverage-manifest.md`.


### A.1 Canonical leaf rule

Leaf key = the listed key columns in order (big-endian fixed widths for

integers, raw bytes for BYTEA/hash columns, UTF-8 length-prefixed text) under

the leaf's A.8 domain tag: `keyMaterial = u16(len(domainTag)) || domainTag ||
keyBytes` and `keyHash = SHA256(0x02 || namespaceHash || keyMaterial)`

(R19/§4.2). Table leaves use the table name as domain tag; `pos_state` leaves
use `pos_state:<service>`; synthetic entries use the A.8/A.9/A.11 domain tags.

`ROW_HASH` = `SHA256("BIGT-ROW-V1" || canonical(included columns))`. Leaf

value = canonical encoding (§4.2) of the listed included value columns in

DDL order; key columns are not repeated in the value. Excluded columns are

never in the root (node-local, wall-clock, pending or derived helpers).


### A.2 SQL tables

| Table | Defined at | Class | Namespace | Leaf key | Included value columns (types) | Excluded / not in root | Notes |
|---|---|---|---|---|---|---|---|
| `access_grant` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `address` varchar(255), `createTime` bigint |  |
| `access_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `accessToken` varchar(255), `pubKey` TEXT, `refreshTime` bigint |  |
| `accountBalance` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | core | n/a | n/a | `id` SERIAL PRIMARY KEY, `address` varchar(255), `tokenid` TEXT, `coinvalue` BYTEA NOT NULL, `time` bigint, `lastblockhash` BYTEA NOT NULL, `address_tokenid_md5` UUID NOT NULL | View aggregate of outputs; rebuilt after import, never in the immutable root. |
| `actionadmission` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Node-local | module:orders | n/a | n/a | `txhash` BYTEA PRIMARY KEY, `owner` VARCHAR(16) NOT NULL, `inserttime` BIGINT NOT NULL, `blockhash` BYTEA | Mempool/action-admission lease; owner and inserttime are wall-clock and node-local. |
| `anchor` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | bridge | `blockHash` | `chainId` varchar(255) NOT NULL, `eventId` varchar(255), `l1RewardHeadHash` varchar(255) NOT NULL, `l1Height` bigint NOT NULL, `confirmedRoot` varchar(255), `signatureHex` TEXT, `signatureHexList` TEXT, `spvProofHex` TEXT, `burnJson` TEXT | `confirmed` boolean NOT NULL DEFAULT false (local confirmation flag; canonical at-C confirmation derived from `blockHash` on `ancestry(C)`, R18) | Bridge anchor rows; `blockHash` must be on `C` ancestry (`A.6`). Permanently carried full-state (R20): no time/chain window; activity-driven growth measured in the Phase 0.5 baseline. |
| `attestation_votes` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `blockhash` BYTEA NOT NULL, `pubkey` BYTEA NOT NULL, `weight` BIGINT NOT NULL, `slot` BIGINT NOT NULL, `id` SERIAL PRIMARY KEY, `inserted` TIMESTAMP DEFAULT CURRENT_TIMESTAMP, `pubkey_blockhash_md5` UUID NOT NULL | GHOST LMD fork-choice vote view written from gossip on receipt (`GhostService.java:258-303`, `reloadForkChoiceFromStore` `:219-255`), not chain-confirmed; node-local views differ. Reset on import; not in root. |
| `batchblock` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `inserttime` TIMESTAMP NOT NULL |  |
| `blocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include (windowed R15, R20) | core | `hash` | `height` bigint NOT NULL, `prevblockhash` BYTEA NOT NULL, `prevbranchblockhash` BYTEA NOT NULL, `blocktype` VARCHAR(50) NOT NULL, `chainlength` bigint NOT NULL, `confirmingbeacon` BYTEA, `slot` bigint NOT NULL DEFAULT -1 (new deterministic header column; R4/R27: signed SlotData slot for BEACON, canonical `-1` for non-BEACON) | `block` BYTEA NOT NULL, `chainlengthlastupdate` bigint NOT NULL, `confirmed` boolean NOT NULL (mutable local validation flag; excluded R18), `solid` bigint NOT NULL (mutable local validation flag; excluded R18), `inserttime` bigint NOT NULL | Headers/metadata only; body bytes are optional archive/pruned data and never hashed into the state root. Root/snapshot includes only rows on `ancestry(C)`/floor membership with `chainlength >= C.cl - W_confirmed` and `<= C.cl` (R20/A.6); older header history is committed by the A.9 `hdrchain_anchor`; unconfirmed/orphan/side-branch rows are excluded. `slot` is the retained selector source (R27); a BEACON `-1`/missing slot defers and is never accepted as a valid selector slot. |
| `chainblockqueue` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `hash` BYTEA NOT NULL, `block` BYTEA NOT NULL, `chainlength` bigint NOT NULL, `orphan` boolean, `inserttime` bigint NOT NULL, `parent` BYTEA, `source` BYTEA, `qpriority` integer DEFAULT 1 |  |
| `contractevent` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | module:contract | `blockhash`, `collectinghash` | `contracttokenid` TEXT NOT NULL, `targetcoinvalue` BYTEA, `targettokenid` TEXT, `beneficiaryaddress` varchar(255) NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)`; `spent`/`spenderblockhash` canonical at C from `spenderblockhash` on `ancestry(C)` (A.6). |
| `contracteventcancel` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | module:contract | `blockhash` | `eventblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | `confirmed` boolean NOT NULL (legacy row-validity flag; excluded R18) | `blockhash` on `ancestry(C)`; canonical spent at C (A.6). |
| `contractresult` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | module:contract | `blockhash` | `contracttokenid` TEXT NOT NULL, `contractresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL, `inserttime` bigint NOT NULL | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)` with `chainlength <= C.cl`; `spent`/`spenderblockhash` canonical at C; `inserttime` is block time (A.6). |
| `evm_receipt` | `l1-order-server/src/main/java/net/bigtai/store/ContractStoreBase.java` | Include | module:contract | `blockhash` | `contracttokenid` TEXT NOT NULL, `receipt` BYTEA NOT NULL | `inserttime` bigint NOT NULL (writer `Utils.currentTimeSeconds()`, `ContractStoreBase.java:311`; node-local, excluded from root) | EVM receipt per EVM transaction; EVM world state is in contractresult. Permanently carried full-state (R20): no time/chain window; activity-driven growth measured in the Phase 0.5 baseline. |
| `lockobject` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `lockobjectid` varchar(255) NOT NULL, `locktime` bigint NOT NULL |  |
| `matching` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:orders | ROW_HASH | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL, `blockhash` BYTEA (planned additive owner column, R18/A.6; not in baseline DDL), `chainlength` bigint (planned additive, A.6) | `id` SERIAL | Order matching event analytics; row key is content hash because id is SERIAL and not deterministic. Row has no block link in the baseline DDL, so Phase 1 adds the deterministic owner `blockhash`/`chainlength` at confirm (A.6); a row without an owner link on `ancestry(C)` is not included. |
| `matchingdaily` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | module:orders | n/a | n/a | `id` SERIAL, `matchday` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `avgprice` __MONEY__ NOT NULL, `totalQuantity` __MONEY__ NOT NULL, `highprice` __MONEY__ NOT NULL, `lowprice` __MONEY__ NOT NULL, `open` __MONEY__ NOT NULL, `close` __MONEY__ NOT NULL, `matchinterval` varchar(255) NOT NULL, `inserttime` bigint NOT NULL | OHLC analytics derived from matching events. |
| `matchinglast` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | module:orders | n/a | n/a | `id` SERIAL PRIMARY KEY, `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL, `token_basetoken_md5` UUID NOT NULL | Latest-price analytics derived from matching events. |
| `matchinglastday` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Derived-recompute | module:orders | n/a | n/a | `txhash` varchar(255) NOT NULL, `tokenid` TEXT NOT NULL, `basetokenid` TEXT NOT NULL, `price` __MONEY__ NOT NULL, `executedQuantity` __MONEY__ NOT NULL, `inserttime` bigint NOT NULL | Daily summary derived from matching events. |
| `multisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:payment | `id` | `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `address` varchar(255), `blockhash` BYTEA NOT NULL, `sign` int NOT NULL | none |  |
| `multisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:payment | ROW_HASH | `blockhash` BYTEA NOT NULL, `tokenid` TEXT NOT NULL, `address` varchar(255), `pubKeyHex` TEXT, `posIndex` int, `tokenHolder` int NOT NULL DEFAULT 0 | `id` SERIAL PRIMARY KEY |  |
| `myserverblocks` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `prevhash` BYTEA NOT NULL, `hash` BYTEA NOT NULL, `inserttime` bigint |  |
| `notification_delivery` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java` | Node-local | module:notification | n/a | n/a | `id` BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, `subscriptionid` VARCHAR(64) NOT NULL, `txhash` VARCHAR(128) NOT NULL, `eventid` VARCHAR(64) NOT NULL, `event` VARCHAR(64) NOT NULL, `payload` TEXT NOT NULL, `state` VARCHAR(16) NOT NULL, `attempts` INTEGER NOT NULL, `nextattempt` BIGINT NOT NULL, `lasterror` VARCHAR(1024), `createdtime` BIGINT NOT NULL, `deliveredtime` BIGINT, `claimedat` BIGINT, `claimedby` VARCHAR(64) |  |
| `notification_nonce` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java` | Node-local | module:notification | n/a | n/a | `nonce` VARCHAR(128) PRIMARY KEY, `createdtime` BIGINT NOT NULL |  |
| `notification_subscription` | `bigt-ai-servercore/src/main/java/net/bigtai/notify/NotificationStore.java` | Node-local | module:notification | n/a | n/a | `id` VARCHAR(64) PRIMARY KEY, `address` VARCHAR(255), `txhash` VARCHAR(128), `tokenid` VARCHAR(128), `callbackurl` VARCHAR(2048) NOT NULL, `event` VARCHAR(64) NOT NULL, `finality` VARCHAR(16) NOT NULL, `active` BOOLEAN NOT NULL, `consecutivefailures` INTEGER NOT NULL, `createdtime` BIGINT NOT NULL, `lastsuccesstime` BIGINT, `lastscannedtime` BIGINT, `cursorchainlength` BIGINT NOT NULL, `cursorhash` VARCHAR(128), `pubkey` TEXT NOT NULL |  |
| `ordercancel` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:orders | `blockhash` | `orderblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `time` bigint NOT NULL | `confirmed` boolean NOT NULL (legacy row-validity flag always true; excluded R18) | `blockhash` on `ancestry(C)`; canonical spent at C (A.6). |
| `orderresult` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Include | module:orders | `blockhash` | `orderresult` BYTEA NOT NULL, `prevblockhash` BYTEA NOT NULL, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `rewardchainlength` bigint NOT NULL, `chainlength` bigint NOT NULL | `confirmed` boolean NOT NULL (mutable local flag; excluded R18); `inserttime` bigint NOT NULL (writer `record.getTime()`, `OrderPostgreSQLFullBlockStore.java:745`; no in-tree main producer proves block time, so excluded from root) | `blockhash` on `ancestry(C)` with `chainlength <= C.cl`; canonical spent at C (A.6). |
| `orders` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:orders | `blockhash`, `collectinghash` | `offercoinvalue` __MONEY__ NOT NULL, `offertokenid` TEXT, `targetcoinvalue` __MONEY__, `targettokenid` TEXT, `side` varchar(255), `beneficiaryaddress` TEXT, `beneficiarypubkey` BYTEA, `validToTime` bigint, `validFromTime` bigint, `orderbasetoken` TEXT, `tokendecimals` int, `price` __MONEY__, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)`; unspent always included, spent included iff spender on `ancestry(C)` with `spender.cl >= C.cl - W_confirmed`; canonical spent/spender at C (A.6). Spent-order pruning is Appendix B. |
| `outputs` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | core | `hash`, `outputindex`, `blockhash` | `coinvalue` BYTEA NOT NULL, `scriptbytes` BYTEA NOT NULL, `toaddress` varchar(255), `addresstargetable` bigint, `coinbase` boolean, `tokenid` TEXT, `fromaddress` varchar(255), `memo` TEXT, `minimumsign` bigint NOT NULL, `time` bigint, `spent` boolean NOT NULL, `spenderblockhash` BYTEA | `spendpending` boolean NOT NULL, `spendpendingtime` bigint, `spendpendingtxhash` BYTEA (ALTER TABLE in OrderPostgreSQLFullBlockStore), `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | Consensus UTXO fields; pending-spend and local confirmation columns excluded. `blockhash` on `ancestry(C)`; canonical spent/spender at C (spender on `ancestry(C)` at `<= C.cl`), spent rows windowed by `spender.cl >= C.cl - W_confirmed` (A.6). |
| `outputsmulti` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:payment | `hash`, `outputindex`, `toaddress` | (key alone) | none | Multisig output index tied to UTXO state. |
| `paymultisign` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:payment | `orderid` | `tokenid` TEXT NOT NULL, `toaddress` varchar(255) NOT NULL, `blockhash` BYTEA NOT NULL, `amount` BYTEA, `minsignnumber` bigint, `outputHashHex` varchar(255), `outputindex` bigint | none |  |
| `paymultisignaddress` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:payment | ROW_HASH | `orderid` varchar(255) NOT NULL, `pubKey` TEXT, `sign` int NOT NULL, `signIndex` int NOT NULL, `signInputData` BYTEA | `id` SERIAL PRIMARY KEY |  |
| `pos_state` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | core | `service`, `key` | `value` BYTEA | `id` SERIAL PRIMARY KEY, `service_key_md5` UUID NOT NULL | Container; only Include services (A.3/A.7) are copied; Node-local/Derived services are not in the root. Each Include service leaf uses its own A.3/A.8 namespace and domain tag `pos_state:<service>`; this container row's `core` namespace is not a leaf namespace. |
| `security_entitlement` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Include | module:security | `actionid`, `addresshash` | `address` TEXT, `amount` BYTEA NOT NULL, `proof` TEXT, `claimed` boolean NOT NULL DEFAULT false, `claimblockhash` BYTEA, `claimtxhash` BYTEA | none |  |
| `security_snapshot` | `l1-order-server/src/main/java/net/bigtai/store/OrderPostgreSQLFullBlockStore.java` | Include | module:security | `actionid` | `tokenid` TEXT NOT NULL, `recordchainlength` BIGINT NOT NULL, `blockhash` BYTEA, `holdercount` BIGINT NOT NULL, `totalamount` BYTEA NOT NULL, `merkleroot` TEXT NOT NULL, `registrarsignature` TEXT | `createdtime` BIGINT NOT NULL | createdtime is System.currentTimeMillis()/1000 (node-local) and excluded. Permanently carried full-state (R20): no time/chain window; activity-driven growth measured in the Phase 0.5 baseline. |
| `settings` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `name` varchar(32) NOT NULL, `settingvalue` BYTEA |  |
| `snapshot_apply_state` | planned (A.10; created in every store implementing `SnapshotImportStore`) | Node-local | core | n/a | n/a | `store_name` VARCHAR(64) PRIMARY KEY, `applied_snapshot_id` BYTEA NOT NULL, `applied_checkpoint_hash` BYTEA NOT NULL, `applied_checkpoint_chainlength` BIGINT NOT NULL | Store-local applied-floor marker written in the same transaction as `swapStaged(snapshotId)` or a local floor-advance marker update; equals the current `snapfloor/floor` identity (`snapshotId`, checkpoint hash, chainlength; `snapshotId=ZERO_HASH` for a local `floorSource=0` floor), reconciled idempotently to the current floor when no `PREPARED`/`COMMITTED` journal exists (A.10/B24). Node-local, never in root/imported, kept with the floor. |
| `snapshot_staging` | planned (A.10; created in every store implementing `SnapshotImportStore`) | Node-local | core | n/a | n/a | `snapshot_id` BYTEA NOT NULL, `store_name` VARCHAR(64) NOT NULL, `domain` VARCHAR(64) NOT NULL, `row_ordinal` BIGINT NOT NULL, `leaf_key` BYTEA NOT NULL, `leaf_value` BYTEA NOT NULL, `row_hash` BYTEA NOT NULL, PRIMARY KEY (`snapshot_id`, `store_name`, `domain`, `leaf_key`) | Per-store import staging area `(snapshotId, storeName)` (R24/A.10); `domain` is the A.8 domain tag, `leaf_key` the A.1 key bytes, `leaf_value` the canonical value bytes, `row_hash` the A.10 stage-row hash. Node-local, never in root/imported; orphan rows are enumerated by `snapshot_id` and discarded on recovery/after the completion transaction clears the journal. |
| `social_group_members` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java` | Derived-recompute (R6a) | module:social | n/a | n/a | `group_id` VARCHAR(64) NOT NULL, `member_hash` VARCHAR(64) NOT NULL, `member_did` TEXT NOT NULL, `role` VARCHAR(8) NOT NULL DEFAULT 'member', `status` VARCHAR(16) NOT NULL DEFAULT 'active' | Projection of the `social_group_ops` log, rebuilt by `SocialGroupStore.rebuildLocked` (replay in `(chainlength, txindex, blockhash)` order) whenever the log moved: after an import, after a restart (`createTables` recreates the projection empty) or after a branch unwind. Not in the root; never imported. |
| `social_groups` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java` | Derived-recompute (R6a) | module:social | n/a | n/a | `group_id` VARCHAR(64) PRIMARY KEY, `owner_did` TEXT NOT NULL, `policy` VARCHAR(8) NOT NULL DEFAULT 'open' | Projection of the `social_group_ops` log (same rebuild rule as `social_group_members`). Not in the root; never imported. |
| `social_group_ops` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java` | Include | module:social | `blockhash`, `txindex` | `chainlength`, `op_type`, `from_did`, `to_ref`, `group_id`, `policy` | none | Append-only log of the accepted `social.group*` records of **confirmed** blocks, one row per record, written at block confirmation (`SocialGroupConfirmation.confirmBlock`), idempotent per `(blockhash, txindex)`; appended from confirmed block data so every node derives the same rows, at-C filtered by the owning block (R18), full-state (the whole log is carried so a snapshot node can rebuild the projection). Vetoed by `checkPreConfirm` when the state machine rejects an op. |
| `social_group_projection` | `l1-social-server/src/main/java/net/bigtai/l1/social/SocialGroupStore.java` | Node-local | module:social | n/a | n/a | `id` INTEGER PRIMARY KEY, `ops_count` BIGINT NOT NULL, `ops_chainlength_sum` BIGINT NOT NULL, `ops_txindex_sum` BIGINT NOT NULL | Rebuild marker for the derived projection: the log aggregate (`COUNT(*)`, `SUM(chainlength)`, `SUM(txindex)`) the projection was last built from. Not in the root; not imported; clearing it forces a rebuild. |
| `spend_index` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | core | `hash`, `outputindex`, `blockhash`, `confirmingbeacon` | `spenderblockhash` BYTEA NOT NULL, `confirmedchainlength` bigint NOT NULL | none | Same prune predicate as outputs; proves spent/absence and no resurrection. |
| `stake_bond_burns` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | stake | `blockhash`, `txhash`, `outputindex`, `burned_by` | `burned_at` bigint NOT NULL | none | Permanently carried full-state (R20): no time/chain window; activity-driven growth measured in the Phase 0.5 baseline. |
| `stake_bonds` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | stake | `blockhash`, `txhash`, `outputindex` | `pubkey` BYTEA NOT NULL, `amount` bigint NOT NULL, `activated_epoch` bigint NOT NULL DEFAULT -1, `burned_at` bigint DEFAULT NULL, `burned_by` bytea DEFAULT NULL | none |  |
| `stake_deposits` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | stake | `pubkey` | `amount` BIGINT NOT NULL, `withdrawal_credentials` BYTEA, `activated_epoch` BIGINT DEFAULT -1, `slashed` BOOLEAN DEFAULT FALSE, `exiting` BOOLEAN DEFAULT FALSE, `withdrawable_epoch` BIGINT DEFAULT -1, `blockhash` BYTEA, `txhash` BYTEA, `refund_lock` BOOLEAN DEFAULT FALSE, `randao_commitment` BYTEA | `id` SERIAL PRIMARY KEY, `pubkey_md5` UUID NOT NULL | Validator deposit/activation/slash/exit state; id and md5 helper excluded. |
| `subtangle_permission` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `pubkey` varchar(255) NOT NULL, `userdataPubkey` varchar(255) NOT NULL, `status` varchar(255) NOT NULL | HTTP-managed local permission (`BaseDispatcherController.java:777,791`, `SubtanglePermissionService.java:25-40`), not written by block confirmation; reset/reinitialise on import; not in root. |
| `tokens` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | token | `blockhash` | `tokenid` TEXT NOT NULL, `tokenindex` bigint NOT NULL, `amount` BYTEA, `tokenname` varchar(100), `description` varchar(5000), `domainname` varchar(100), `signnumber` bigint NOT NULL, `tokentype` int, `tokenstop` boolean, `prevblockhash` BYTEA, `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `tokenkeyvalues` BYTEA, `revoked` boolean, `language` char(2), `classification` varchar(255), `domainpredblockhash` varchar(255) NOT NULL, `decimals` int | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | `blockhash` on `ancestry(C)`; `spent`/`spenderblockhash` canonical at C from spender on `ancestry(C)` (A.6). |
| `transactionstatus` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Node-local | core | n/a | n/a | `txhash` BYTEA NOT NULL, `status` varchar(20) NOT NULL, `blockhash` BYTEA, `chainlength` bigint, `address` varchar(64), `createdtime` bigint NOT NULL, `updatedtime` bigint NOT NULL |  |
| `txreward` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include (windowed R15, R20) | core | `blockhash` | `spent` boolean NOT NULL, `spenderblockhash` BYTEA, `prevblockhash` BYTEA NOT NULL, `chainlength` bigint NOT NULL | `confirmed` boolean NOT NULL (mutable local flag; excluded R18) | Reward/confirmation chain ledger; root/snapshot includes rows on `ancestry(C)`/floor membership with `chainlength >= C.cl - W_confirmed` and `<= C.cl` (R20/A.6); pre-window history is committed by `hdrchain_anchor` (A.9); canonical spent at C. |
| `userdata` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | module:payment | ROW_HASH | `blockhash` BYTEA NOT NULL, `dataclassname` varchar(255) NOT NULL, `data` BYTEA NOT NULL, `pubKey` TEXT, `blocktype` bigint | `id` SERIAL PRIMARY KEY | Chain-created user data; serial id excluded and content-hash row key used. Permanently carried full-state (R20): no time/chain window; activity-driven growth measured in the Phase 0.5 baseline. |
| `vault` | `bigt-ai-servercore/src/main/java/net/bigtai/store/PostgreSQLFullBlockStore.java` | Include | bridge | `chainId`, `utxoBlockHash`, `utxoIndex` | `pegInBlockHash` varchar(255), `amount` bigint NOT NULL, `tokenIdHex` TEXT, `ownerAddress` varchar(255), `spent` boolean NOT NULL DEFAULT false | none (spent is canonical at C from the confirming release block on `ancestry(C)`) | Bridge vault rows (peg-in/replay/peg-out state). `pegInBlockHash` on `ancestry(C)` at `<= C.cl`; rows created for an unconfirmed/tip-ahead lock are excluded; canonical spent at C (A.6). |

**Drop and retired names.** `multisignby` and `tipsqueue` appear only in the
legacy `DROP TABLE` list (`DatabaseFullBlockStoreBase.java:102,123`), are not
created by current DDL, and are Drop if ever found. A module table on a chain
where that module is declared not selected is covered by the signed
module-selection manifest as Drop; no silent absence is allowed.


### A.3 `pos_state` services

Every Include service's canonical position/membership at C (including
canonical singletons) is defined in Appendix A.7; a service or prefix with no
A.7 row is not Include. `valkey` is Derived-recompute, `slash`,
`consensusinvalid`, the `stake_bonds` service and `withdraw/cursor` are
Node-local, and `randao`/`leak`/`withdraw` are Mixed (prefix-split).

| Service | Class | Namespace | Key patterns | Value encoding | Notes |
|---|---|---|---|---|---|
| `ancckpt` | Derived-recompute | lookback | `idx_<beaconHex>`, `fold_<beaconHex>`, `osum_<beaconHex>`, `floor_<checkpointHashHex>` | UTF-8 text index/fold/outcome summary; `floor_` is the R17 `V\|2` terminator record (`AncestryCheckpointIndex.java:39-41,79,87`) | Best-effort cache; write failures debug-skipped, cleared on unwind; never in root. Snapshot import MUST seed the deterministic `floor_<C>` terminator (R17, §5.2) derived from the imported signed lookback state and windowed `brfact` rows; `walkFacts`/`finalityOnAncestry` consume it and stop at `C`, never walking below `C` over missing bodies or pre-window `brfact` rows |
| `brfact` | Include (windowed R15) | lookback | `b_<beaconHex>`, `a_<blockHex>`, `xn_<blockHex>`, `xi_<pubkeyHex>:<nonce>:<blockHex>`, `ti_<blockHex>`, `tx_<sha256(identity)>_<blockHex>` | fact/action/nonce text or 32-byte block hash bytes (`BranchFacts.java:42,92-95,101,384,387`) | Consensus branch facts and lifecycle facts. Windowed Include: key block must be on `ancestry(C)` at `<= C.cl` (R18), and position is the `blocks` header chainlength of the block hash embedded in the key; root includes only `position >= C.cl - W_confirmed` (Appendix A.4); pre-window rows are not imported and may be deleted (B16) |
| `postx` | Include | stake | `x_<blockHex>`, `b_<beaconHex>_<blockHex>`, `p_<confirmingBeaconHex>_<blockHex>` | kind UTF-8 (`BLOCKTYPE[\|applyEpoch]`); pending = 89-byte binary 3×i64 + 2×32-byte hash + boolean byte (legacy 80 bytes) (`PosTransitionService.java:51,59,725,1103,1349`) | Pending/deferred transitions and `x_` applied markers |
| `valkey` | Derived-recompute | validator | `<hex160(sha256hash160(pubkey))>` | raw ML-DSA validator pubkey bytes (2592) (`ValidatorPubkeyStore.java:36-60`) | Compact-beacon pubkey lookup; rebuilt after import from `stake_deposits` rows on `ancestry(C)` at `<= C.cl`. Lazy lookup fallback (`ValidatorPubkeyStore.remember` `:36-40,57`) and stored side-branch STAKE keys (`StakeService.rememberStakeKey` `:695-715`) have no on-ancestry owner and are ignored; **not in the root** |
| `ordersettle` | Include | module:orders | `<beaconHashHex>` (`beacon.toString()`) | concatenated sorted 32-byte reference hashes (`ServiceBaseOrder.java:82,151,200-213`) | Module: orders settlement references |
| `posslash_ev` | Include | stake | `a_<evidenceHex>`, `a_b_<beaconHex>_<evidenceHex>`, `c_<evidenceHex>_<blockHash>`, `v_<pubkeyHex>_<blockHash>` | applied/candidate/validator marker = 32-byte block hash bytes (`StakeService.java:4606-4612,5591-5622,6115-6143`) | Slash evidence ownership/applied markers |
| `posslash` | Include | stake | `<pubkeyHex>` (legacy) and `<pubkeyHex>:<confirmingBeaconHash>` (branch-keyed, preferred; `StakeService.java:4023-4038`) | UTF-8 `<position>:<generation>` (`ledgerValue` `StakeService.java:4041-4044`; legacy parse accepts bare `<position>`, `:2122-2137`) | Earliest slash position ledger. Branch-keyed rows are written for the confirming beacon by `recordSlashConfirmedAt` (`:3027-3039`, call `:3034`) and are what `slashChainlengthOnAncestry` (`:4206-4240`) and `ledgerHasPositionOnAncestry` (`:4261-4292`) read under prefix `<pubkeyHex>:`; in current local code `sawBranchRecord` suppresses the legacy row when any branch row exists on the prefix (`:4236-4238`) regardless of ancestry, while A.7 defines the canonical at-C criterion (legacy member only when no **on-ancestry** branch row exists) and requires implementation to canonicalize this check. A.7 defines at-C membership of both key forms; branch rows of an unconfirmed beacon are removed by the unwind path `clearBranchLedgersForBeacon` (`:4077-4100`, B10) |
| `slashout` | Include | stake | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 pipe-separated outcome fields (`StakeService.java:5343,5425-5445`) | Per-confirming-block slash outcome |
| `slashprogress` | Include | stake | `<confirmingAnchorHex>\|<slashingBlockHash>` (or `<slashingBlockHash>`) | UTF-8 `seized\|penalty\|minted` (`StakeService.java:5979-5998,6032`) | Resume record for deferred slash mint |
| `slash` | Node-local | stake | `attv_<pubkeyHex>_<slot>_<targetEpoch>_<targetCheckpoint>` | UTF-8 pipe-separated serialized AttestationData (`SlashingService.java:48,259-290,315-358`) | Gossip-recorded equivocation vote history for local slashing detection. Recorded for every received gossip attestation including stale/conflicting votes before chain inclusion (`SlashingService.java:952-1047,315-358`); pruned by node-local chain epoch (`PRUNE_LOOKBACK_EPOCHS = 20`, `:47,297,336-347`) and capped by `MAX_VOTE_HISTORY = 4096` (`:48,352-354`); key has no on-ancestry owner, so nodes with different gossip subsets differ. **Never in the root and not carried**; reset on import and rebuilt from live gossip/lookback; applied slashes are chain state in `posslash`/`posslash_ev`/`slashout`/`slashprogress`/`stake_deposits`. Cleanup exception B20 |
| `slotmap` | Include | lookback | `beacon_<slot>` | 32-byte beacon hash bytes (`ServiceVerifyReward.java:255,413,1293`) | Lookback-scoped per-slot confirmed beacon marker |
| `stakeact` | Include | stake | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 activation epoch decimal (`StakeService.java:1356-1374,1524,1648-1650`) | Churn-adjusted activation fact |
| `stakeconf` | Include | stake | `<stakeBlockHash>`, `<stakeBlockHash>:<confirmingBeaconHash>` | UTF-8 confirming chainlength decimal (`StakeService.java:1347-1358,1583,1654`) | Per-branch confirmation ledger |
| `pospreimg` | Include | stake | `<hex(blockHash)>` | UTF-8 `slashed\|exiting\|withdrawableEpoch` (`StakeService.java:7505-7547`) | Exact lifecycle pre-image for unwind |
| `withdraw` | Mixed (prefix-split) | stake | Node-local: `cursor`. Include: `rel_<epoch>`, `relb_<branchKey>_<epoch>`, `brel_<pubkeyHex>:<generationHex>:<anchorHash>`, `wrel_<beaconHex>_<pubkeyHex>`, `bondrel_<blockHash>_<txHash>_<index>`, `wep_<beaconHex>_<epoch>` | empty marker, UTF-8 epoch/CSV, `v2\|...` pipe fields, UTF-8 release epoch (`StakeService.java:95-106,2356,3137-3145,7790-8060,8840-8870`) | Include prefixes are lookback-scoped withdrawal/churn release state (window/position A.4/A.7). `cursor` is a legacy local progress key with no main-code writer or caller (`StakeService.java:106,8793-8806`): **Node-local**, never in the root, not imported |
| `randao` | Mixed (prefix-split) | stake | Include: `fseed`, `fsep`. Derived-recompute: `withheld_<010d boundaryEpoch>_<pubkeyHex>` | `fseed` 32-byte finalized checkpoint hash; `fsep` UTF-8 epoch; withholding marker UTF-8 `empty`/`invalid` (`RandaoService.java:100-101,143-150,532-534,626-639`) | `fseed`/`fsep` are canonical singletons whose at-C values are derived from `C`'s ancestry (latest finalized checkpoint on `ancestry(C)` at `<= C.cl`, A.7), never copied from a node's locally persisted finality. `withheld_*` is diagnostic evidence derived from included boundary attestations: never read by consensus, write failures swallowed at debug (`:626-639`), so node row sets can differ; **not in the root**, rebuilt from included boundary attestations / reset on import |
| `stake_bonds` | Node-local | stake | `seeded_at_epoch` | UTF-8 `1` (`StakeService.java:2141-2142,2157-2193`) | Local bond-set migration marker written as `1` after a node-local scan of stored STAKE blocks (`getStakeBlocksAbove`); not chain state and not an activation epoch value. **Never in the root and not carried**; reset on import (the scan re-runs). Distinct from the `stake_bonds` SQL table, which stays Include |
| `bridge_confirm` | Include | bridge | `c\|<beaconHex>`, `cs2\|<beaconHex>`, legacy `cs\|<beaconHex>` | binary framed int/count/32-byte hashes (`BridgeLightClientCommitments.java:54-69,285-305,405-432`) | Confirmed-reference delta and cumulative snapshot |
| `bridge_light_client` | Node-local | bridge | `current:<chainId>`, `history:<chainId>:<epoch>:<key>`, `bootstrap:<chainId>`, `bootstrap_history:<chainId>:<epoch>` | JSON/binary light-client checkpoint, per-epoch history and bootstrap anchors (`BridgeLightClientStore.java:82-95,180-200,300-400`) | The order node's mirror of the **source** (L0) chain, written by the light-client sync (`BridgeLightClientStore.java:1676`), not by this chain's blocks. Two nodes at different sync points differ, so it is never in the root and is not carried by a snapshot; a node that joins from a reset snapshot re-syncs it from L0. Cleanup is node-local (B7a family). |
| `bridge_certificate` | Node-local | bridge | `cert:<sourceChainId>:<sourceEpoch>:<...>` (`BridgeProofService.CERTIFICATE_PREFIX`, `BridgeProofService.java:74,512,1085`) | binary framed certificate chain bundle per source epoch/link (`BridgeProofService.java:237,260,1226-1240`) | Cached L0 proof certificates minted to answer bridge proofs; a cache over external-chain data with wall-clock/budget eviction (`BridgeProofService.java:516-523,1088-1100,1192`), not this chain's confirmed state. Never in the root, not carried by a snapshot, re-minted on demand. |
| `consensusinvalid` | Node-local | core | `<blockHash>\|<prevRewardHash>\|<chainlength>` (or DAG fallback `<blockHash>\|<prevBlockHash>\|<prevBranchBlockHash>\|<height>`) | UTF-8 `wire=<artifactKey>;reason=<reason>` (`BlockStoreService.java:1196,1206-1268`) | Durable exact-context verdict cache for invalid blocks, matching `reject` (`:1191,1341-1376`). An invalid block is never on any confirmed ancestry, so no row can satisfy R18; deterministic validation still rejects after a reset. **Never in the root and not carried**; cleanup/local retention exception B22 |
| `posexit` | Include | stake | `<pubkeyHex>` (legacy) and `<pubkeyHex>:<confirmingBeaconHash>` (branch-keyed, preferred; `StakeService.java:4023-4038`) | UTF-8 `<position>:<generation>` (`ledgerValue` `StakeService.java:4041-4044`; legacy parse accepts bare `<position>`, `:2122-2137`) | Earliest exit position ledger. Branch-keyed rows are written for the confirming beacon by `recordExitConfirmedAt` (`:3042-3068`, call `:3066`) and are what `ledgerHasPositionOnAncestry` (`:4261-4292`) reads under prefix `<pubkeyHex>:`; in current local code `sawBranchRecord` suppresses the legacy row when any branch row exists on the prefix (`:4290-4292`) regardless of ancestry, while A.7 defines the canonical at-C criterion (legacy member only when no **on-ancestry** branch row exists) and requires implementation to canonicalize this check. A.7 defines at-C membership of both key forms; branch rows of an unconfirmed beacon are removed by the unwind path `clearBranchLedgersForBeacon` (`:4077-4100`, B10) |
| `exitnonce` | Include | stake | `<pubkeyHex>:<nonce>` | 32-byte block hash bytes (`StakeService.java:295,7608,7704`) | Per-validator exit nonce binding |
| `casper` | Node-local | lookback | `ckpt_<epoch>`, `vote_<vkey>`, `src_<vkey>`, `tgt_<vkey>`, `beacon_<vkey>`, `evotes_<vkey>`, `eq_<010d epoch>_<vkey>`, `ceq_<010d epoch>_[<anchor>_]<vkey>`, `jstate_<epoch>_<freeze>` | UTF-8 checkpoint `hash,justified,finalized`; BigInteger slot bytes; 32-byte hashes; UTF-8 `epoch:target:source;...`; UTF-8 `chain` marker; UTF-8 justification `freeze,csv` (`CasperService.java:752,1993-2002,2272,2315-2331,5580-5595`) | Finality/justification/equivocation **caches only; never in the root**. `vote_`/`src_`/`tgt_`/`beacon_` are written from first-seen gossip (`CasperService.java:1993-2002`), `evotes_` is persisted from node-local maps with the local finality floor (`:2252-2272`, reload `:238-254`), `eq_` is gossip evidence (`noteVoteTarget` `:2407-2445`), and `ckpt_`/`ceq_`/`jstate_` are best-effort derived caches (`:752,7696,2481-2520,5580-5595`). Nodes at different finality/gossip/restart stages differ. Reset on import; rebuild `ckpt_`/`ceq_`/`jstate_` from canonical `lookback` entries; gossip prefixes repopulate live. Cleanup is node-local (B8/B8a/B8b/B14, B18/B19), not a root boundary. |
| `leak` | Mixed (prefix-split) | stake | Node-local: `pending_<epoch>`. Include (windowed R15): `leakb_<epoch>`, `owner_<boundaryHash>`, `delta_<epoch>_<pubkey>`, `done_<epoch>_<pubkey>`, `revert_<...>`, `brevert_<epoch>_<pubkey>`, `base_<epoch>_<boundaryHash>`, `baseupto_<epoch>_<boundaryHash>`, `applied_epoch_<epoch>`, `cover_<epoch>`, `fstate_<epoch>_<freeze>`, `leakburn_<blockHash>_<txHash>_<index>` | boundary hash 32 bytes; markers `{1}`; UTF-8 epochs/fields; leak record binary `encodeLeakRecord`; UTF-8 `pubkey\|amount\|position` (`CasperService.java:3605-3650,3776-3985,4005-4085,4495-4505,6483-6492`) | Include keys are in-flight inactivity leak state (position/window A.4/A.7). `pending_<epoch>` is a **Node-local** deferral marker written only when the local finality/lookback cannot evaluate the leak (`CasperService.java:3859-3869`) and deleted when it can (`:3788,3882,3995,6935`); its presence depends on the local deferral stage, so it is never in the root and not carried; reset on import; cleanup exception B21. Leak bond/creation checks are fail-closed: an unknown creation block or kind, unknown confirmation position, missing ancestry step or terminal/cyclic ancestry defers (`TransientCheckException`) instead of assuming the bond exists or does not |
| `refout` | Include | lookback | `sum\|<beaconHex>`, `<beaconHex>\|<W\|L>\|<keyHash>\|<blockHash>` | framed UTF-8 summary `B\|1\n...E\|<sha256>\n`; 32-byte block hash (`ReferenceVerdicts.java:617-627,940-970,1018-1026`) | Branch-indexed deterministic reference outcomes |
| `payoutscan` | Derived-recompute | module:predictions | `<chainId>:<startResultHash>:<contractid>:<beneficiaryLower>` | 32-byte cursor hash (ZERO_HASH = complete) or absent (`PredictionContractExecutor.java:1611-1636`) | Payout scan progress cursor; rebuildable from included contract events; never in root |
| `reject` | Node-local | core | `<hex(sha256.twice(wireBytes))>` | UTF-8 reason (`BlockStoreService.java:1191,1198,1346-1373`) | Exact-wire admission rejection cache; deterministic revalidation still rejects |
| `genseed` | Include | stake | `<stakeBlockHash>`, `p_<pubkeyHex>` | UTF-8 seed amount; UTF-8 `<amount>\|<stakeBlockHash>` (`StakeService.java:453-467`) | Genesis seed replacement state |
| `duty` | Node-local | validator | `proposed_slot`, `attested`, `attestation_guard_<sha256(pubkey)>`, `bridge_sidecar_<sha256(pubkey)>_<chainIdHex>_<targetEpoch>`, `snapshot_vote_<sha256(pubkey)>_<epoch>` | UTF-8 slot/text; JSON AttestationData; UTF-8 bridge digest (`ValidatorDutyService.java:215-295,562,604-686,1217-1232`); `snapshot_vote_*` is the A.12 `SnapshotVoteGuard` record | Validator-local slashing-protection guard; **not in the root and never carried in a snapshot** (a snapshot from validator A cannot carry B's guard and still protects nothing on the restored node). On import reset; a validator using key K reconstructs K's chain-visible duty history from committed lookback state (`reconstructChainVisibleDutyHistory`) and seeds local rows, or fails closed and requires a per-validator out-of-band guard import for K only (operator-authenticated, logged, never part of FSS/root). `snapshot_vote_<sha256(pubkey)>_<epoch>` is the R25/A.12 durable one-digest-per-checkpoint guard (atomic check/write before signature; conflict refused; unreadable fails closed; reset on import with restored-validator acknowledgement rule). Tests in §16.3. |
| `posvalidators` | Include | lookback | canonical `validators_<epoch>_<boundaryBeacon>_chain` only; shared `validators_<epoch>` and legacy `validators_<epoch>_<boundaryBeacon>` are excluded from root/import (R27) | UTF-8 `;`-joined `pubkeyHex:amount:blockHashHex:randaoCommitmentHex:leaseEndEpoch:withdrawalCredentialsHex:txHashHex:activatedEpoch:seedFlag` (`SlotService.java:1203-1229`, legacy 2/5-field rows fail closed or decode without identity) | Lookback-scoped election validator snapshots; canonical boundary-keyed `_chain` form only (R27/A.7); shared/legacy/sibling rows excluded, missing canonical `_chain` for an in-window epoch defers. Snapshot reads and the non-snapshot seat fallback use the same epoch-basis stake identity: canonical generation or seed identity, immutable withdrawal/tx/activation fields, and cleared mutable slashed/exiting/withdrawable flags |
| `pos` | Mixed (prefix-split) | bridge | Node-local: `slotsight_<slot>`, `usedslot_<slot>` (legacy/pruned range). Include: `issuedlock_<lockKey>`, `issuedlockinfo_<lockKey>`, `bridgeburn_<burnKey>` (bridge replay state) | Node-local: UTF-8 comma-joined block hash hex sightings (`StakeService.java:4947-4970`; `SlotService.java:2303-2304`). Include: 32-byte block hash / pipe-fields (`L1CrosstangleHandler.java:80-88,439-487,657-699`) | `slotsight_` is a local proposal-sighting registry (evidence only, never reorged; excluded from root, reset on import); `usedslot_` has no current main writer (legacy Node-local). The bridge prefixes are chain-derived confirmed replay state written on confirm/rolled back on unconfirm and are Include full-state under R18 (confirming block on `ancestry(C)`). |
| `attestation` | Node-local | core | `att_<020d slot>_<pubkeyHex>` | JSON AttestationData (`CasperService.java:2691-2720`) | Gossip receive cache persisted on accept (`persistFullAttestation` `CasperService.java:2717-2722`) and pruned by wall clock (`SlotService.java:2339-2355`); node subsets differ. **Never in the root and not carried by a snapshot**; reset on import and re-received from peers/embedded lookback. Cleanup is a node-local exception (B7a), not a root boundary. |
| `fee` | Include | core | `<chainId>` | BigInteger.toByteArray() of chain fee surplus (`BlockSaveService.java:500-505`) | Consensus fee accounting state |
| `genesis` | Derived-recompute | core | `validators_digest` | UTF-8 genesis-validator-set digest (`GenesisValidatorSeeds.java:157,190,242`) | Validated against configured seeds at startup |
| `chainlen` | Derived-recompute | lookback | `cl_<chainlength>` | 32-byte beacon hash marker (`ServiceVerifyReward.java:538-541,1301-1302`) | One-confirmed-beacon-per-chainlength marker; rebuilt from headers/lookback |
| `prune` | Node-local | core | `blocks` | 8-byte big-endian chainlength floor (`BlockPruneService.java:34-35,146,188-191`) | Floor carried in snapshot header, not in state root. Distinct from `snapfloor/floor` (R24/A.10), which is the membership/selector floor. |
| `snapfloor` | Node-local | core | `floor`, `journal`, `membership`, `mtree_<moduleName>`, `hdranchain_<anchorChainlength>` | canonical `SnapshotFloor` (A.10) for `floor`; canonical `ImportJournal` (A.10) for `journal`; canonical `FloorMembership` (A.10) for `membership`; canonical compact leaf-only `FloorMembershipImage` (A.10) per module for `mtree_<moduleName>`; canonical `HeaderChainAnchor` (A.10) for `hdranchain_<anchorChainlength>` | Planned Node-local floor metadata, import journal, R21 floor-membership index and durable B23 header-chain anchors (R24/A.10). `floor` is authoritative for the selector, R21 floor membership and `floor_<C>` consistency; `journal` drives the two-phase staging/commit protocol; `membership`/`mtree_<moduleName>` are the authenticated compact floor baseline index (written atomically with `floor`); `hdranchain_<n>` records survive header deletion and are written before B23 deletes. Never in the root/imported, never cleared by cleanup; replaced only by a strictly higher verified floor. |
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
missing/unreadable header = defer, never a guessed filter). **First** apply
the R18 state-at-C predicate (owner block on `ancestry(C)` at `<= C.cl`, or
R21 floor membership below the verified floor; no unconfirmed/orphan/
side-branch rows, canonical mutable fields); then the root at `C` includes
the row iff its window predicate below is true. Cleanup deletes only rows for
which R18/R21 and the same window predicate are false (and never unspent/
full-state rows). Every Include table/service not listed here is full-state
under R18 (Appendix A.6/A.7), except the R20 permanently-carried note below.
Node-local services (`casper`,
`attestation`, `duty`, `snapfloor` including `membership`/`mtree_<module>`,
`slash`, `consensusinvalid`, `stake_bonds` service,
`pos` `slotsight_`/`usedslot_`, `leak` `pending_*`, `withdraw` `cursor`) and
Derived-recompute services (`valkey`, `randao` `withheld_*`, `ancckpt`,
`payoutscan`, `genesis`, `chainlen`) are not in the root and have no window
row; the planned Node-local tables `snapshot_staging`/`snapshot_apply_state`
(A.10) are also never in the root. Their cleanup is an explicit Node-local
exception in Appendix B (B7a, B8/B8a/B8b/B8c, B14, B18, B19, B20, B21, B22,
B24) or no root boundary. `pos`
bridge prefixes (`issuedlock_`, `issuedlockinfo_`, `bridgeburn_`) and
`randao` `fseed`/`fsep` are full-state Include under R18/A.7.

| Table / service | Position function | Root window at C | Cleanup bound / exception |
|---|---|---|---|
| `outputs` | unspent rows: full-state; spent rows: spender block chainlength (`spenderblockhash` header) | unspent always included; spent included iff `spender.cl >= C.cl - W_confirmed` | delete spent rows only with `spender.cl < C.cl - W_confirmed` (same predicate as `spend_index`); never delete unspent |
| `spend_index` | spender block chainlength / `confirmedchainlength` | `confirmedchainlength >= C.cl - W_confirmed` (and spender header in the same range) | delete with the same predicate as spent `outputs`; one transaction with `outputs` (B3) |
| `orders` (spent rows only) | spender block chainlength (`spenderblockhash`) | unspent always included; spent included iff `spender.cl >= C.cl - W_confirmed` | delete spent orders below `C.cl - W_confirmed`; never unspent; no block-time-only predicate |
| `blocks` (headers) | block header `chainlength`; header on `ancestry(C)`/floor membership at `<= C.cl` | `chainlength >= C.cl - W_confirmed`; pre-window history is committed by the A.9 `hdrchain_anchor` | delete/blank only headers below `C.cl - W_confirmed` after the A.9 `hdrchain_anchor` AND a durable `snapfloor/hdranchain_<anchorChainlength>` record (A.10) cover the range (B23); never delete the anchor digest; missing durable anchor/header = defer/keep |
| `txreward` | reward ledger `chainlength`; row on `ancestry(C)`/floor membership at `<= C.cl` | `chainlength >= C.cl - W_confirmed`; pre-window history is committed by `hdrchain_anchor` | delete below `C.cl - W_confirmed` only with the same predicate and a durable `snapfloor/hdranchain_<anchorChainlength>` record covering the range (B23); never above the boundary; missing header/anchor = defer/keep |
| `brfact` | key block header chainlength; key block on `ancestry(C)` <= `C.cl` (R18) | `header.chainlength >= C.cl - W_confirmed` | delete below `C.cl - W_confirmed` only after a verified fold/`floor_<C>` covers the deleted range (B16); never import pre-window rows; missing header = defer/keep |
| `posvalidators` | canonical `validators_<epoch>_<boundaryBeacon>_chain` only (R27); chain epoch parsed from key; canonical boundary beacon on `ancestry(C)` | `epoch >= E_slot(C) - W_epoch` and boundary beacon is the canonical epoch-boundary beacon on `ancestry(C)`; shared `validators_<epoch>`/legacy bare key/sibling rows excluded; missing canonical `_chain` row for an in-window epoch with a canonical boundary defers | delete `< E_slot(C) - W_epoch`; never import shared/legacy/sibling rows |
| `slotmap` | slot parsed from `beacon_<slot>`; beacon on `ancestry(C)` <= `C.slot` | `slot >= C.slot - W_slot` | delete `< C.slot - W_slot` |
| `withdraw` epoch-keyed keys (`rel_`, `relb_`, `wep_`) and block-keyed keys (`brel_`, `wrel_`, `bondrel_`) | chain epoch from key or block/beacon chainlength via `blocks`; branch/block key on `ancestry(C)` <= `C.cl` (A.7) | epoch `>= E_chain(C) - W_epoch` or block chainlength `>= C.cl - W_confirmed` | delete below the same boundary; `cursor` is Node-local legacy (never in root/imported; no cleanup path) |
| `leak` epoch-keyed keys (`leakb_`, `delta_`, `done_`, `revert_`, `brevert_`, `base_`, `baseupto_`, `applied_epoch_`, `cover_`, `fstate_`) and block-keyed `owner_<boundaryHash>`/`leakburn_<blockHash>_<txHash>_<index>` (`pending_<epoch>` is Node-local, not in root) | epoch-keyed: chain epoch from key; block-keyed `owner_`/`leakburn_`: header chainlength of the hash in the key (`blocks`), NOT the `owner_` value epoch; key block on `ancestry(C)` <= `C.cl` (A.7) | epoch `>= E_chain(C) - W_epoch`; block-keyed `header.chainlength >= C.cl - W_confirmed` | delete epoch keys below `E_chain(C) - W_epoch`; delete block-keyed `owner_` and `leakburn_` below `C.cl - W_confirmed` (B15; current code never deletes `leakburn_` and treats `owner_` by value epoch); EXCEPT `delta_*` retained locally while reachable (still root-filtered by the window) and `pending_<epoch>` plus its local basis rows while pending (Node-local, B21); missing header = keep/defer |

All other Include tables/services (including `stake_deposits`,
`stake_bonds` SQL table, `tokens`, `vault`, `matching` while
`prunedPriceTicker` stays disabled,
contract/order/security state, `pos` bridge prefixes, `randao` `fseed`/`fsep`
and `fee` canonical singletons, and other Include `pos_state` services listed
in A.7) are full-state: every row that satisfies R18 (Appendix A.6/A.7) is in
the root and no time- or cleanup-based prune path may delete them. The
explicit non-time-based exceptions are the branch-rollback unwind paths in
Appendix B B10, all invoked only for an unconfirmed beacon during unconfirm
(`PosTransitionService.java:343-349`): `StakeService.clearBranchLedgersForBeacon`
(`StakeService.java:4077-4100`) deletes branch-keyed `posslash`/`posexit` rows
ending in `:<beaconHash>`; `StakeService.clearStakeConfirmationsForBeacon`
(`StakeService.java:1692-1719`) deletes branch-keyed `stakeconf`/`stakeact`
rows for that beacon; `StakeService.clearBranchEffectFactsForBeacon`
(`StakeService.java:4108-4175`) clears that beacon's `refout`/`bridge_confirm`/
`withdraw`/`slashout`/`slashprogress`/`posslash_ev` rows (plus windowed
`brfact` and Derived `ancckpt`). None of these paths may run for a beacon on
or below the finalized `C` ancestry: each must refuse to unwind at or below
finalized `C`, and no other non-time-based delete is allowed on these
full-state Include rows. Reclassified
services/prefixes (`slash`, `consensusinvalid`, `stake_bonds` service, `leak`
`pending_*`, `withdraw` `cursor`, `randao` `withheld_*`, `valkey`) are not in
this set. `blocks`/`txreward` are in the window table above (R20), not this
full-state set. `stake_bond_burns`, `anchor`, `userdata`, `evm_receipt` and
`security_snapshot` are permanently carried full-state (R20): no time/chain
window, but activity-driven growth is measured in the Phase 0.5 baseline and
the 25% target is ratified there.

### A.5 Validator module leaf encoding (R16)

`modules["validator"].root` (the `validatorSetRoot` accessor) is the SMT root
(§4.2) of the active validator set at `C`:

- namespace `validator`; `namespaceHash = SHA256(0x01 || "validator")`;
  domain tag `validator-module` (R19/A.8).
- one leaf per active validator: `keyBytes = pubkey` (raw 2592-byte ML-DSA-87
  key, `PQConstants.java:34`),
  `keyMaterial = u16(16) || "validator-module" || keyBytes`,
  `keyHash = SHA256(0x02 || namespaceHash || keyMaterial)`.
- `valueBytes = u32(len(wb)) || wb || u64(activationIndex)`, where
  `wb = weight.toByteArray()` is the minimal two's-complement big-endian
  positive `BigInteger` (`StakeWeights.effectiveBalance(record)`), and
  `activationIndex` is the 0-based index of the validator in the active set
  sorted by raw pubkey bytes (the R14 QC index).
- leaf/value/internal hash rules are §4.2. Empty-set root is
  `SHA256("BIGT-SMT-EMPTY-V1")` =
  `1dbb21b7874475c45b1dc25b6e1fc31b3450160a8ff156dade8cd849dd4cfcfa`.
- the set is a set, but recomputation MUST use exactly the pinned entries:
  duplicate pubkeys, unsorted input where order is part of the input,
  non-positive weight, an empty anchor/QC set, or more than
  `MAX_ACTIVE_VALIDATORS` (1024) entries is Invalid/refused.
- `BridgeValidatorSetCommitment` (`DOMAIN "bigtai/validator-set/v1"`, flat
  SHA-256 over `{pubkey, weight}` only, `BridgeValidatorSetCommitment.java:23-24,97-120`)
  is the bridge light-client commitment and MUST NOT be used for
  `validatorSetRoot`; no shared encoding unless a new versioned domain that
  includes `activationIndex` is defined.
- Golden vectors (pinned in Phase 1/2 tests): for `weight=1000`, the
  `wb` bytes are `03 e8` and `valueBytes = 00 00 00 02 03 e8 00 00 00 00
  00 00 00 07` for `activationIndex=7`; empty-set root as above; single-entry
  and two-entry SMT roots computed from the §4.2 tree rules.
- Negative tests: unsorted/duplicate/oversized set, wrong `activationIndex`,
  non-canonical weight encoding, substituting the `BridgeValidatorSetCommitment`
  hash, and a validator present in the snapshot but absent from the pinned
  anchor set (must refuse).

### A.6 State-at-C predicate per Include table (R18)

`ancestry(C)` is the unique committed reward chain ending at the finalized
checkpoint `C`, proven by walking retained `blocks` headers / `txreward`
links from `C` (not by mutable local `blocks.confirmed`/`solid` flags) for
owner blocks above the verified floor `F` and within the required floor
distance `F.cl >= C.cl - W_confirmed` (at most `W_confirmed - 1 = 4687` hops
for an owner `> F.cl`; `AncestryFold.MAX_ANCESTRY_WALK = 4096` is per-segment
with `MAX_ANCESTRY_SEGMENTS = 1024`, total 4,194,304, and is not the R21
bound); owner blocks at or below `F.cl`
or below the retained header window use **R21 floor membership** (the compact
leaf-only `FloorMembershipImage`): the row is
included iff it was in the verified floor baseline at `F` and canonical
transitions in `(F.cl, C.cl]` are applied without a pre-floor header walk. A
row passes R18/R21 iff its owner/confirming/claiming block is on `ancestry(C)`
at `chainlength <= C.cl` (or meets R21), any spend/claim/burn reference is
also on `ancestry(C)` at `<= C.cl` (otherwise canonical at-C state is
unspent/unclaimed/unburned), and any R15 window holds. Missing header/ancestry
link for an expected row is defer (R5); a missing/mismatched floor record or
floor membership proof is defer. `spent`, `spenderblockhash`, `claimed`,
`claimblockhash`, `burned_at`, `burned_by` and lifecycle fields are canonical
values at `C`, not raw local columns. Rows with an unconfirmed, orphan,
non-chain or side-branch owner, or an owner above `C.cl`, are excluded even
if the local table retains them. Mutable flags in the Excluded column of
A.2 are never leaf bytes. The same rule applies to Include `pos_state` rows
using their key block/beacon/epoch position (A.3/A.4); `pos` bridge prefixes
use the confirming block on `ancestry(C)`.

| Table | Owner / position at C | At-C inclusion predicate | Canonical at-C / excluded mutable fields | Planned schema support |
|---|---|---|---|---|
| `anchor` | `blockHash` (containing block) | `blockHash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; confirmation = on `ancestry(C)` | none |
| `blocks` | self `hash` / `chainlength`; R20 window | `hash` member of `ancestry(C)`/floor membership; `C.cl - W_confirmed <= chainlength <= C.cl` (R20); pre-window headers in `hdrchain_anchor` | `confirmed`, `solid` excluded; `slot` canonical per R27 (BEACON signed slot, non-BEACON `-1`; BEACON `-1` defers) | `slot` additive (R4/R27) |
| `contractevent` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `contracteventcancel` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `contractresult` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `evm_receipt` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | none | none |
| `matching` | planned `blockhash`/`chainlength` | planned owner on `ancestry(C)` at `<= C.cl`; a row with no owner link is not included | `id` excluded; `inserttime` block time | additive `blockhash`, `chainlength` at confirm (`ServiceBaseOrder.addMatchingEvents` has the block context) |
| `multisign` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | none | none |
| `multisignaddress` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `id` excluded | none |
| `ordercancel` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `orderresult` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; `spent`/`spenderblockhash` canonical; `inserttime` excluded | none |
| `orders` | `blockhash` (issuing block) | `blockhash` on `ancestry(C)` at `<= C.cl`; unspent always; if spent, spender on `ancestry(C)` at `<= C.cl` and `spender.cl >= C.cl - W_confirmed` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `outputs` | `blockhash` (creating block) | `blockhash` on `ancestry(C)` at `<= C.cl`; if spent, spender on `ancestry(C)` at `<= C.cl` and `spender.cl >= C.cl - W_confirmed`; else unspent | `confirmed`, `spendpending*` excluded; `spent`/`spenderblockhash` canonical (owner on ancestry; spender above C means unspent at C) | none |
| `outputsmulti` | `(hash, outputindex)` join `outputs` | the joined `outputs` row satisfies its at-C predicate (unspent or spent in window) | none (key-only row) | none |
| `paymultisign` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | none | none |
| `paymultisignaddress` | `orderid` join `paymultisign` | joined `paymultisign.blockhash` on `ancestry(C)` at `<= C.cl` | `id` excluded | none |
| `pos_state` | per service A.3/A.7 | Include service row satisfies its **A.7** canonical position/membership rule and R15 window (A.4); canonical singletons (`fee`, `randao` `fseed`/`fsep`) use the canonical at-C value defined in A.7 and are always materialized; unknown service/key fails closed | `id`, `service_key_md5` excluded | none |
| `security_entitlement` | `actionid` join `security_snapshot` | joined snapshot `blockhash` on `ancestry(C)` at `<= C.cl` | `claimed`/`claimblockhash`/`claimtxhash` canonical at C (claim block on `ancestry(C)`) | none |
| `security_snapshot` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `createdtime` excluded | none |
| `spend_index` | `blockhash` (output) and `spenderblockhash` | both on `ancestry(C)` at `<= C.cl`; `confirmedchainlength >= C.cl - W_confirmed` | none (key columns carry the binding) | none |
| `stake_bond_burns` | `blockhash` (bond) and `burned_by` | both on `ancestry(C)` at `<= C.cl` | `burned_at` canonical | none |
| `stake_bonds` | `blockhash` (bond creation) | `blockhash` on `ancestry(C)` at `<= C.cl` | `burned_at`/`burned_by`/`activated_epoch` canonical at C | none |
| `stake_deposits` | `blockhash` (deposit block) | `blockhash` on `ancestry(C)` at `<= C.cl`; the row exists for that deposit at C | `activated_epoch`/`slashed`/`exiting`/`withdrawable_epoch`/`refund_lock`/`randao_commitment` canonical at C from committed lifecycle transitions, not raw tip-updated columns | none |
| `tokens` | `blockhash` (token-creation block) | `blockhash` on `ancestry(C)` at `<= C.cl` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `txreward` | `blockhash` and `prevblockhash`; R20 window | `blockhash` on `ancestry(C)`/floor membership, `prevblockhash` the previous member, `C.cl - W_confirmed <= chainlength <= C.cl` (R20); pre-window history in `hdrchain_anchor` | `confirmed` excluded; `spent`/`spenderblockhash` canonical | none |
| `userdata` | `blockhash` | `blockhash` on `ancestry(C)` at `<= C.cl` | `id` excluded | none |
| `vault` | `pegInBlockHash` | `pegInBlockHash` on `ancestry(C)` at `<= C.cl` (unconfirmed tip-ahead lock rows excluded) | `spent` canonical at C from the confirming release block on `ancestry(C)` | none |

Full-state tables still use R18/R21: a table not listed in A.4 is not "all
rows"; it is "all rows passing A.6" with below-floor membership from R21.
Windowed rows additionally satisfy A.4. `blocks`/`txreward` are windowed
(R20); `pos_state` membership for Include services is A.7 (including the
canonical `posvalidators` `_chain` key, R27).

### A.7 Include `pos_state` canonical position and membership at C (R18)

Every Include `pos_state` service/prefix has exactly one canonical owner or
membership source below. A row whose key cannot be located at C by this rule
is not included; a missing header/ancestry link needed to evaluate the rule
defers (R5). A row whose owner is at/below the verified floor `F.cl` or below
the retained header window uses R21 floor membership (verified floor baseline
plus canonical transitions in `(F.cl, C.cl]`), not a pre-floor ancestry walk.
Node-local services (`slash`, `consensusinvalid`, `stake_bonds`
service, `withdraw` `cursor`, `casper`, `attestation`, `duty`, `snapfloor`, `pos`
`slotsight_`/`usedslot_`, `leak` `pending_*`, `prune`, `reject`) and
Derived-recompute services (`valkey`, `randao` `withheld_*`, `ancckpt`,
`payoutscan`, `genesis`, `chainlen`) are listed in A.3 and are **not** in the
root; no A.7 row applies to them. Canonical singletons are always present as
leaves at C (materialized on import) with the value computed from
`ancestry(C)`; their local row's presence/value is ignored.

| Service / prefix | Canonical position or membership at C | At-C canonical value / note |
|---|---|---|
| `brfact` | block hash embedded in the key (`b_`/`a_`/`xn_`/`ti_`/`tx_`<tx_>`; `xi_` pulse block); that block on `ancestry(C)` at `<= C.cl` | windowed by the block's header chainlength `>= C.cl - W_confirmed` (A.4/B16) |
| `postx` (`x_`, `b_`, `p_`) | block hash in the key (and the beacon/confirming-beacon hash when present) on `ancestry(C)` at `<= C.cl`; applying beacon on `ancestry(C)` | pending/deferred transition state and `x_` applied markers; a marker for a block not on `ancestry(C)` is excluded |
| `ordersettle` | beacon hash in the key on `ancestry(C)` at `<= C.cl` | beacon/keyed settlement references |
| `posslash_ev` | `a_`/`c_`/`v_`: block hash in the key or value (`a_` value = applying container block hash, `a_b_` also the confirming beacon hash) on `ancestry(C)` at `<= C.cl`; the value must equal the canonical `(chainlength, hash)`-ordered container for that evidence/validator on `ancestry(C)` | markers for containers not on `ancestry(C)` or superseded by a better on-ancestry container are excluded |
| `posslash` | legacy `<pubkeyHex>`: value's `<position>` chainlength: the block at that evaluation chainlength on `ancestry(C)` at `<= C.cl` must be the slashing block for the key pubkey, and `<position>` must be the earliest such slash on `ancestry(C)`; branch `<pubkeyHex>:<confirmingBeaconHash>`: the confirming beacon on `ancestry(C)` at `<= C.cl`, value's `<position>` is the chainlength of the SLASHING block for the key pubkey on `ancestry(C)` at `<= C.cl` confirmed by that beacon, and `<generation>` equals the branch-derived on-ancestry generation for the key (latest confirmed STAKE block on the confirming beacon's ancestry, or the genesis-seed identity; never a local stake row) | branch rows with an off-ancestry (sibling-branch) confirming beacon, a `<position>` that is not the slash block confirmed by that beacon on `ancestry(C)`, or a `<generation>` that is not the on-ancestry generation are excluded; the legacy row is a member only when the pubkey has no on-ancestry branch-keyed row. This is the deterministic at-C criterion; current `slashChainlengthOnAncestry` (`StakeService.java:4206-4240`) and `ledgerHasPositionOnAncestry` (`:4261-4292`) set `sawBranchRecord` on any key under prefix `<pubkeyHex>:` before the generation/ancestry checks (`:4217,4236-4238,4271,4290-4292`), so an off-ancestry/sibling-branch row suppresses the legacy row in current code. Implementation MUST canonicalize that local check to the on-ancestry criterion |
| `slashout` | slashing block hash and optional confirming-anchor hash in the key on `ancestry(C)` at `<= C.cl`; evaluation position is the confirming anchor's/slashing block's chainlength | per-confirming-block slash outcome |
| `slashprogress` | same key form/position as `slashout` (slashing block and optional confirming anchor on `ancestry(C)`) | resume record for deferred slash mint |
| `slotmap` | slot in key `beacon_<slot>`; the 32-byte beacon value on `ancestry(C)` at that slot and `slot <= C.slot` | windowed `slot >= C.slot - W_slot` (A.4) |
| `stakeact` | stake block hash in the key on `ancestry(C)` at `<= C.cl`; `<stakeBlockHash>:<confirmingBeaconHash>` also requires the beacon on `ancestry(C)` | activation epoch fact for that stake block |
| `stakeconf` | stake block hash in the key on `ancestry(C)` at `<= C.cl`; optional confirming beacon on `ancestry(C)` | per-branch confirmation ledger row |
| `pospreimg` | block hash in key `<hex(blockHash)>` on `ancestry(C)` at `<= C.cl` | lifecycle pre-image of that block |
| `withdraw` non-`cursor` prefixes | `relb_<branchKey>_<epoch>` / `wep_<beaconHex>_<epoch>`: branch key/beacon on `ancestry(C)` at `<= C.cl`, epoch from key; `rel_<epoch>`: epoch must have an on-ancestry `relb_` release marker; `brel_<pubkeyHex>:<generationHex>:<anchorHash>`, `wrel_<beaconHex>_<pubkeyHex>`, `bondrel_<blockHash>_<txHash>_<index>`: anchor/beacon/deposit block on `ancestry(C)` at `<= C.cl` | epoch keys windowed `epoch >= E_chain(C) - W_epoch`; block keys windowed `chainlength >= C.cl - W_confirmed` (A.4). `cursor` is Node-local, not in root |
| `randao` `fseed`/`fsep` | canonical singleton computed from `C`'s ancestry: the latest finalized checkpoint on `ancestry(C)` at `<= C.cl` (derived finality, never the node-local persisted finality) | `fseed` = its 32-byte block hash (32 zero bytes when none); `fsep` = UTF-8 decimal epoch (`0` when none); both always materialized as leaves and never copied from the local row value |
| `bridge_confirm` | beacon hash in key `c\|<beaconHex>`, `cs2\|<beaconHex>`, `cs\|<beaconHex>` on `ancestry(C)` at `<= C.cl` | confirmed-reference delta / cumulative snapshot for that beacon |
| `posexit` | legacy `<pubkeyHex>`: value's `<position>` chainlength: the block at that evaluation chainlength on `ancestry(C)` at `<= C.cl` must be the EXIT block for the key pubkey, and `<position>` must be the earliest such exit on `ancestry(C)`; branch `<pubkeyHex>:<confirmingBeaconHash>`: the confirming beacon on `ancestry(C)` at `<= C.cl`, value's `<position>` is the chainlength of the EXIT block for the key pubkey on `ancestry(C)` at `<= C.cl` confirmed by that beacon, and `<generation>` equals the branch-derived on-ancestry generation for the key (`branchGenerationForExit` `StakeService.java:3070-3100`, or the genesis-seed identity; never a local stake row) | branch rows with an off-ancestry (sibling-branch) confirming beacon, a `<position>` that is not the exit block confirmed by that beacon on `ancestry(C)`, or a `<generation>` that is not the on-ancestry generation are excluded; the legacy row is a member only when the pubkey has no on-ancestry branch-keyed row. This is the deterministic at-C criterion; current `ledgerHasPositionOnAncestry` (`StakeService.java:4261-4292`) sets `sawBranchRecord` on any key under prefix `<pubkeyHex>:` before the generation/ancestry checks (`:4271,4290-4292`), so an off-ancestry/sibling-branch row suppresses the legacy row in current code. Implementation MUST canonicalize that local check to the on-ancestry criterion |
| `exitnonce` | value's 32-byte block hash is an EXIT block for the key pubkey and nonce on `ancestry(C)` at `<= C.cl` | per-validator exit nonce binding |
| `leak` non-`pending_` keys | epoch-keyed (`leakb_`, `delta_`, `done_`, `revert_`, `brevert_`, `base_`, `baseupto_`, `applied_epoch_`, `cover_`, `fstate_`): epoch from key and, when a boundary hash is present, that block on `ancestry(C)` at `<= C.cl`; the row must be the canonical leak processing result for that epoch's boundary beacon on `ancestry(C)`; block-keyed `owner_<boundaryHash>` / `leakburn_<blockHash>_<txHash>_<index>`: hash in the key is the `blocks` header chainlength, on `ancestry(C)` at `<= C.cl` (never the `owner_` value epoch) | epoch keys windowed `epoch >= E_chain(C) - W_epoch`; block keys windowed `header.chainlength >= C.cl - W_confirmed` (A.4). `pending_*` is Node-local, not in root |
| `refout` | beacon hash in key `sum\|<beaconHex>` / `<beaconHex>\|...` on `ancestry(C)` at `<= C.cl`; block hash in key (when present) also on `ancestry(C)` | branch-indexed deterministic reference outcomes |
| `genseed` | `<stakeBlockHash>`: block on `ancestry(C)` at `<= C.cl`; `p_<pubkeyHex>`: the `<stakeBlockHash>` in the value on `ancestry(C)` at `<= C.cl` and is the canonical seed replacement for that pubkey on `ancestry(C)` | genesis seed replacement state |
| `fee` | canonical singleton computed from every block on `ancestry(C)` at `<= C.cl` (fee accounting contributions) | `BigInteger.toByteArray()` of the canonical fee surplus; `BigInteger.ZERO` encoded as `{0x00}` when no surplus; always materialized, never copied from a local surplus row |
| `posvalidators` | canonical `validators_<epoch>_<boundaryBeacon>_chain` only (R27): chain epoch from the key; `boundaryBeacon` is the canonical epoch-boundary beacon for that epoch on `ancestry(C)` at `<= C.cl` | windowed `epoch >= E_slot(C) - W_epoch` (A.4); shared `validators_<epoch>`, legacy `validators_<epoch>_<boundaryBeacon>` and sibling/off-ancestry boundary rows are excluded; a missing canonical `_chain` row for an in-window epoch with a canonical boundary on `ancestry(C)` defers |
| `pos` bridge prefixes (`issuedlock_`, `issuedlockinfo_`, `bridgeburn_`) | confirming L1 block hash stored in the **value** (the transaction block that issued/burned) on `ancestry(C)` at `<= C.cl`; the L0 lock/vault identity in `issuedlock_<chainId>:<lockHash>:<index>` and `bridgeburn_<burnKey>` is cross-chain input, not an L1 ancestry position | chain-derived confirmed replay state; keys whose value block is not on `ancestry(C)` are excluded (A.6) |

### A.8 Namespace, module and domain-tag map (R19)

Every SQL table, every `pos_state` service and every synthetic module/manifest/lookback entry has exactly one namespace, module and leaf domain tag. The `Entry` column is unique across the table; an entry missing from this table, appearing twice, or carrying an empty namespace/domain tag fails closed (R6/R19). Tables/services are also shown with their class, window policy and encoding/predicate references; A.2/A.3 carry the column/key details and A.9-A.13 carry the synthetic/lookback/floor/wire/coverage details. `manifest:<module>` is one synthetic entry per selected module (the table row represents the pattern and must be instantiated once for every selected module in the coverage manifest).

| Entry | Kind | Class | Namespace | Module | Domain tag | Window policy | Key encoding | Value encoding | At-C / predicate | Key prefixes |
|---|---|---|---|---|---|---|---|---|---|---|
| table:`access_grant` | table | Node-local | core | core | `access_grant` | not-in-root | none | none | A.3 | none |
| table:`access_permission` | table | Node-local | core | core | `access_permission` | not-in-root | none | none | A.3 | none |
| table:`accountBalance` | table | Derived-recompute | core | core | `accountBalance` | not-in-root | none | none | A.3 | none |
| table:`actionadmission` | table | Node-local | module:orders | orders | `actionadmission` | not-in-root | none | none | A.3 | none |
| table:`anchor` | table | Include | bridge | bridge | `anchor` | full-state | A.1 | A.1 | A.6 | none |
| table:`attestation_votes` | table | Node-local | core | core | `attestation_votes` | not-in-root | none | none | A.3 | none |
| table:`batchblock` | table | Node-local | core | core | `batchblock` | not-in-root | none | none | A.3 | none |
| table:`blocks` | table | Include | core | core | `blocks` | R15-windowed | A.1 + A.4 | A.1 | A.6/A.4/R27 | none |
| table:`chainblockqueue` | table | Node-local | core | core | `chainblockqueue` | not-in-root | none | none | A.3 | none |
| table:`contractevent` | table | Include | module:contract | contract | `contractevent` | full-state | A.1 | A.1 | A.6 | none |
| table:`contracteventcancel` | table | Include | module:contract | contract | `contracteventcancel` | full-state | A.1 | A.1 | A.6 | none |
| table:`contractresult` | table | Include | module:contract | contract | `contractresult` | full-state | A.1 | A.1 | A.6 | none |
| table:`evm_receipt` | table | Include | module:contract | contract | `evm_receipt` | full-state | A.1 | A.1 | A.6 | none |
| table:`lockobject` | table | Node-local | core | core | `lockobject` | not-in-root | none | none | A.3 | none |
| table:`matching` | table | Include | module:orders | orders | `matching` | full-state | A.1+ROW_HASH | A.1 | A.6 | none |
| table:`matchingdaily` | table | Derived-recompute | module:orders | orders | `matchingdaily` | not-in-root | none | none | A.3 | none |
| table:`matchinglast` | table | Derived-recompute | module:orders | orders | `matchinglast` | not-in-root | none | none | A.3 | none |
| table:`matchinglastday` | table | Derived-recompute | module:orders | orders | `matchinglastday` | not-in-root | none | none | A.3 | none |
| table:`multisign` | table | Include | module:payment | payment | `multisign` | full-state | A.1 | A.1 | A.6 | none |
| table:`multisignaddress` | table | Include | module:payment | payment | `multisignaddress` | full-state | A.1+ROW_HASH | A.1 | A.6 | none |
| table:`myserverblocks` | table | Node-local | core | core | `myserverblocks` | not-in-root | none | none | A.3 | none |
| table:`notification_delivery` | table | Node-local | module:notification | notification | `notification_delivery` | not-in-root | none | none | A.3 | none |
| table:`notification_nonce` | table | Node-local | module:notification | notification | `notification_nonce` | not-in-root | none | none | A.3 | none |
| table:`notification_subscription` | table | Node-local | module:notification | notification | `notification_subscription` | not-in-root | none | none | A.3 | none |
| table:`ordercancel` | table | Include | module:orders | orders | `ordercancel` | full-state | A.1 | A.1 | A.6 | none |
| table:`orderresult` | table | Include | module:orders | orders | `orderresult` | full-state | A.1 | A.1 | A.6 | none |
| table:`orders` | table | Include | module:orders | orders | `orders` | partial-window | A.1 | A.1 | A.6 | none |
| table:`outputs` | table | Include | core | core | `outputs` | partial-window | A.1 | A.1 | A.6 | none |
| table:`outputsmulti` | table | Include | module:payment | payment | `outputsmulti` | full-state | A.1 | A.1 | A.6 | none |
| table:`paymultisign` | table | Include | module:payment | payment | `paymultisign` | full-state | A.1 | A.1 | A.6 | none |
| table:`paymultisignaddress` | table | Include | module:payment | payment | `paymultisignaddress` | full-state | A.1+ROW_HASH | A.1 | A.6 | none |
| table:`pos_state` | table | Include (container; only Include services are leaves) | core | core | `pos_state` | mixed (A.4/A.7) | A.1/A.3 + A.7 | A.1/A.3 | A.3/A.7 (per service) | none |
| table:`security_entitlement` | table | Include | module:security | security | `security_entitlement` | full-state | A.1 | A.1 | A.6 | none |
| table:`security_snapshot` | table | Include | module:security | security | `security_snapshot` | full-state | A.1 | A.1 | A.6 | none |
| table:`settings` | table | Node-local | core | core | `settings` | not-in-root | none | none | A.3 | none |
| table:`snapshot_apply_state` | table | Node-local | core | core | `snapshot_apply_state` | not-in-root | none | none | A.10/A.3 | none |
| table:`snapshot_staging` | table | Node-local | core | core | `snapshot_staging` | not-in-root | none | none | A.10/A.3 | none |
| table:`social_group_members` | table | Derived-recompute | module:social | social | `social_group_members` | not-in-root | none | none | A.3 | none |
| table:`social_group_ops` | table | Include | module:social | social | `social_group_ops` | full-state | A.1 | A.1 | A.6 | none |
| table:`social_group_projection` | table | Node-local | module:social | social | `social_group_projection` | not-in-root | none | none | A.3 | none |
| table:`social_groups` | table | Derived-recompute | module:social | social | `social_groups` | not-in-root | none | none | A.3 | none |
| table:`spend_index` | table | Include | core | core | `spend_index` | R15-windowed | A.1 | A.1 | A.6 | none |
| table:`stake_bond_burns` | table | Include | stake | stake | `stake_bond_burns` | full-state | A.1 | A.1 | A.6 | none |
| table:`stake_bonds` | table | Include | stake | stake | `stake_bonds` | full-state | A.1 | A.1 | A.6 | none |
| table:`stake_deposits` | table | Include | stake | stake | `stake_deposits` | full-state | A.1 | A.1 | A.6 | none |
| table:`subtangle_permission` | table | Node-local | core | core | `subtangle_permission` | not-in-root | none | none | A.3 | none |
| table:`tokens` | table | Include | token | token | `tokens` | full-state | A.1 | A.1 | A.6 | none |
| table:`transactionstatus` | table | Node-local | core | core | `transactionstatus` | not-in-root | none | none | A.3 | none |
| table:`txreward` | table | Include | core | core | `txreward` | R15-windowed | A.1 + A.4 | A.1 | A.6/A.4 | none |
| table:`userdata` | table | Include | module:payment | payment | `userdata` | full-state | A.1+ROW_HASH | A.1 | A.6 | none |
| table:`vault` | table | Include | bridge | bridge | `vault` | full-state | A.1 | A.1 | A.6 | none |
| service:`ancckpt` | service | Derived-recompute | lookback | lookback | `pos_state:ancckpt` | not-in-root | none | none | A.10/A.3 | `floor_`, `fold_`, `idx_`, `osum_` |
| service:`attestation` | service | Node-local | core | core | `pos_state:attestation` | not-in-root | none | none | A.3 | `att_` |
| service:`brfact` | service | Include | lookback | lookback | `pos_state:brfact` | R15-windowed | A.1/A.3 + A.7 + A.4 | A.1/A.3 (A.7 singleton rules) | A.7/A.4 | `a_`, `b_`, `ti_`, `tx_`, `xi_`, `xn_` |
| service:`bridge_certificate` | service | Node-local | bridge | bridge | `pos_state:bridge_certificate` | not-in-root | none | none | A.3 | none |
| service:`bridge_confirm` | service | Include | bridge | bridge | `pos_state:bridge_confirm` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `cs2\|`, `cs\|`, `c\|` |
| service:`bridge_light_client` | service | Node-local | bridge | bridge | `pos_state:bridge_light_client` | not-in-root | none | none | A.3 | none |
| service:`casper` | service | Node-local | lookback | lookback | `pos_state:casper` | not-in-root | none | none | A.3 | `beacon_`, `ceq_`, `ckpt_`, `eq_`, `evotes_`, `jstate_`, `src_`, `tgt_`, `vote_` |
| service:`chainlen` | service | Derived-recompute | lookback | lookback | `pos_state:chainlen` | not-in-root | none | none | A.10/A.3 | `cl_` |
| service:`consensusinvalid` | service | Node-local | core | core | `pos_state:consensusinvalid` | not-in-root | none | none | A.3 | none |
| service:`duty` | service | Node-local | validator | validator | `pos_state:duty` | not-in-root | none | none | A.3 | `attestation_guard_`, `attested`, `bridge_sidecar_`, `proposed_slot`, `snapshot_vote_` |
| service:`exitnonce` | service | Include | stake | stake | `pos_state:exitnonce` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<pubkeyHex>:` |
| service:`fee` | service | Include | core | core | `pos_state:fee` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | none |
| service:`genesis` | service | Derived-recompute | core | core | `pos_state:genesis` | not-in-root | none | none | A.10/A.3 | `validators_digest` |
| service:`genseed` | service | Include | stake | stake | `pos_state:genseed` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `p_` |
| service:`leak` | service | Mixed | stake | stake | `pos_state:leak` | mixed (A.4/A.7) | A.3/A.7 (Include prefixes); A.3 (Node-local prefix) | A.3/A.7 | A.7 (Include prefixes); A.3 (Node-local prefix) | `applied_epoch_`, `base_`, `baseupto_`, `brevert_`, `cover_`, `delta_`, `done_`, `fstate_`, `leakb_`, `leakburn_`, `owner_`, `pending_`, `revert_` |
| service:`ordersettle` | service | Include | module:orders | orders | `pos_state:ordersettle` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | none |
| service:`payoutscan` | service | Derived-recompute | module:predictions | predictions | `pos_state:payoutscan` | not-in-root | none | none | A.10/A.3 | `<chainId>:` |
| service:`pos` | service | Mixed | bridge | bridge | `pos_state:pos` | mixed (A.4/A.7) | A.3/A.7 (Include prefixes); A.3 (Node-local prefix) | A.3/A.7 | A.7 (Include prefixes); A.3 (Node-local prefix) | `bridgeburn_`, `issuedlock_`, `issuedlockinfo_`, `slotsight_`, `usedslot_` |
| service:`posexit` | service | Include | stake | stake | `pos_state:posexit` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<pubkeyHex>:` |
| service:`pospreimg` | service | Include | stake | stake | `pos_state:pospreimg` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | none |
| service:`posslash` | service | Include | stake | stake | `pos_state:posslash` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<pubkeyHex>:` |
| service:`posslash_ev` | service | Include | stake | stake | `pos_state:posslash_ev` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `a_`, `a_b_`, `c_`, `v_` |
| service:`postx` | service | Include | stake | stake | `pos_state:postx` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `b_`, `p_`, `x_` |
| service:`posvalidators` | service | Include | lookback | lookback | `pos_state:posvalidators` | R15-windowed | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `validators_` |
| service:`prune` | service | Node-local | core | core | `pos_state:prune` | not-in-root | none | none | A.3 | `blocks` |
| service:`randao` | service | Mixed | stake | stake | `pos_state:randao` | mixed (A.4/A.7) | A.3/A.7 (Include prefixes); A.3 (Derived-recompute prefix) | A.3/A.7 | A.7 (Include prefixes); A.3 (Derived-recompute prefix) | `fseed`, `fsep`, `withheld_` |
| service:`refout` | service | Include | lookback | lookback | `pos_state:refout` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<beaconHex>\|`, `sum\|` |
| service:`reject` | service | Node-local | core | core | `pos_state:reject` | not-in-root | none | none | A.3 | none |
| service:`slash` | service | Node-local | stake | stake | `pos_state:slash` | not-in-root | none | none | A.3 | `attv_` |
| service:`slashout` | service | Include | stake | stake | `pos_state:slashout` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<confirmingAnchorHex>\|` |
| service:`slashprogress` | service | Include | stake | stake | `pos_state:slashprogress` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<confirmingAnchorHex>\|` |
| service:`slotmap` | service | Include | lookback | lookback | `pos_state:slotmap` | R15-windowed | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `beacon_` |
| service:`snapfloor` | service | Node-local | core | core | `pos_state:snapfloor` | not-in-root | none | none | A.10/A.3 | `floor`, `hdranchain_`, `journal`, `membership`, `mtree_` |
| service:`stake_bonds` | service | Node-local | stake | stake | `pos_state:stake_bonds` | not-in-root | none | none | A.3 | `seeded_at_epoch` |
| service:`stakeact` | service | Include | stake | stake | `pos_state:stakeact` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<stakeBlockHash>:` |
| service:`stakeconf` | service | Include | stake | stake | `pos_state:stakeconf` | full-state | A.1/A.3 + A.7 | A.1/A.3 (A.7 singleton rules) | A.7 | `<stakeBlockHash>:` |
| service:`valkey` | service | Derived-recompute | validator | validator | `pos_state:valkey` | not-in-root | none | none | A.10/A.3 | none |
| service:`withdraw` | service | Mixed | stake | stake | `pos_state:withdraw` | mixed (A.4/A.7) | A.3/A.7 (Include prefixes); A.3 (Node-local prefix) | A.3/A.7 | A.7 (Include prefixes); A.3 (Node-local prefix) | `bondrel_`, `brel_`, `cursor`, `rel_`, `relb_`, `wep_`, `wrel_` |
| synthetic:`lookback:ckpt` | synthetic | Include | lookback | lookback | `lookback:ckpt` | R15-windowed | A.9 | A.9 | A.9 | none |
| synthetic:`lookback:eq` | synthetic | Include | lookback | lookback | `lookback:eq` | R15-windowed | A.9 | A.9 | A.9 | none |
| synthetic:`lookback:finality` | synthetic | Include | lookback | lookback | `lookback:finality` | full-state | A.9 | A.9 | A.9 | none |
| synthetic:`lookback:hdrchain` | synthetic | Include | lookback | lookback | `lookback:hdrchain` | full-state | A.9 | A.9 | A.9 | none |
| synthetic:`lookback:just` | synthetic | Include | lookback | lookback | `lookback:just` | R15-windowed | A.9 | A.9 | A.9 | none |
| synthetic:`manifest:<module>` | synthetic | Include (artifact metadata) | manifest:<module> | <module> | `manifest:<module>` | artifact-metadata | A.11 | A.11 | A.11 | none |
| synthetic:`validator:leaf` | synthetic | Include | validator | validator | `validator-module` | full-state | A.5 | A.5 | A.5 | none |

**Window policy labels and A.4 equivalence (R15/R19/R22).** The exact `Window policy` labels are `full-state`, `R15-windowed`, `partial-window`, `not-in-root`, `mixed (A.4/A.7)` and `artifact-metadata` (A.13 codes 0..5). `partial-window` means the row is a full-state member while unspent/active and R15-windowed only when consumed/spent; in the current manifest it applies exactly to `orders` and `outputs` (A.4: unspent always included; spent included iff `spender.cl >= C.cl - W_confirmed`). `R15-windowed` applies to every other row of the A.4 window table whose leaf has a pure R15 position predicate (`blocks`, `txreward`, `brfact`, `spend_index`, `posvalidators`, `slotmap`, and the windowed synthetic `lookback:ckpt`/`lookback:just`/`lookback:eq`); `mixed (A.4/A.7)` applies to services with both rooted-windowed and Node-local/Derived prefixes (`withdraw`, `leak`, `pos`, `randao`) and to the `table:pos_state` container whose children have mixed classes; `not-in-root` applies to every Node-local/Derived-recompute entry; `artifact-metadata` applies to `manifest:<module>`. `table:pos_state` is a container entry: its domain tag is the literal `pos_state` (reserved for the container and never used in a leaf; every leaf uses the per-service `pos_state:<service>` from the service entries), its window policy is `mixed (A.4/A.7)`, and its `keyColumns` are `["service","key"]` (the A.2 composite leaf key columns, classifying `service` as a key column; `includedColumns=["value"]`, `excludedColumns=["id","service_key_md5"]`) with `prefixes=[]`.

**Consistency checks (mandatory in Phase 1).** Generated from A.2/A.3/A.9-A.13: (1) table-entry names equal the 51 DDL table names (47 baseline + `snapshot_staging`/`snapshot_apply_state` + `social_group_ops`/`social_group_projection`), service-entry names equal the 38 services (35 baseline + `snapfloor` + `bridge_light_client`/`bridge_certificate`), and synthetic entries equal the A.9/validator/manifest patterns; (2) every entry has exactly one non-empty namespace, module and domain tag; (3) every domain tag is unique per kind and matches the `keyMaterial` derivation in R19; (4) every A.3 prefix listed in the Prefixes column has exactly one class; (5) the resulting map is included in `coverageManifestBytes` and `stateCoverageDigest` (R22/A.13); (6) every A.8 `Window policy` equals the A.4 derivation in the paragraph above, asserted by a generated comparison: `outputs`/`orders` = `partial-window`, `spend_index`/`posvalidators`/`slotmap`/`blocks`/`txreward`/`brfact` = `R15-windowed`, no A.8 `full-state` row appears in the A.4 window table, and an unknown label or mismatch fails closed; (7) the A.13 golden fixture entries are compared field-for-field against their A.2/A.8 source rows (block columns/labels/encodings/window code, lookback synthetic row, `matching` ROW_HASH columns, `table:pos_state` keyColumns `["service","key"]`/included/excluded, `fee` service), every DDL column of `pos_state` (`id`, `service`, `key`, `value`, `service_key_md5`) and every fixture table column appears exactly once among keyColumns/includedColumns/excludedColumns, and the recomputed fixture byte lengths/digests equal the pinned A.13 values (fixtures A, B and the Mixed/per-prefix fixture C). (8) Prefix completeness: every prefix in every A.8 service `Key prefixes` cell has exactly one kind-4 entry named `<service>/<prefix>` with a concrete non-Mixed class and a non-mixed window policy (exactly the A.13 Mixed table for `leak`/`pos`/`randao`/`withdraw`), no kind-4 entry exists without a parent service prefix, each kind-2 service entry's `prefixes` list equals its A.8 `Key prefixes` cell sorted ascending UTF-8 and equals the sorted `(prefix)` suffixes of its kind-4 children (empty when the cell is `none`), and a generated comparison of the fixture C entries against the A.8 `service:pos` row (including the parent `prefixes` list) and Mixed table passes. Any mismatch fails closed.

### A.9 Lookback module leaf manifest (R23)

`modules["lookback"].root` is the SMT root (namespace `lookback`, module
`lookback`, class Include) over exactly these canonical chain-derived entries.
Every value starts with `u16 version = 1`; integers are fixed-width big-endian
(`u64`/`i64`), booleans are `0x00`/`0x01`, hashes are raw 32 bytes, and
`validatorKeyHash = SHA256(pubkey)` (raw 32 bytes). Keys are canonical byte
strings under the listed domain tag; there is no local cache, gossip subset or
node-config input. `ZERO_HASH` is 32 zero bytes.

| Entry / domain tag | Key bytes | Value bytes | At-C derivation / window | Notes |
|---|---|---|---|---|
| `lookback:ckpt` | `u64 epoch` (8 bytes BE) | `u16 version \|\| 32 checkpointHash \|\| i64 boundaryChainlength \|\| u8 justified \|\| u8 finalized` | For each epoch `e` in `[max(0, E_chain(C) - W_epoch), E_chain(C)]` that has a canonical epoch-boundary checkpoint on `ancestry(C)` at `<= C.cl`: checkpoint hash and boundary chainlength from the canonical epoch-boundary beacon (`epochBoundaryHash`/chain-length rules), `justified`/`finalized` from the chain-derived finality on `ancestry(C)` (`finalityOnAncestry(C.cl, E_chain(C))`; epoch 0 is justified+finalized) | One deterministic entry per in-window epoch with a boundary on ancestry; never read from the node-local checkpoint map or `casper` `ckpt_` cache. A missing boundary for an epoch that has one on ancestry defers |
| `lookback:just` | `u64 epoch` (8 bytes BE) | `u16 version \|\| i64 sourceEpoch \|\| 32 sourceCheckpointHash \|\| i64 targetEpoch \|\| 32 targetCheckpointHash \|\| u8 justified` | For each in-window epoch `e` with a checkpoint on `ancestry(C)`: target is the canonical checkpoint at `e`; source is the latest canonically justified checkpoint with epoch `< e` on `ancestry(C)` (`sourceEpoch=-1`, `sourceCheckpointHash=ZERO_HASH` when none); `justified` is the canonical finality flag for `e` | Justification links for rebuilding `casper` `jstate_`/finality views; no node-local `highestPersistedFinalizedEpoch` input |
| `lookback:eq` | `u64 epoch \|\| 32 validatorKeyHash` (40 bytes) | `u16 version \|\| u32 count \|\| count * 32 targetHash` with `count >= 2`, target hashes sorted ascending unsigned byte order | For each in-window epoch and validator with chain-visible distinct non-zero vote targets in embedded votes on `ancestry(C)`: the sorted distinct target checkpoint hashes (count >= 2 from embedded votes on the canonical ancestry, following the sequential first-valid-copy rule) | Chain-equivocation evidence for `ceq_`/slash evidence; gossip-only `slash`/`casper eq_` rows are never leaves. No entry when no equivocation exists |
| `lookback:finality` | empty (0 bytes) | `u16 version \|\| i64 highestFinalizedEpoch \|\| 32 highestFinalizedCheckpointHash \|\| u8 finalityComplete` | Singleton always materialized from `CasperService.finalityOnAncestry(C.cl, E_chain(C))` on `ancestry(C)` (or the verified floor's finalized anchor when `C` is below the walk window); `highestFinalizedCheckpointHash` is the canonical boundary hash for that epoch (`ZERO_HASH` if epoch < 0) | Replaces the node-local `highestPersistedFinalizedEpoch`/finality cache input; a missing/unreadable chain-derived finalized value defers |
| `lookback:hdrchain` | empty (0 bytes) | `u16 version \|\| i64 anchorChainlength \|\| 32 headerChainDigest` | Singleton always materialized: `anchorChainlength = max(0, C.cl - W_confirmed) - 1`; `headerChainDigest(-1) = SHA256("BIGT-HDR-CHAIN-EMPTY-V1")`; `headerChainDigest(n) = SHA256("BIGT-HDR-CHAIN-V1" \|\| u64(n) \|\| headerHash(n) \|\| headerChainDigest(n-1))` over the unique canonical reward-chain header at chainlength `n` on `ancestry(C)` (R20) | The authenticated pre-window header-history commitment (called `hdrchain_anchor` in R20); full nodes maintain/validate it incrementally, snapshot import authenticates it through `stateRoot`/QC, and a missing/mismatched digest defers. It is not a replacement for the retained `blocks`/`txreward` R15 window |

All A.9 entries are class Include, namespace `lookback`, module `lookback`,
domain tag `lookback:<kind>`, and are included in the A.8 map, A.13 coverage
digest and A.6/A.7 predicates. An unknown `lookback:<kind>`, a malformed
entry, a duplicate epoch/validator key, or an entry whose derived value
differs from the canonical `ancestry(C)` computation fails closed. Golden
vectors for every entry (including the empty-singleton keys and sorted `eq`
targets) are pinned in Phase 1/2 tests.

### A.10 Snapshot floor metadata and import journal (R24)

`pos_state` service `snapfloor` is Node-local (namespace `core`, module
`core`, domain tag `pos_state:snapfloor`, class Node-local, never in the root
or imported from a snapshot). It has exactly five key groups:

| Key | Value | Class / lifecycle |
|---|---|---|
| `floor` | canonical `SnapshotFloor` bytes below | Authoritative selector/R21 floor metadata. Never cleared by cleanup or by a failed/discarded import; replaced only by a strictly higher verified floor (`floor`, `membership`, `mtree_<module>`, `hdranchain_<anchorChainlength>` and matching `floor_<checkpointHashHex>` installed atomically, the old `floor_<old>` terminator removed in the same completion transaction) or cleared only by an operator full-DB reset. Missing/corrupt/mismatched record defers/pruned. |
| `journal` | canonical `ImportJournal` bytes below | Import coordinator state for the A.10 two-phase staging protocol: present only while an import is in flight (`PREPARED`/`COMMITTED`) or, transiently, as a completion marker (`ACTIVE`) equal to the committed floor. The atomic completion transaction (step 5) clears `journal` (preferred) or writes `ACTIVE`; recovery or floor maintenance clears a matching `ACTIVE` marker before serving. A `PREPARED`/`COMMITTED` journal refuses reads/duty; a local floor advance requires no `PREPARED`/`COMMITTED` journal and deletes any matching `ACTIVE` marker in the same core transaction as the new floor, so no journal ever becomes stale against a later floor. Never in the root. |
| `membership` | canonical `FloorMembership` bytes below | R21 floor-membership index header; written in the same transaction as `floor` on local floor commit or import step 5, verified against `floor.stateRoot`/module roots, replaced only with the floor, never in the root/imported, never cleared by cleanup or by a failed/discarded import (cleared only by an operator full-DB reset). Missing/corrupt/mismatch defers. |
| `mtree_<moduleName>` | canonical compact leaf-only `FloorMembershipImage` bytes below | Authenticated per-module floor membership image (O(N) leaves only, no depth-256 internal-node table; verified to `moduleRoot`) used to prove R21 floor membership; same lifecycle/atomicity/validation as `membership`; never in the root/imported; a missing required module image or node defers; over-cap image refuses local materialization/import with a local resource error (never drops leaves). |
| `hdranchain_<anchorChainlength>` | canonical `HeaderChainAnchor` bytes below (decimal key value equals the record `anchorChainlength`) | Durable B23 header-chain anchor records for every prune/floor boundary; written in a durable core transaction before any header/`txreward` deletion below `anchorChainlength + 1` and seeded atomically with an imported/local floor; never in the root/imported/cleared by time cleanup; retained until operator reset; missing/mismatched record refuses B23 deletion and defers restoration. |

Staged import rows and store-local applied markers are **not** in `snapfloor`
(the staging area must exist in every module store, including stores without
`pos_state`). They live in two planned Node-local SQL tables created in every
store implementing `SnapshotImportStore` (A.2/A.8): `snapshot_staging` and
`snapshot_apply_state`; exact columns, keys and row encodings are in the
staging-storage subsection below. Both are Node-local, never in the root or
imported, and never deleted by time cleanup.

`SnapshotFloor` exact byte layout (all integers big-endian):

```
u16 version = 1
u32 schemaVersion
u32 ruleVersion
32 parametersDigest
u64 eraId
str chainId                 # u32 byte length + UTF-8
32  genesisHash
32  checkpointHash
i64 checkpointChainlength
i64 checkpointSlot
i64 checkpointEpoch
32  stateRoot
32  snapshotId
32  snapshotCommitment
32  stateCoverageDigest
u32 moduleCount
module entries sorted by UTF-8 name:
  str name || u32 version || 32 root || 32 chunkManifestRoot || u64 leafCount || u64 chunkCount
i64 headerAnchorChainlength
32  headerChainDigest
u8  floorSource              # 0 = locally verified floor, 1 = snapshot import
u8  flags                    # bit 0 = verified/complete; other bits must be 0
```

**`floorSource` field semantics (conditional values).** The layout is
fixed-width for both sources; no field is omitted, but each source imposes
exact values on the snapshot-specific subset:

- `floorSource = 1` (snapshot import): `snapshotId` and `snapshotCommitment`
  are non-zero and equal the imported body's `SHA256("BIGT-FSS-ID-V1" ||
  snapshotBodyHash)` / `SHA256("BIGT-FSS-COMMIT-V1" || snapshotBodyHash)`;
  each module entry copies `version`, `root`, `chunkManifestRoot`, `leafCount`
  and `chunkCount` from the verified body/manifest; `stateRoot`/module roots
  equal the rebuilt imported baseline.
- `floorSource = 0` (locally verified floor, Phase 3b; **no snapshot body or
  chunk manifest exists**): `snapshotId = ZERO_HASH`, `snapshotCommitment =
  ZERO_HASH`, and for every module entry `chunkManifestRoot = ZERO_HASH`,
  `chunkCount = 0` and `leafCount` is the number of leaves in that module's
  local at-C tree at `F`; `stateRoot`, module roots and `stateCoverageDigest`
  are computed locally from the verified local baseline and the compiled A.13
  manifest; `schemaVersion` is the node's compiled value. A non-zero
  `snapshotId`/`snapshotCommitment`/`chunkManifestRoot`/`chunkCount` with
  `floorSource = 0`, or a zero one with `floorSource = 1`, fails closed.

Validation and read path (`loadSnapshotFloor`): parse strictly (no trailing
bytes, non-zero reserved bits fail); require version/schema/rule/parameters
match the chain; require `floorSource`/`flags` valid and enforce the
conditional field values above; recompute/verify the floor's
`stateRoot`/module roots from the imported/verified baseline (snapshot
import) or local floor commit (local floor) using the compact image leaves;
validate `membership` and every compact `mtree_<module>` against `floor`
(below); require the matching durable `hdranchain_<anchorChainlength>`
`HeaderChainAnchor` for `floor.headerAnchorChainlength`/digest (writing it
atomically on import/local floor commit); parse the matching
`ancckpt/floor_<checkpointHashHex>` terminator (R17/§5.2) and require exact
equality of its `H|` checkpoint fields (`checkpointHash`,
`checkpointChainlength`, `checkpointSlot`, `checkpointEpoch`, and the
derived `highestFinalizedEpoch`/finality flag below) and its
`D\|<stateRoot>\|<snapshotId>\|<snapshotCommitment>\|<coverageDigest>` line with
the floor fields and the current `modules`; for `floorSource = 0` both the
floor and the `D|` line must carry `ZERO_HASH` for `snapshotId` and
`snapshotCommitment`, for `floorSource = 1` both must carry the same non-zero
values matching the imported body/id. Require
`headerAnchorChainlength`/`headerChainDigest` to agree with A.9
`lookback:hdrchain` (when the root/lookback is present) and with the durable
`hdranchain_<headerAnchorChainlength>` record; require
`headerAnchorChainlength = max(0, checkpointChainlength - W_confirmed) - 1`.
Any missing, corrupt, unreadable or inconsistent record throws
`TransientCheckException` (defer), and
never returns `-1`/`NONE`. The selector reads `checkpointSlot` from it only
after those checks; R21 uses it plus the compact membership image. Journal
lifecycle (`loadSnapshotFloor`): a `journal` with phase `PREPARED` or
`COMMITTED` refuses reads/duty (import in flight); a `journal` with phase
`ACTIVE` is a transient completion marker that is valid only when its
`snapshotId`/`snapshotCommitment`/checkpoint fields/`stateRoot`/
`stateCoverageDigest` equal `floor`, in which case recovery clears it before
serving; a mismatch, an unknown phase or a corrupt journal defers
(`TransientCheckException`). The atomic completion step 5 clears the journal
(preferred) or writes `ACTIVE`, and every local floor advance deletes a
matching `ACTIVE` journal in the same core transaction as the new floor, so a
journal can never remain stale against a later floor. `snapfloor/floor` is
independent of `prune/blocks` (`BlockPruneService` body floor).

**`H|` terminator field derivation.** `SnapshotFloor` carries `checkpointHash`,
`checkpointChainlength`, `checkpointSlot` and `checkpointEpoch` but no separate
`highestFinalizedEpoch` or finality-flag field. Validation compares the
matching `floor_<checkpointHashHex>` `H|` line (`H|<hash>|<chainlength>|<epoch>|<slot>|<highestFinalizedEpoch>|<finality>`,
§5.2) against the floor by derivation from the canonical A.9 lookback leaf,
not from `checkpointEpoch`: `highestFinalizedEpoch` MUST equal
`lookback:finality.highestFinalizedEpoch`, which is
`CasperService.finalityOnAncestry(C.cl, E_chain(C)).highestFinalizedEpoch` on
`ancestry(C)` over the imported/local lookback state. That value is at most
`checkpointEpoch - 1`: `epochBoundaryHash(checkpointEpoch, ...)` returns the
first reward beacon at or below `checkpointEpoch * slotsPerEpoch`
(`CasperService.java:988-1065`), so a canonical checkpoint `C` has
`C.cl <= checkpointEpoch * slotsPerEpoch`, and `finalityOnAncestry` caps its
highest candidate at `min(E_chain(C), (C.cl - 1) / slotsPerEpoch)`
(`CasperService.java:3246-3250`), i.e. at most `checkpointEpoch - 1`. The
`H|` finality flag is `1` derived from `SnapshotFloor.flags` bit 0, which MUST
be set for a recorded floor (`flags` bit 0 clear is invalid and defers), and
it MUST equal `lookback:finality.finalityComplete` (`finalityComplete == 1`).
No validation rule requires `H| highestFinalizedEpoch == checkpointEpoch`. A
missing/unreadable `lookback:finality` leaf, a `lookback:finality` leaf that
disagrees (`highestFinalizedEpoch` or `finalityComplete`), or any other
derived-field mismatch defers as corrupt, never silently repaired.
`lookback:finality.highestFinalizedCheckpointHash` is the canonical boundary
hash for `highestFinalizedEpoch` (`ZERO_HASH` when epoch < 0), not
necessarily the floor's `checkpointHash`.

**`FloorMembership` exact byte layout** (key `snapfloor/membership`):

```
u16 version = 1
32  floorStateRoot          # == SnapshotFloor.stateRoot
32  floorCoverageDigest     # == SnapshotFloor.stateCoverageDigest
i64 floorChainlength        # == SnapshotFloor.checkpointChainlength (F.cl)
u32 moduleCount
module entries sorted by UTF-8 name:
  str moduleName
  32  moduleRoot            # == SnapshotFloor modules[module].root
  u64 leafCount             # == SnapshotFloor modules[module].leafCount == image leafCount
  u64 imageBytes            # == exact byte length of the canonical FloorMembershipImage value
  32  keySetDigest          # SHA256("BIGT-FLOORMEM-V1" || str(moduleName) || u64(leafCount) || keyHash_0 || ... || keyHash_{leafCount-1})
```

`keyHash_i` are the raw 32-byte leaf `keyHash` values of the floor baseline
in ascending unsigned byte order, `str(moduleName) = u32(len) || moduleName`.

**`FloorMembershipImage` exact byte layout** (key `snapfloor/mtree_<moduleName>`):

```
u16 version = 1
32  moduleRoot              # == SnapshotFloor modules[module].root
u64 leafCount
leaf records sorted ascending unsigned byte order by keyHash (leafCount entries):
  u32 keyMaterialLen        # <= MAX_KEY_MATERIAL_BYTES = 65536
  keyMaterial bytes         # u16(len(domainTag)) || domainTag || keyBytes (R19)
  32  valueHash             # SHA256(0x04 || canonical at-F leaf value bytes)
```

This is a **compact leaf-only** image: no depth-256 SMT internal nodes are
stored (the previous full node image grew by `N * (256 - log2 N)` nodes).
Exact size accounting: `imageBytes = 42 + sum_i (36 + keyMaterialLen_i)` bytes
(header `2 + 32 + 8 = 42`; 4-byte length + 32-byte `valueHash` per leaf).
Node-local resource caps: `snapshot.maxFloorImageBytes = 512 MiB` per module
and `snapshot.maxFloorImageLeaves = 8,000,000`; exceeding either refuses the
local floor materialization/import with a local resource error and never
drops leaves or changes the state root.

Verification (complete checklist, exact; any failure is
`TransientCheckException` defer): parse `snapfloor/membership` strictly
(version 1, no trailing bytes; non-zero reserved bits fail); require exact
equality of its header fields with `SnapshotFloor`: `floorStateRoot ==
floor.stateRoot`, `floorCoverageDigest == floor.stateCoverageDigest`,
`floorChainlength == floor.checkpointChainlength`, `moduleCount ==
floor.moduleCount`; require exact module-set equality with
`SnapshotFloor.modules` (same sorted module names, no missing or extra entry).
Require `SnapshotFloor.stateRoot` to equal `SHA256("BIGT-STATE-V1" ||
canonical(ordered (moduleName, module.root)))` over that sorted module map
(§4.2); a module's SMT root is compared with its own module entry, never with
`floor.stateRoot`. For every module entry: `moduleRoot ==
SnapshotFloor.modules[module].root`, `leafCount ==
SnapshotFloor.modules[module].leafCount`, `imageBytes == exact byte length of
the stored image value`; a `snapfloor/mtree_<module>` key must exist for every
module in the map and no `mtree_` key may exist for a module not in the map
(missing/extra image defers). Parse each image strictly (version 1, no
trailing bytes); require its header `moduleRoot ==
FloorMembership.modules[module].moduleRoot` and `leafCount ==
FloorMembership.modules[module].leafCount`, and the actual number of leaf
records equals `leafCount`; for every leaf recompute `keyHash = SHA256(0x02 ||
namespaceHash || keyMaterial)` using the A.8 namespace assigned to that leaf's
entry (all leaves of module `<name>` use namespace `<name>` for
`core`/`bridge`/`token`/`stake`/`lookback`/`validator`, and `module:<name>` for
selected modules; an unknown, cross-module or namespace-less leaf fails
closed); require strictly ascending unique `keyHash` values; recompute
`keySetDigest = SHA256("BIGT-FLOORMEM-V1" || str(moduleName) || u64(leafCount)
|| keyHash_0 || ... || keyHash_{leafCount-1})` and require equality with the
`FloorMembership` entry; recompute `leafHash = SHA256(0x03 || keyHash ||
valueHash)` and the module SMT root over all leaves and require equality with
the module's `moduleRoot`/`SnapshotFloor.modules[module].root`; require
`imageBytes` equality with the actual serialized length and the linear size
formula `42 + sum_i (36 + keyMaterialLen_i)`. R21 membership at `C` for a row
whose owner is at/below `F.cl`: compute the row's canonical
`keyMaterial`/`keyHash` from the A.8 domain tag and A.1 key bytes; the row is a
floor-member iff that `keyHash` is present in the verified sorted leaf list
(binary search; duplicates fail closed) and the image passed the root/
`keySetDigest` checks; at-C value/lifecycle columns are then computed from
canonical transitions in `(F.cl, C.cl]` (the at-F `valueHash` is not required
to equal the at-C value). A row whose `keyHash` is absent from the floor image
and whose owner is at/below `F.cl` is excluded; a missing, corrupt,
over-cap or unverifiable `membership`/`mtree_<module>` record is **defer**
(R5), never an assumption. Local floor commit builds both records atomically
from the locally verified at-F baseline; snapshot import builds them from the
imported verified leaves. They are never in the root or imported, are never
cleared by cleanup or by a failed/discarded import, and are replaced only with
a strictly higher floor or cleared only by an operator full-DB reset. The image size is
linear O(N); Phase 0.5/3b benchmarks record image bytes, startup root
verification and membership lookup at 10k/100k/1M leaves (scale test).
Negative tests cover every mismatch above: each `FloorMembership` header field,
module-set equality (missing/extra module), per-module `moduleRoot`/`leafCount`/
`imageBytes`/`keySetDigest`, image header fields, unsorted/duplicate `keyHash`,
wrong namespace/domain, an extra `snapfloor/mtree_` key and a wrong
`SnapshotFloor.stateRoot` reconstruction.

**`HeaderChainAnchor` exact byte layout** (key
`snapfloor/hdranchain_<anchorChainlength>` with decimal `anchorChainlength`):

```
u16 version = 1
i64 checkpointChainlength   # finalized checkpoint C.cl for which the digest was computed
32  checkpointHash          # finalized checkpoint C hash
i64 anchorChainlength       # = max(0, checkpointChainlength - W_confirmed) - 1; equals key suffix
32  headerChainDigest       # headerChainDigest(anchorChainlength) per R20/A.9
```

Validation requires the key suffix to equal `anchorChainlength`, the formula
`anchorChainlength = max(0, checkpointChainlength - W_confirmed) - 1`, and
the digest to match A.9 `lookback:hdrchain` when that lookback root is
retained and the `hdranchain_<headerAnchorChainlength>` record referenced by
`SnapshotFloor` (same `anchorChainlength`/digest). Snapshot import and local
floor commit write the record atomically with `floor`/`membership`/`mtree`.
Before B23 deletes any `blocks` header or `txreward` row below
`C.cl - W_confirmed`, the record for `anchorChainlength =
max(0, C.cl - W_confirmed) - 1` must already be durably committed in the
core store (own transaction before the delete); a missing/mismatched record
refuses deletion and defers restoration. Records are Node-local, never in the
root/imported, never cleared by time cleanup, and retained until operator
reset (small fixed-width records per finalized checkpoint).

`ImportJournal` exact byte layout:

```
u16 version = 1
u8  phase                  # 1 PREPARED, 2 COMMITTED, 3 ACTIVE
32  snapshotId
32  snapshotCommitment
i64 checkpointChainlength
i64 checkpointSlot
i64 checkpointEpoch
32  stateRoot
32  stateCoverageDigest
u32 storeCount
store entries sorted by UTF-8 name:
  str storeName || u64 stagedRowCount || 32 stagedHash
```

`stagedHash = SHA256("BIGT-STAGE-V1" || concat(staged rows sorted by
(domain UTF-8, leaf_key unsigned)))`, each row serialized as
`str(domain) || u32(len(leaf_key)) || leaf_key || 32 row_hash`; `str(x) =
u32(len) || UTF-8(x)`. `stagedRowCount` is the number of staged rows for that
store and `stagedHash` must equal the recomputed hash over the store's
`snapshot_staging` rows for `snapshotId`.

**Staging and applied-marker storage (Node-local tables).** Both tables are
created in every store implementing `SnapshotImportStore` (core and every
selected module store), are Node-local (never in the root or imported), and
are classified in A.2/A.8:

```
snapshot_staging(
  snapshot_id   BYTEA NOT NULL,          -- 32 bytes
  store_name    VARCHAR(64) NOT NULL,
  domain        VARCHAR(64) NOT NULL,    -- A.8 domain tag of the entry
  row_ordinal   BIGINT NOT NULL,         -- 0-based ordinal within (snapshot_id, store_name, domain), sorted by leaf_key unsigned
  leaf_key      BYTEA NOT NULL,          -- A.1 canonical keyBytes (no domain tag)
  leaf_value    BYTEA NOT NULL,          -- A.1 canonical leaf value bytes
  row_hash      BYTEA NOT NULL,          -- SHA256("BIGT-STAGE-ROW-V1" || str(domain) || u32(len(leaf_key)) || leaf_key || u32(len(leaf_value)) || leaf_value)
  PRIMARY KEY (snapshot_id, store_name, domain, leaf_key)
)
snapshot_apply_state(
  store_name                    VARCHAR(64) PRIMARY KEY,
  applied_snapshot_id           BYTEA NOT NULL,   -- 32 bytes
  applied_checkpoint_hash       BYTEA NOT NULL,   -- 32 bytes
  applied_checkpoint_chainlength BIGINT NOT NULL
)
```

Staging rows are idempotent by `(snapshot_id, store_name, domain, leaf_key)`
and are enumerated for recovery with `SELECT DISTINCT snapshot_id FROM
snapshot_staging` in each store; `snapshot_apply_state` is a single row per
store written in the same transaction as `swapStaged(snapshotId)` (its
`applied_snapshot_id` and checkpoint fields must equal the journal/floor
being applied). A local floor advance (`floorSource = 0`) upserts every
store's marker to `(ZERO_HASH, target checkpoint hash, target checkpoint
chainlength)` before the core floor transaction. Neither table is cleared by
time cleanup; staging rows are deleted for a `snapshotId` after the completion
transaction and orphan rows by the recovery rules below; the applied marker
always reflects the current floor identity and is reconciled idempotently when
no `PREPARED`/`COMMITTED` journal exists (B24).

**Cross-store two-phase protocol (R24/R11).** All module stores may be
separate PostgreSQL schemas/databases. Each store implements the capability
seam (`SnapshotImportStore`; no new methods on `BlockStoreInterface`):
`stage(snapshotId, rows)` writes a deterministic staging area in
`snapshot_staging` rows in per-store transactions without touching live
tables; `swapStaged(snapshotId)` deletes the selected live domains, inserts
the staged rows, and writes the store-local `snapshot_apply_state` marker in
one transaction; `discardStaging(snapshotId)` deletes the `snapshot_staging`
rows for `(snapshotId, store_name)`; `discardOrphanStaging()` deletes every
`snapshot_staging` row in the store when no `PREPARED`/`COMMITTED` journal
exists (all rows belong to completed or aborted attempts; the committed floor
is the only live source), or rows whose `snapshot_id != journal.snapshotId`
while an in-flight `COMMITTED` journal names `S`. Staging is idempotent by
`(snapshotId, storeName)` and row identity.

Coordinator (core store) protocol:

1. Validate/verify the snapshot and write every store's staging rows into
   `snapshot_staging`. An import starts only when no `PREPARED`/`COMMITTED`
   journal exists (a matching transient `ACTIVE` marker is cleared first). If
   any store fails, discard all staging for the attempt; live tables are
   untouched. No `PREPARED` journal is written before every store's staging
   rows are durable, so a crash during staging leaves staging rows enumerable
   by `snapshot_id` (and no `PREPARED`/`COMMITTED` journal) for orphan cleanup.
2. Write `journal` phase `PREPARED` with every store's staged counts/hash
   (single transaction in the core store). Live tables are still untouched;
   node reads/duty remain refused while a `PREPARED`/`COMMITTED` journal
   exists (and a mismatching/corrupt `ACTIVE` journal defers).
3. Advance `journal` to `COMMITTED` in one transaction. **This is the single
   commit point**; after it, recovery always rolls forward.
4. For each store in deterministic name order, call `swapStaged(snapshotId)`
   (one transaction per store; commit writes its local
   `snapshot_apply_state` marker).
5. After every store reports an `snapshot_apply_state` marker with
   `applied_snapshot_id == snapshotId` and matching checkpoint fields, one
   atomic core-store completion transaction writes `snapfloor/floor`,
   `snapfloor/membership`, every compact `snapfloor/mtree_<module>`, the
   durable `snapfloor/hdranchain_<anchorChainlength>` record, seeds
   `floor_<C>`, and **clears the `journal` key** (an implementation may
   instead write phase `ACTIVE` here and delete it in the follow-up staging
   cleanup; a persisted `ACTIVE` journal must equal the committed floor and
   is cleared by recovery before serving). Only then allow reads and duty.

Crash/recovery matrix:

| Crash point | Recovery |
|---|---|
| No `PREPARED`/`COMMITTED` journal (before `PREPARED`, including mid-staging of a new attempt, or after completion with staging rows left) | Recovery first verifies/deletes any matching transient `ACTIVE` journal (phase `ACTIVE` with fields equal to `floor`; a mismatch defers as corrupt), then enumerates `SELECT DISTINCT snapshot_id FROM snapshot_staging` in every store and deletes **all** `snapshot_staging` rows there (an older completed attempt's rows and a crashed new attempt's rows are both orphan; the floor is the only live source and no `PREPARED`/`COMMITTED` journal exists), then reconciles `snapshot_apply_state` idempotently to the current `snapfloor/floor` identity (`(floor.snapshotId, checkpointHash, checkpointChainlength)`, or deletes markers when no floor exists); a marker ahead of the floor from a crashed local floor advance is rewritten back to the current floor, never treated as a fatal error. Live untouched; no journal `snapshotId` is needed and an older retained `ACTIVE` marker cannot mask new orphan staging rows. |
| After `PREPARED`, before `COMMITTED` | Journal `PREPARED` for `S`: discard all `snapshot_staging` rows for every `snapshot_id` (including `S`) in every store, clear journal, reconcile markers as in the row above; live untouched (the import can be retried from scratch) |
| After `COMMITTED`, before any `swapStaged` | Keep journal `COMMITTED` with `snapshotId = S`; reads/duty refused; delete any `snapshot_staging` row with `snapshot_id != S` (orphan); roll forward through steps 4-5; per-store swaps are idempotent |
| Mid-`swapStaged` transaction | Store transaction rolls back or commits atomically; recovery checks the local `snapshot_apply_state` row and skips (marker matches `S`) or reruns (no/mismatched marker) the store swap idempotently |
| Between store swaps | Recovery continues with unapplied stores in name order; a store with marker `!= S` is recovered before the completion transaction; no partial live state is readable because `journal` is `COMMITTED`, never `ACTIVE` |
| After all stores applied, before the completion transaction | Recovery verifies every local `snapshot_apply_state` marker matches `S`, then runs the atomic completion transaction (`snapfloor/floor` + `membership`/`mtree_<module>` + `hdranchain_<anchorChainlength>` + seed `floor_<C>` + journal clear/`ACTIVE`) |
| Completion transaction (step 5: `floor` + `membership`/`mtree_<module>` + `hdranchain_<anchorChainlength>` + `floor_<C>` + journal clear/`ACTIVE`) | One atomic core transaction: a crash before commit leaves journal `COMMITTED` and recovery rolls forward (already-applied stores skip by their marker); a crash after commit leaves the new floor/membership/mtree/anchor/`floor_<C>` live and `journal` cleared (or a transient `ACTIVE` matching the floor); a mismatch between written records defers as corrupt, never silently served |
| After completion (`journal` cleared or transient `ACTIVE`) | Recovery clears a matching transient `ACTIVE` journal, then replaces serving; delete `snapshot_staging` rows for `S` and any orphan `snapshot_id` (the same no-journal staging cleanup as the first row), keep `snapshot_apply_state`; a crash before that cleanup leaves orphan staging rows with no `PREPARED`/`COMMITTED` journal and is recovered by the no-journal row |

Recovery never reads or serves a partially swapped live store; a store whose
`snapshot_apply_state.applied_snapshot_id` is missing or `!= journal.snapshotId`
(and whose checkpoint fields do not match) is recovered before the completion
transaction. All
stages are idempotent and tested by crash injection (A.12/§16.3). `floor_<C>`
is seeded from the verified `snapfloor/floor` and A.9 lookback/windowed rows;
missing/corrupt/clear/mismatch cases are B17/B24. Local floor commit (Phase
3b, `floorSource = 0`) requires no `PREPARED`/`COMMITTED` journal (it refuses
and defers while an import is in flight); if a transient `ACTIVE` journal
matching the old floor exists it is deleted in the same core transaction that
writes the new floor, so no journal can outlive the floor it described (an
import completes with the journal cleared, so an import-then-local-floor-advance
has no journal to go stale). It first upserts every store's
`snapshot_apply_state` marker to `(ZERO_HASH, target checkpoint hash, target
checkpoint chainlength)` in each store transaction (aborting if any store
fails), then atomically writes
`floor`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>` +
`floor_<C>` in the core store transaction, with `snapshotId = snapshotCommitment
= ZERO_HASH` and zero module chunk fields; a crash before the core commit
leaves the old floor authoritative and recovery reconciles markers to it, a
crash after finds matching markers, and no stale imported marker or journal
survives an import-then-local-floor-advance transition.

### A.11 Snapshot wire catalogue and control-message caps (R26)

All snapshot P2P payloads are framed by the existing P2P codec (4-byte
length/checksum, 32 MiB default `p2p.maxMessageBytes`,
`P2PRelayService.java:79-80`). Commands are lowercase ASCII and <= 12 bytes
(`P2PCommands` rules).

**Common frame header.** Every snapshot message (request, response and
`snaprej`) starts with exactly:

```
u16 version = 1
u8  frameKind        # 1 REQUEST, 2 RESPONSE, 3 REJECT (only snaprej)
u32 requestId        # client-chosen nonzero correlation id; response/snaprej MUST echo the requestId
32  snapshotId       # ZERO for snapreq; for snapoff the offered snapshot's derived id
                     # SHA256("BIGT-FSS-ID-V1" || snapshotBodyHash); otherwise the
                     # request's snapshotId (responses/snaprej echo it); ZERO in snaprej
                     # when the snapshotId is unknown
```

All integers are big-endian; `str = u32 byteLength || UTF-8`; hashes are raw
32 bytes. A command has exactly one legal `(direction, frameKind)` request
form and one response form below; a wrong frameKind for the command, a
response whose `requestId` does not echo the outstanding request or whose
`snapshotId` differs from the outstanding request's `snapshotId` (the one
exception is `snapoff`, whose request `snapshotId` is ZERO and which therefore
carries the offered snapshot's derived `snapshotId` instead of an echo), an
unknown version, wrong chain/era/parameters, wrong module or out-of-range
index is rejected with `snaprej` (code 4/10) and no writes. `snapoff` always
echoes a `snapreq` `requestId`; any other unsolicited frame is rejected code 4.

| Command | Frame forms (after common header) | Caps |
|---|---|---|
| `snapreq` | REQUEST (client -> server), `snapshotId = ZERO`: `str chainId; u64 eraId; 32 genesisHash; 32 anchorCheckpointHash; i64 anchorChainlength; i64 anchorEpoch; u32 schemaVersion; u32 ruleVersion; u16 flags = 0`. Response: server sends `snapoff` with the same `requestId` or `snaprej`. No `snapreq` RESPONSE form exists. | `snapshot.maxRequestBytes = 4096` |
| `snapoff` | RESPONSE (server -> client) to `snapreq`, no REQUEST form: `32 snapshotBodyHash; 32 snapshotCommitment; 32 checkpointHash; i64 checkpointChainlength; i64 checkpointSlot; i64 checkpointEpoch; u32 schemaVersion; u32 ruleVersion; u32 bodyLen; u32 moduleCount; u64 totalLeaves; u64 chunkCount; u32 flags` (bit 0 = QC available, bit 1 = manifest indexed). The common-header `snapshotId` is the offered snapshot's id `SHA256("BIGT-FSS-ID-V1" \|\| snapshotBodyHash)`; because the `snapreq` header `snapshotId` is ZERO this is not an echo. The client recomputes the id from `snapshotBodyHash`, rejects a mismatch with `snaprej` code 2 no writes, and uses the validated id in every follow-up `snapbod`/`snapmnf`/`snapchnk`/`snapprf`/`snapabs`/`snapqc` request. | 1 KiB |
| `snapbod` | REQUEST (client -> server): empty payload (common header only, `snapshotId`, `requestId`). RESPONSE: `u32 bodyLen; bodyLen bytes canonical FSS body without QC; u32 manifestLen; manifestLen bytes canonical signed ModuleSelectionManifest` (A.13). A fresh node with no verified local `settings/moduleSelection` uses this authenticated manifest; a node with a persisted manifest requires exact equality; the signature is verified with the genesis-pinned `moduleSetAuthorityPubkey` and chain/era/genesis/parameters binding before any use. | request 4 KiB; response `snapshot.maxBodyMessageBytes = snapshot.maxBodyBytes + snapshot.maxModuleSelectionBytes + 4096` (`bodyLen <= snapshot.maxBodyBytes = 1 MiB`, `manifestLen <= snapshot.maxModuleSelectionBytes = 64 KiB`, total 1,118,208 bytes) |
| `snapmnf` | REQUEST: `str moduleName; u32 firstIndex; u16 maxEntries` (1..64). RESPONSE: `str moduleName; u32 firstIndex; u16 entryCount` (1..`maxEntries`); `entries[entryCount]: {u32 index, 32 firstKeyHash, 32 lastKeyHash, u32 leafCount, u32 rawBytes, 32 chunkHash}`; `proofs[entryCount]: 256 * 32 siblings` where each proof is the SMT membership path of that entry's leaf (domain `manifest:<module>`, namespace `manifest:<module>`, key = `u32(index)` big-endian, value = the 108-byte canonical entry bytes `{u32 index, 32 firstKeyHash, 32 lastKeyHash, u32 leafCount, u32 rawBytes, 32 chunkHash}`) under `modules[module].chunkManifestRoot`. | `snapshot.maxManifestBytes = 8 MiB` |
| `snapchnk` | REQUEST: `str moduleName; u32 chunkIndex`. RESPONSE: `str moduleName; u32 chunkIndex; u32 rawBytes; u32 leafCount; 32 chunkHash; rawBytes chunkBytes`. Normal chunk `rawBytes <= CHUNK_MAX_BYTES = 1 MiB`; an oversize canonical leaf (`> CHUNK_MAX_BYTES`, `<= MAX_CANONICAL_LEAF_BYTES = 24 MiB`) is returned as a single-leaf chunk (`leafCount = 1`, `rawBytes = leaf record bytes`). | request 4 KiB; response `snapshot.maxChunkMessageBytes = MAX_CANONICAL_LEAF_BYTES + 4096` (24 MiB + 4 KiB) |
| `snapprf` | REQUEST: `str moduleName; u32 firstLeafIndex; u16 maxLeaves` (1..256). RESPONSE: `str moduleName; u32 firstLeafIndex; u16 leafCount` (`1..maxLeaves`, actual count; the server packs whole leaves from `firstLeafIndex` until the response would exceed `snapshot.maxProofBytes` and returns the actual `leafCount`); `leaves[leafCount]: {u32 keyMaterialLen (<= 64 KiB); keyMaterial bytes; u32 valueLen; valueBytes; 256 * 32 siblings}` where `keyMaterial = u16(len(domainTag)) \|\| domainTag \|\| keyBytes` (R19) and the siblings are the 256-level SMT path under `modules[module].root`. If the canonical leaf record at `firstLeafIndex` exceeds `snapshot.maxProofBytes` (and `<= MAX_CANONICAL_LEAF_BYTES`), the server returns exactly that one leaf (`leafCount = 1`) with cap `snapshot.maxSingleLeafProofBytes = MAX_CANONICAL_LEAF_BYTES + 16384`; a response cannot fit its first leaf within the applicable cap rejects rather than truncating. The client recomputes `keyHash = SHA256(0x02 \|\| namespaceHash \|\| keyMaterial)`, `valueHash = SHA256(0x04 \|\| valueBytes)`, `leafHash = SHA256(0x03 \|\| keyHash \|\| valueHash)` and the root, then continues at `firstLeafIndex + leafCount`. | request 4 KiB; response `snapshot.maxProofBytes = 8 MiB` (or `snapshot.maxSingleLeafProofBytes = MAX_CANONICAL_LEAF_BYTES + 16384` for a single oversize leaf) |
| `snapabs` | REQUEST: `str moduleName; u32 keyMaterialLen; keyMaterial bytes` (full R19 `keyMaterial`, so both sides compute the same domain-tagged `keyHash`; `keyMaterialLen <= MAX_KEY_MATERIAL_BYTES = 64 KiB`, a larger length is rejected code 3/4). RESPONSE: `str moduleName; u32 keyMaterialLen; keyMaterial bytes; 256 * 32 siblings; u8 terminal = 1` (`1 = EMPTY`; 0 and other values are malformed). The client recomputes `keyHash` from the echoed `keyMaterial` and verifies the 256-bit path reaches an empty subtree under `modules[module].root`. | request `snapshot.maxAbsRequestBytes = MAX_KEY_MATERIAL_BYTES + 4096 = 69,632` (64 KiB key material plus framing/domain tag); response `snapshot.maxProofBytes = 8 MiB` |
| `snapqc` | REQUEST: empty payload. RESPONSE: `u32 qcLen; qcLen bytes SnapshotQC`. | request 4 KiB; response `snapshot.maxQcBytes = 8 MiB` |
| `snapvote` | REQUEST (validator -> peer/QC assembler, or relay): payload is exactly the canonical `SnapshotVote` record of §4.1 after the common header: `u16 version = 1; 32 snapshotCommitment; 32 checkpointHash; i64 checkpointChainlength; i64 checkpointEpoch; u32 validatorPubkeyLen = 2592; validatorPubkey bytes; 4627-byte signature` (`version` must equal the frame version). `snapshotVoteDigest` is recomputed from `snapshotCommitment` and is not trusted from the wire. RESPONSE: `u8 status` (`1 = accepted_new`, `2 = accepted_duplicate`); invalid/conflicting votes return `snaprej`. | request `snapshot.maxVoteBytes = 8192` (canonical payload 7305 + 39-byte header = 7344 bytes worst case); response 64 B |
| `snaprej` | REJECT (frameKind = 3, either direction): `u16 code` (1 version, 2 snapshotId, 3 over-cap, 4 malformed, 5 unavailable, 6 rate-limited, 7 proof/manifest mismatch, 8 conflict, 9 vote conflict/unknown signer, 10 unsupported frameKind); `u16 detailLen <= 256; detail bytes UTF-8`. Echoes `requestId` and `snapshotId` (ZERO if unknown). | `snapshot.maxRejectBytes = 1024` |

**Service bit and capability semantics.** Add `P2PServices.NODE_SNAPSHOT =
1L << 11` (next free bit after `NODE_NETWORK_LIMITED = 1L << 10`,
`P2PServices.java:9`). A node advertises the bit only while snapshot serving
is enabled and a verified `snapfloor/floor` snapshot is indexed; it clears the
bit while importing, rebuilding its floor/membership index or when no verified
snapshot is available, and re-advertises when the floor/snapshot changes (the
same re-advertise/reconnect requirement as `p2p.prunedBelow`). A peer without
the bit is never asked; a request to a non-serving peer returns `snaprej`
code 5.

**Versioning/addressing.** `snapshotId` binds every frame; `(moduleName,
chunkIndex)` addresses a leaf chunk 0..`modules[module].chunkCount-1`;
`firstIndex`/`entryCount` address manifest entries 0..`chunkCount-1`;
`firstLeafIndex`/`leafCount` address leaves within a module in ascending
`keyHash` order. A server rejects any index outside the bound of its
advertised snapshot; a client rejects a response whose `requestId`,
`snapshotId`, module, index or frameKind differs from its request; for
`snapoff` it validates the header `snapshotId` against
`SHA256("BIGT-FSS-ID-V1" || snapshotBodyHash)` and uses it for every
subsequent request.

**Manifest retrieval and proof.** `snapbod` gives the body, the `modules` map (each module includes `chunkCount`) and the signed `ModuleSelectionManifest` (A.13). Verify the manifest signature against the genesis-pinned `moduleSetAuthorityPubkey`, its `chainId`/`eraId`/`genesisHash`/`parametersDigest` binding, equality with any persisted `settings/moduleSelection`, and exact equality of its selected module names/versions with the body `modules` map and the local installed modules before using `schemaVersion`/`moduleSetVersion`; missing/forged/extra/mismatched manifest rejects with no writes. For each module, fetch `snapmnf` pages
starting at `firstIndex=0` until `firstIndex+entryCount == chunkCount`;
entries must be contiguous, strictly ascending by index, non-overlapping and
complete; verify each manifest entry's SMT inclusion proof (entry bytes as the
leaf value, key `u32(index)`) against `modules[module].chunkManifestRoot`
(domain `manifest:<module>`; see §4.2/A.8). A missing/extra/out-of-order
entry, bad proof, or an entry whose `firstKeyHash`/`lastKeyHash` is not
increasing across adjacent entries rejects with no writes.

**Chunk/proof verification.** Fetch `snapchnk` for each missing chunk index;
match `rawBytes`, `leafCount`, `firstKeyHash`, `lastKeyHash` and `chunkHash =
SHA256("BIGT-CHUNK-V1" || chunkBytes)` against the manifest entry; parse
canonical leaves in ascending `keyHash` order. For a full-module import,
rebuild the module SMT from all leaves and require equality with
`modules[module].root`; proof pages are not required. For a light/partial
query, fetch `snapprf` pages and verify each returned leaf's recomputed
`keyHash`/`leafHash` and 256-level proof against `modules[module].root`; use
`snapabs` for an absence query (request carries the full `keyMaterial`; the
response echoes it and carries the 256-level siblings). `snapqc` is verified
per R14 over the body/commitment. Any proof/root mismatch, truncated message,
extra/duplicate chunk, hash conflict, or over-cap frame rejects with no writes.

**Vote transport and QC assembly.** `snapvote` carries the canonical `SnapshotVote` (§4.1) between validators/relays and the QC assembler; it is off-consensus and never blocks proposal, attestation, confirmation or finality. The common-header `snapshotId` and every payload field must bind the same verified snapshot/body: the assembler reconstructs/validates `(snapshotCommitment, checkpointHash, checkpointChainlength, checkpointEpoch)` from the verified body/anchor (`C == A`) and rejects any mismatch (code 7/8) with no writes; a vote for an unknown/unverified body is held pending until the body is verified or rejected. On receipt:
(1) parse exact canonical `SnapshotVote`, require its `version` equals the common frame version (1), `validatorPubkeyLen == 2592`, and exact message length; compute `snapshotVoteDigest = SHA256("BIGT-FSS-VOTE-V1" || snapshotCommitment)` and verify the `validatorPubkey` is a member of the pinned anchor validator set (for `C == A`; unknown signer rejects code 9) using `validatorPubkey` (and its SHA-256 as signer identity); (2) verify the ML-DSA-87 signature over `snapshotVoteDigest` with that pubkey (wrong length/signature rejects code 4/9); (3) require `snapshotCommitment == SHA256("BIGT-FSS-COMMIT-V1" || snapshotBodyHash)` for the verified body and exact equality of `checkpointHash`, `checkpointChainlength`, `checkpointEpoch` with the body/anchor checkpoint (mismatch rejects code 7/8 no writes); (4) per signer and checkpoint accept exactly one `(snapshotCommitment, snapshotVoteDigest)`; an identical re-send is `accepted_duplicate`, and a different digest/commitment for the same `checkpointEpoch`/`checkpointHash` rejects code 9 and logs equivocation (the local donor validator's own signing guard is R25/A.12); (5) a QC is assembled only from verified votes for one snapshot id/commitment with supermajority `signedWeight * 3 > totalWeight * 2`, in the R14 canonical index/bitmap/signature order; votes for different digests or commitments are never mixed. Votes are not persisted in FSS/root state; a peer may relay verified votes.

**Resume/timeouts/limits.** Defaults (config-named, protocol-compatible):
`snapshot.requestTimeoutMs = 10000`, `snapshot.maxRetries = 3` per peer with
exponential backoff 1s..60s, `snapshot.maxInflight = 4`,
`snapshot.maxChunksPerSecond = 8` per peer, `snapshot.maxConcurrentRequests =
2`, `snapshot.maxVotesPerSecond = 8` per peer. The client records verified
chunk indices/hashes in staging; on timeout or error it requests only missing
indices, may rotate peers, and never applies a partial result. A same-index
chunk with the same hash is idempotent; a different hash rejects the session
(`snaprej` code 8/abort). If `snapoff` changes snapshotId or the body/QC
checkpoint binding changes, all staged chunks for the old snapshotId are
discarded. Unknown commands/versions and malformed lengths are rejected by the
P2P layer or `snaprej` code 4. All caps (small request 4 KiB, absence request
`MAX_KEY_MATERIAL_BYTES + 4096 = 69,632` bytes, reject 1 KiB, normal
chunk message `MAX_CANONICAL_LEAF_BYTES + 4096` with normal chunks <= 1 MiB
and a single oversize leaf <= 24 MiB, body 1 MiB, `snapbod` total 1,118,208
bytes including the 64 KiB manifest, manifest page 8 MiB, normal proof page
8 MiB, single-leaf proof page <= `MAX_CANONICAL_LEAF_BYTES + 16384` = 24 MiB +
16 KiB, QC 8 MiB, vote 8 KiB) are below the 32 MiB P2P default; the 1 MiB
`CHUNK_MAX_BYTES` cap applies to leaf chunk bytes only. `MAX_KEY_MATERIAL_BYTES
= 64 KiB` and `MAX_CANONICAL_LEAF_BYTES = 24 MiB` are protocol constants;
`snapchnk` rawBytes/leafCount and `snapprf` leafCount are re-derived and
rejected when they exceed the request or the applicable cap.

### A.12 Snapshot-vote guard, `blocks.slot`, and legacy `posvalidators` rules (R25/R27)

**Snapshot-vote guard (`duty` service, R25).** Add the Node-local `duty` key
`snapshot_vote_<sha256(pubkey)>_<epoch>` with `<epoch>` as decimal
`checkpointEpoch` (A.3/A.8; service
namespace `validator`, module `validator`, domain tag `pos_state:duty`,
class Node-local). Value exact bytes:

```
u16 version = 1
i64 checkpointEpoch
32  checkpointHash
32  snapshotVoteDigest
32  snapshotCommitment
```

Before returning a snapshot-vote signature, the validator atomically reads
and writes the guard for `(pubkey, checkpointEpoch)`:
absent -> write the exact record then sign; existing with identical
`checkpointHash`/`snapshotVoteDigest`/`snapshotCommitment` -> idempotent (same
digest); existing with any differing field -> refuse the signature and log
equivocation evidence. If the guard store is unreadable/errors, fail closed
(no signature). The guard is never carried in a snapshot/root, survives
restart, and is reset on snapshot import; a restored validator refuses
snapshot-vote signing for epochs `<= imported floor checkpointEpoch` and for
other epochs until an explicit per-validator out-of-band guard import/operator
acknowledgement (local, authenticated, logged; never part of FSS/root), while
normal proposal/attestation duty is unaffected (off-consensus). Cleanup may
clear a guard only on explicit local key rotation/operator reset (B18);
there is no time/chain-based delete of the guard while the validator key is
active.

**`blocks.slot` canonical value (R27).** The additive header column is
`slot bigint NOT NULL DEFAULT -1` (A.2). Canonical root/selector values:
- BEACON block admitted by v6 code: `slot = signed SlotData.getSlot()` (must
  be >= 0; a missing/negative slot is unreadable state, not a leaf value).
- Non-BEACON block (including genesis/INITIAL, TRANSFER, ORDER, STAKE, etc.):
  exactly `slot = -1`; no body scan, no SlotData lookup, deterministic across
  all writers.
- Legacy/migrated/pruned-body store: the additive column default is `-1`;
  migration may backfill a retained non-blank BEACON body from
  `SlotDataCodec.slotOf` before pruning only when the signed SlotData parses;
  any BEACON row remaining at `-1` (or an unparseable/blank body) is missing
  state: the selector and root computation **defer**, never commit/guess
  `-1`. There is no compliant fresh-genesis chain with a BEACON `-1`.
Tests cover BEACON signed slot, non-BEACON `-1`, migrated/legacy BEACON
defer, and no body read for non-BEACON rows.

**Legacy/canonical `posvalidators` (R27).** Root/snapshot membership is
exactly the boundary-keyed `validators_<epoch>_<boundaryBeacon>_chain` row
(the `SlotService.boundarySnapshotKey` form, `SlotService.java:982-989`),
where `boundaryBeacon` is the canonical epoch-boundary beacon for `epoch` on
`ancestry(C)` at `<= C.cl` and `epoch >= E_slot(C) - W_epoch` (A.4). The
shared `validators_<epoch>` fallback row and legacy
`validators_<epoch>_<boundaryBeacon>` key (without `_chain`) are **excluded**
from the root and snapshot import; sibling/off-ancestry boundary rows are
excluded. A missing canonical `_chain` row for an in-window epoch whose
canonical boundary exists on `ancestry(C)` is defer (never substituted by
shared/legacy rows). A fresh v6 chain writes the `_chain` key
(`SlotService.chainScopedSnapshot` returns true); implementation must root only
that key and canonicalize the read fallback accordingly. Tests cover canonical
`_chain` membership, shared/legacy exclusion, sibling boundary exclusion and
missing-`_chain` defer.

### A.13 Canonical coverage manifest, `schemaVersion` and golden vectors (R22)

**`schemaVersion` composition.** The FSS body field is
`schemaVersion u32 = (SNAPSHOT_SCHEMA_FORMAT_VERSION << 16) |
MODULE_SCHEMA_SET_VERSION`, with `SNAPSHOT_SCHEMA_FORMAT_VERSION = 1` and
`MODULE_SCHEMA_SET_VERSION = 1` at baseline (from the signed module-selection
manifest). It is not the mutable PostgreSQL `settings.version` string. The
compiled `coreSchemaVersion` is 1 at baseline and maps to
`settings.version == "08"` (settings version code 8; migration string map
`"03"→3, "05"→5, "06"→6, "07"→7, "08"→8`) **plus** the Phase 1 additive
column/index probes; a missing/unknown string, missing probe or unknown
core/module version fails closed. Each selected module has its own compiled
`modules[module].version u32`; a module codec that does not accept that exact
version refuses the snapshot. The coverage manifest commits the sorted
`moduleVersion` map and all version fields below.

**Signed module-selection manifest (`ModuleSelectionManifest`).** Exact
canonical bytes:

```
ModuleSelectionManifest {
  u16 version = 1
  str chainId
  u64 eraId
  32 genesisHash
  u32 moduleSetVersion
  u32 moduleCount
  for each module sorted by UTF-8 name:
    str moduleName
    u32 moduleVersion
  32 parametersDigest
  u8  signatureAlgorithm = 1       # ML-DSA-87, PQConstants.java:48
  u16 signatureLen = 4627
  signature bytes                  # ML-DSA-87 over moduleSetDigest
}
moduleSetDigest = SHA256("BIGT-MODULESET-V1" || all bytes before signatureAlgorithm)
```

- **Signer and genesis supply.** The signature is made by the module-set
  authority key pinned in genesis parameters (`moduleSetAuthorityPubkey`, the
  2592-byte ML-DSA-87 public key of R12, a new field in the shared
  `rule-activation-and-block-rules` group, covered by `parametersDigest`; the
  fresh-genesis requirement and L0 release boundary of R12 apply). The key is
  supplied in the genesis/chain-parameter bundle at genesis together with the
  signed `ModuleSelectionManifest`, has no activation height, cannot change
  without a fresh genesis, and its private key is held out of band by the
  module-set authority and never shipped in node configuration or the
  snapshot. The manifest embeds the chain/era/genesis and current
  `parametersDigest`; the node verifies the signature with the genesis-pinned
  authority key and requires exact equality of `chainId`, `eraId`,
  `genesisHash` and `parametersDigest` with the chain parameters.
- **Persistence and fresh-node source.** The canonical manifest bytes are
  mandatory in the genesis/chain-parameter bundle distributed with the fresh
  genesis artifact and are also carried in every `snapbod` response (A.11) so
  a fresh node that has only the genesis-pinned authority key and no local
  `settings` row obtains the manifest authenticated. The node verifies the
  signature with `moduleSetAuthorityPubkey`, the `chainId`/`eraId`/
  `genesisHash`/`parametersDigest` binding, equality with any persisted
  `settings` row `name = 'moduleSelection'` (`settings` is Node-local
  metadata), and exact equality of its module names/versions with the
  snapshot body's `modules` map and the installed selected modules before
  using it; a valid manifest is persisted in `settings/moduleSelection`.
  Missing, malformed, forged, extra, conflicting or unknown module/manifest
  fails closed with no writes.
- **Version derivation.** `MODULE_SCHEMA_SET_VERSION = manifest.moduleSetVersion`
  (baseline 1) and `schemaVersion = (1 << 16) | moduleSetVersion`. A node's
  compiled expected module-version table (baseline `core = 1`, `lookback = 1`,
  plus every selected module's compiled schema version) must match
  `manifest.moduleVersion` exactly; `moduleSetVersion` MUST increase by 1
  whenever the selected module-name set or any `moduleVersion` changes and
  must stay identical for an unchanged set. A mismatch, a non-monotonic
  change, or a missing/extra module fails closed. `modules[module].version` in
  the FSS body equals the manifest's `moduleVersion` for that module.

**Canonical `coverageManifestBytes`.** Let `str(x) = u32(byteLength) ||
UTF-8(x)`, `strlist(L) = u32(len(L)) || str(x)` for each element (lists are
already in their specified order), and `uN` be big-endian fixed width. The
exact bytes are:

```
CoverageManifest {
  u16 version = 1
  u32 schemaVersion
  u16 snapshotSchemaFormatVersion = 1
  u16 coreSchemaVersion = 1
  u16 settingsVersionCode = 8
  u32 moduleSetVersion = 1
  u32 moduleVersionCount
  for each module sorted by UTF-8 name:
    str moduleName
    u32 moduleVersion
  u32 entryCount
  for each entry sorted by (u8 kind, UTF-8 name bytes):
    u8  kind                 # 1 table, 2 service, 3 synthetic, 4 prefix
    str name                 # table name, service name, synthetic name, or <service>/<prefix> for kind 4
    u8  class                # 1 Include, 2 Derived-recompute, 3 Node-local, 4 Drop, 5 Mixed
    str namespace
    str module
    str domainTag
    u8  windowPolicy         # 0 full-state, 1 R15-windowed, 2 not-in-root, 3 mixed (A.4/A.7), 4 artifact-metadata, 5 partial-window
    str keyEncoding          # exact A.8 Key encoding label
    str valueEncoding        # exact A.8 Value encoding label
    str atCPredicate         # exact A.8 At-C / predicate label
    strlist keyColumns       # derived by the rules below: table key columns; ROW_HASH included columns; ["key"] for services; ["service","key"] for table:pos_state; empty for synthetic
    strlist includedColumns  # A.2 included columns in DDL order; empty for service/prefix/synthetic
    strlist excludedColumns  # A.2 excluded columns in DDL order; empty for service/prefix/synthetic
    strlist prefixes         # A.8 Key prefixes in ascending UTF-8 order for kind-2 services; empty for table/prefix/synthetic entries and services whose A.8 cell is none
}
```

**`keyColumns` and `pos_state` container derivation.** The rules are exact
and mechanical:
- **Column-keyed SQL table:** `keyColumns` = the A.2 Leaf key columns in key
  order (integers big-endian fixed width, BYTEA/hash raw bytes, text
  `u32(byteLen) || UTF-8`).
- **`ROW_HASH` table** (`matching`, `multisignaddress`, `paymultisignaddress`,
  `userdata`): `keyColumns` = the included value columns in DDL order (the
  exact ordered list hashed by `ROW_HASH`; `includedColumns` holds the same
  list); `keyBytes = ROW_HASH = SHA256("BIGT-ROW-V1" || canonical(included
  columns))` (32 bytes), and `keyMaterial = u16(len(domainTag)) || domainTag
  || keyBytes`.
- **Service entry (kind 2):** `keyColumns = ["key"]`; `keyBytes =
  u32(byteLen) || UTF-8(pos_state.key)` (the raw key string); the service
  identity is only in `domainTag = pos_state:<service>` (the `service` column
  is not repeated in `keyBytes`); `includedColumns`/`excludedColumns` are
  empty (the value encoding is in A.3/A.7); `prefixes` is the service's A.8
  `Key prefixes` cell sorted ascending UTF-8 (empty when the cell is `none`),
  and MUST equal the sorted suffix list of its kind-4 children.
- **Container `table:pos_state`:** `domainTag = pos_state` (literal container
  tag, never used in a leaf; all leaves use the kind-2 `pos_state:<service>`
  tags), `keyColumns = ["service","key"]` (the A.2 composite leaf key
  columns in order; `service` is classified as a key/tag-source column, not
  left unclassified), `includedColumns = ["value"]`,
  `excludedColumns = ["id","service_key_md5"]`, `prefixes = []`. Every
  `pos_state` DDL column (`id`, `service`, `key`, `value`,
  `service_key_md5`) is therefore classified exactly once.
- **Synthetic entry (kind 3):** all four column lists and prefixes empty; key/
  value encoding is A.9/A.5/A.11.
- **Prefix entry (kind 4):** emitted for every prefix listed in the A.8
  `Key prefixes` column of a kind-2 service entry (one entry per prefix, never
  for `none`), named `<service>/<prefix>` (e.g. `leak/pending_`,
  `pos/slotsight_`). It inherits `namespace`, `module`, `domainTag`,
  `keyEncoding`, `valueEncoding` and `atCPredicate` from its parent service
  entry and has all four column/prefix lists empty. Its `class` and
  `windowPolicy` are concrete and never `5` (Mixed) or `3` (`mixed (A.4/A.7)`):
  for a non-Mixed service the prefix entry copies the service's class code and
  windowPolicy code (e.g. `slotmap/beacon_` = class 1, windowPolicy 1;
  `casper/ckpt_` = class 3, windowPolicy 2; `ancckpt/fold_` = class 2,
  windowPolicy 2); for a Mixed service the prefix entry uses the exact
  per-prefix class/window below. Every prefix entry is required: a prefix with
  no kind-4 entry, a duplicate, or a kind-4 entry with class 5/windowPolicy 3
  fails closed. The Mixed per-prefix class/window table (class codes as above,
  window codes 0 full-state / 1 R15-windowed / 2 not-in-root):

  | Mixed service | Prefixes | Class | windowPolicy |
  |---|---|---|---|
  | `leak` | `pending_` | 3 Node-local | 2 |
  | `leak` | `applied_epoch_`, `base_`, `baseupto_`, `brevert_`, `cover_`, `delta_`, `done_`, `fstate_`, `leakb_`, `leakburn_`, `owner_`, `revert_` | 1 Include | 1 R15-windowed |
  | `pos` | `slotsight_`, `usedslot_` | 3 Node-local | 2 |
  | `pos` | `bridgeburn_`, `issuedlock_`, `issuedlockinfo_` | 1 Include | 0 full-state |
  | `randao` | `withheld_` | 2 Derived-recompute | 2 |
  | `randao` | `fseed`, `fsep` | 1 Include | 0 full-state |
  | `withdraw` | `cursor` | 3 Node-local | 2 |
  | `withdraw` | `bondrel_`, `brel_`, `rel_`, `relb_`, `wep_`, `wrel_` | 1 Include | 1 R15-windowed |

  The parent kind-2 Mixed service row remains class 5 / windowPolicy 3; its
  prefix rows are what commit each prefix's rooted classification into
  `coverageManifestBytes`/`stateCoverageDigest`. Non-Mixed services with
  prefixes get kind-4 rows only if their A.8 `Key prefixes` column is non-empty
  (all of `ancckpt`, `attestation`, `brfact`, `bridge_confirm`, `casper`,
  `chainlen`, `duty`, `exitnonce`, `genesis`, `genseed`, `payoutscan`,
  `posexit`, `posslash`, `posslash_ev`, `postx`, `posvalidators`, `prune`,
  `refout`, `slash`, `slashout`, `slashprogress`, `slotmap`, `snapfloor`,
  `stake_bonds` service, `stakeact`, `stakeconf`).

`stateCoverageDigest = SHA256("BIGT-COVERAGE-V1" || coverageManifestBytes)`.
Entry fields are generated mechanically from Appendix A.2/A.3/A.8/A.9/A.10/
A.11/A.12; `entryCount` includes every table, service, **prefix** (kind 4, one
per A.8 service prefix) and synthetic entry, each exactly once and sorted by
`(kind, name UTF-8 bytes)` (so kind-4 entries sort after kind-3 synthetics and
before any later kind). An unknown, extra, missing, duplicate, prefix-less or
namespace/domain-less entry, or a prefix with a Mixed/non-concrete class
code, fails closed. Map the A.8 Window policy labels to `windowPolicy`
codes as: `full-state` -> 0, `R15-windowed` -> 1, `not-in-root` -> 2,
`mixed (A.4/A.7)` -> 3, `artifact-metadata` -> 4, `partial-window` -> 5
(unspent/active full-state, consumed/spent R15-windowed: `orders`, `outputs`);
class labels starting with `Include` -> 1, `Derived-recompute` -> 2,
`Node-local` -> 3, `Drop` -> 4, `Mixed` -> 5; any other label fails closed.
Two independent implementations that produce the same Appendix A map must
produce byte-identical bytes and the same digest.

**Golden vector (format fixture).** Pin the encoding with this named
fixture (not a requirement that these are only entries in production); every
field is generated mechanically from the A.2/A.8 source row and a generated
check compares each fixture entry field-by-field with that source:
`version=1`, `schemaVersion=0x00010001`, snapshotSchemaFormatVersion=1,
coreSchemaVersion=1, settingsVersionCode=8, moduleSetVersion=1,
moduleVersionCount=2 (`core`=1, `lookback`=1), entryCount=2 sorted by kind/name:
1. kind=1 table `blocks` (A.2/A.8 `table:blocks` row), class=1, namespace
   `core`, module `core`, domainTag `blocks`, windowPolicy=1 (`R15-windowed`),
   keyEncoding `A.1 + A.4`, valueEncoding `A.1`, atCPredicate `A.6/A.4/R27`,
   keyColumns `["hash"]`, includedColumns
   `["height","prevblockhash","prevbranchblockhash","blocktype",
   "chainlength","confirmingbeacon","slot"]`, excludedColumns
   `["block","chainlengthlastupdate","confirmed","solid","inserttime"]`
   (both column lists in A.2 DDL order), prefixes `[]`;
2. kind=3 synthetic `lookback:hdrchain` (A.8/A.9 row), class=1, namespace
   `lookback`, module `lookback`, domainTag `lookback:hdrchain`, windowPolicy=0
   (`full-state`), keyEncoding `A.9`, valueEncoding `A.9`, atCPredicate `A.9`,
   all four lists empty.
The resulting `coverageManifestBytes` is **432 bytes** and
`stateCoverageDigest = 2f78330d6073700e0f0040f19138523ac3b3cb3cdaa168e28b8ef8b84b681045`
(`SHA256("BIGT-COVERAGE-V1" || bytes)`). `schemaVersion` baseline is
**0x00010001 (65537)**. (The earlier 291-byte fixture used abbreviated
`blocks` labels/columns; the twelfth pass regenerates it from the exact
A.2/A.8 row.)

**Golden vector B (ROW_HASH table, service entry, `table:pos_state`
container).** `version=1`, `schemaVersion=0x00010001`,
snapshotSchemaFormatVersion=1, coreSchemaVersion=1, settingsVersionCode=8,
moduleSetVersion=1, moduleVersionCount=1 (`core`=1), entryCount=3 sorted by
kind/name:
1. kind=1 table `matching`, class=1, namespace `module:orders`, module
   `orders`, domainTag `matching`, windowPolicy=0, keyEncoding
   `A.1+ROW_HASH`, valueEncoding `A.1`, atCPredicate `A.6`, keyColumns =
   includedColumns = `["txhash","tokenid","basetokenid","price",
   "executedQuantity","inserttime","blockhash","chainlength"]`,
   excludedColumns `["id"]`, prefixes `[]`;
2. kind=1 table `pos_state`, class=1, namespace `core`, module `core`,
   domainTag `pos_state`, windowPolicy=3, keyEncoding `A.1/A.3 + A.7`,
   valueEncoding `A.1/A.3`, atCPredicate `A.3/A.7 (per service)`, keyColumns
   `["service","key"]`, includedColumns `["value"]`, excludedColumns
   `["id","service_key_md5"]`, prefixes `[]`;
3. kind=2 service `fee`, class=1, namespace `core`, module `core`, domainTag
   `pos_state:fee`, windowPolicy=0, keyEncoding `A.1/A.3 + A.7`,
   valueEncoding `A.1/A.3 (A.7 singleton rules)`, atCPredicate `A.7`,
   keyColumns `["key"]`, all other lists empty.
The resulting `coverageManifestBytes` is **645 bytes** and
`stateCoverageDigest = 4dd0cc7230501963388adb873d140f0a09a548f52555abbc203600bf291a0ddc`.
`table:pos_state` now classifies `service` in `keyColumns` (the earlier
634-byte fixture omitted it and its hash is superseded); every `pos_state`
DDL column appears exactly once. The full Appendix A manifest digest generated
from the Phase 1 implementation is recorded in the Phase 1 evidence and must
equal the digest computed from A.8/A.13; all three fixtures and the full digest
are checked by a generated comparison against their A.2/A.8 source rows and
negative-tested for an unknown/extra/missing/duplicate entry and for any
fixture field differing from its source row.

**Golden vector C (Mixed service and per-prefix entries).** `version=1`,
`schemaVersion=0x00010001`, `snapshotSchemaFormatVersion=1`,
`coreSchemaVersion=1`, `settingsVersionCode=8`, `moduleSetVersion=1`,
`moduleVersionCount=1` (`core`=1), `entryCount=6` sorted by kind/name:
1. kind=2 service `pos`: class=5 (Mixed), namespace `bridge`, module `bridge`,
   domainTag `pos_state:pos`, windowPolicy=3 (`mixed (A.4/A.7)`), keyEncoding
   `A.3/A.7 (Include prefixes); A.3 (Node-local prefix)`, valueEncoding
   `A.3/A.7`, atCPredicate `A.7 (Include prefixes); A.3 (Node-local prefix)`,
   keyColumns `["key"]`, includedColumns/excludedColumns empty, prefixes
   `["bridgeburn_","issuedlock_","issuedlockinfo_","slotsight_","usedslot_"]`;
2. kind=4 prefix `pos/bridgeburn_`: class=1, namespace `bridge`, module
   `bridge`, domainTag `pos_state:pos`, windowPolicy=0, same inherited
   key/value/at-C labels, all four lists empty;
3. kind=4 prefix `pos/issuedlock_`: class=1, windowPolicy=0, same inherited
   fields/labels;
4. kind=4 prefix `pos/issuedlockinfo_`: class=1, windowPolicy=0, same
   inherited fields/labels;
5. kind=4 prefix `pos/slotsight_`: class=3 (Node-local), windowPolicy=2, same
   inherited fields/labels;
6. kind=4 prefix `pos/usedslot_`: class=3 (Node-local), windowPolicy=2, same
   inherited fields/labels.
The resulting `coverageManifestBytes` is **1260 bytes** and
`stateCoverageDigest = 997ab9a5d686a4d9cb79016ca74113324d47e42b9c25e965e88a6add9bfc4a3c`.
A fixture where `pos/slotsight_` is classed Include/windowPolicy 0 or
`leak/pending_` is classed Include/windowPolicy 1 must produce a different
digest and be rejected by the §16.3 prefix-classification negative test.
Fixtures A (`432` bytes / `2f78330d...1045`) and B (`645` bytes /
`4dd0cc72...a0ddc`) are unchanged by this addition because their entries have
no service prefixes.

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
| B7 | `SlotService.prunePosState` | `SlotService.java:2287-2324` | Wall-clock floor (`getCurrentEpoch() - ATTESTATION_LOOKBACK_EPOCHS`) for `posvalidators`, `pos`, `slotmap`; node-local `chainFloor = fin.epoch - 1` from `getLastFinalizedCheckpoint` for `chainlen`, `casper`, `withdraw`, `leak`; plus `attestation` prune (`:2339`) | Include rows (`posvalidators`, `slotmap`, `chainlen`, `withdraw`, `leak` epoch/block keys) use R15 C-derived windows (`E_slot(C) - W_epoch`, `C.slot - W_slot`, `E_chain(C) - W_epoch`, `C.cl - W_confirmed`) and R18. `pos` `slotsight_`/`usedslot_`, `casper` and `attestation` are **Node-local explicit exceptions** (may use local floors but must keep lookback); they are not in the root and their cleanup cannot change it. `pos` bridge prefixes are Include and never pruned. | Floor monotonic for Include rows; deletion by key range; must not delete rows inside the R15 window needed by `AncestryFold`, election lag, finality or leak; node-local cache cleanup must retain enough lookback to serve consensus |
| B7a | `SlotService.pruneAttestationKeys` | `SlotService.java:2339-2355` | Uses wall-clock `getCurrentSlot()` (`:2340`) minus `attestationLookbackSlots`; `attestation` is **Node-local** (gossip receive cache) | Explicit Node-local exception: not in root, so no R15/root boundary; `C.slot - W_slot` is the recommended retention floor derived from finalized C and must never use a floor higher than the local lookback; bridge `retainFromSlot` may conservatively lower it. | Delete only below the local lookback floor; never delete rows needed for live embedding/finality; idempotent key-range delete; root unaffected |
| B8 | `CasperService.pruneEquivocationState` (persisted `eq_`/`ceq_`) | `CasperService.java:2611-2634` | Removes in-memory maps and persisted `casper` `eq_`/`ceq_` rows below the caller's floor | **Node-local explicit exception**: `casper` is not in the root; persisted `eq_` (gossip evidence) and `ceq_` (chain-derived cache) may prune at local floors but must retain the lookback needed to rebuild consensus state. No root boundary applies. | Separate in-memory and durable operations; local floor monotonic; idempotent; cannot change the state root |
| B8a | `CasperService.pruneEpochVotes` | `CasperService.java:2279-2287` (called at `:7652` with `parent.epoch`) | Currently floor `finalizedEpoch - 1`; prunes in-memory vote maps and calls `pruneEquivocationState(floor, store)` | Node-local explicit exception: in-memory vote maps (`vote_`/`src_`/`tgt_`/`beacon_`/`evotes_`) and delegated persisted cache rows may prune at local floors; no root boundary. | Idempotent; root unaffected; keep lookback retention floor |
| B8b | `CasperService.pruneStaleEpochVotes` | `CasperService.java:2297-2309` (called at `:7441` with the epoch under evaluation) | Currently floor `currentEpoch - INACTIVITY_WINDOW_EPOCHS - 1` (= `epoch - 9`, `INACTIVITY_WINDOW_EPOCHS = 8` at `:2908`); prunes in-memory maps/ceiling and calls `pruneEquivocationState(floor, store)` | Node-local explicit exception: in-memory maps/ceiling and delegated persisted cache rows may prune locally; no root boundary; a node at a different evaluation stage computes the same root because `casper` is excluded. | Idempotent; root unaffected; keep lookback retention floor |
| B8c | `CasperService.pruneCheckpointsBelow` | `CasperService.java:1093-1098` (called from B7) | In-memory `checkpoints` map only; removes epochs `> 0 && < floorEpoch` | Node-local in-memory map; may prune locally, keeping enough justification lookback to serve consensus; exception: node-local only | Never touches persisted state or the root; never prunes the epoch-0 root |
| B9 | `NotificationStore.pruneNonces` / subscription delete | `NotificationStore.java:439-447,276` | Deletes nonces by wall time; subscription delete by user action | Node-local explicit exception (external notification state, excluded from root) | No consensus impact; reinitialize on import |
| B10 | Unwind/unconfirm rollback deletes | `DatabaseFullBlockStoreBase.java:395,547,2864,3036,3069`; `DatabaseFullBlockStore.java:2087,2139,3513,3835,3855,3937,3950,3963,5144,5145,5489-5520`; `OrderPostgreSQLFullBlockStore.java:250`; `AncestryCheckpointIndex.java:389-399`; `ReferenceVerdicts.java:1356-1362`; `BridgeLightClientCommitments.java:318-322`; `PosTransitionService.java:309,343-349,632,668,762,814`; `StakeService.java:1692-1719,4077-4100,4108-4175,4114,4165,6195-6207,7565,7706,8754` | Rollback/unconfirm of an unfinalized branch: deletes outputs/spend_index/vault/stake/pos_state rows at or above the branch being unwound; `StakeService.clearStakeConfirmationsForBeacon` (`StakeService.java:1692-1719`) deletes `stakeconf`/`stakeact` branch rows; `StakeService.clearBranchLedgersForBeacon` (`StakeService.java:4077-4100`) deletes `posslash`/`posexit` keys ending in `:<beaconHash>` for each unconfirmed beacon; and `StakeService.clearBranchEffectFactsForBeacon` (`:4108-4175`) clears that beacon's `brfact`/`refout`/`bridge_confirm`/`ancckpt`/`withdraw`/`slashout`/`slashprogress`/`posslash_ev` rows; all three are called at `PosTransitionService.java:343-349` | Explicit exception: branch rollback only. Finality rule must refuse to unwind at or below the finalized checkpoint; these three branch-rollback paths are the A.4 explicit non-time-based exceptions for full-state Include rows (`posslash`/`posexit`, `stakeconf`/`stakeact`, `refout`/`bridge_confirm`/`withdraw`/`slashout`/`slashprogress`/`posslash_ev`) plus windowed `brfact` and Derived `ancckpt`; no other non-time-based delete on those full-state Include rows is permitted | Transactional with the unconfirm batch; idempotent; never reaches below finalized `C` |
| B11 | `PostgreSQLFullBlockStore.DEDUPE_OUTPUTS_SQL` | `PostgreSQLFullBlockStore.java:486` | Dedupe duplicate output rows during save | Explicit exception: idempotent write cleanup, not history pruning | Must not delete a distinct outpoint; deterministic survivor selection; never below finalized checkpoint semantics affected |
| B12 | Kafka purge / retention | `helper/prod/kafka/prod-kafka.sh:627-648` (purge), `:95-97,519,528-532` (3-day default), `:553-560` (`cmd_check`); reset callers `prod-order.sh`/`prod-social.sh`/`prod.sh` | `kafka-topics --delete` + recreate on operator reset; runtime retention 259200000 ms | Operator reset is legacy/emergency explicit exception (R9). Runtime pruning must not rely on Kafka as archive; node floor/offset bootstrap at `prune/blocks` per R9 | Purge is fail-closed (broker/controller check in `cmd_check`); never run on a live node as routine pruning; record offsets/floor mapping in the operator evidence |
| B13 | `prod-order-reset.sh` / `prod.sh reset` destructive reset | `helper/prod/prod-order.sh`, `helper/prod/prod.sh` | Stops containers, drops DB, purges Kafka, recreates tokens with issuer keys | Explicit exception: legacy/emergency only; retire after A replacement runbooks pass | Requires explicit operator approval and go/no-go gates; not part of runtime history reduction |
| B14 | `CasperService.pruneJustificationStatesBelow` | `CasperService.java:5639-5665` (called at `:5404` from vote-fold finality state) | Deletes `casper` `jstate_<epoch>_<freeze>` rows below `pruneFloor = min(frozenEpoch, finalizedEpoch - JUSTIFICATION_INCLUSION_WINDOW_EPOCHS - 1)`; `finalizedEpoch` comes from `highestPersistedFinalizedEpoch` (node-local persisted rows) | **Node-local explicit exception**: `jstate_` is a best-effort derived cache (comment: walk still derives same state), excluded from the root; local floors are allowed but must retain justification lookback; no root boundary. | Delete by key prefix; idempotent; root unaffected; malformed keys left for reader ignore |
| B15 | `SlotService.pruneLeakKeys` | `SlotService.java:2436-2478` (called at `:2322`) | Deletes `leak` epoch rows below `chainFloor`; **explicitly skips** `delta_*` and retains `pending_<epoch>` plus its basis rows while pending; parses `owner_<boundaryHash>` by its **value epoch**; never deletes `leakburn_<blockHash>_<txHash>_<index>` rows (`SlotService.java:2465-2478`) | Split by key domain (Appendix A.4): epoch keys delete only below `E_chain(C) - W_epoch`; block-keyed `owner_<boundaryHash>` and `leakburn_<blockHash>_<txHash>_<index>` use the `blocks` header chainlength of the hash in the key and delete only below `C.cl - W_confirmed` (add the missing `leakburn_` deletion and stop using the `owner_` value epoch as its position). Explicit exceptions: never delete `delta_*` (still subtracted by every reachable anchor at/after its epoch), never delete `pending_*` or a basis snapshot for an epoch with a pending marker (the `pending_*` marker itself is Node-local, B21); missing header = keep/defer. Exception: none otherwise | Key-by-key check for pending marker; idempotent; delete only below the matching R15 boundary; retry converges; never prune inside the lookback/leak window |
| B16 | `brfact` R15 window cleanup (new path required, none in tree today) | Planned; `BranchFacts.SERVICE = "brfact"` (`BranchFacts.java:41`) | No current prune path; all `brfact` rows accumulate | Delete only rows whose key block header chainlength < `C.cl - W_confirmed`, using the same predicate as the A.4 root filter; only after a verified `fold_`/`floor_<C>` covers the deleted range, so readers cannot lose a needed terminator. Exception: none for pre-window rows | Delete by key prefix/range in bounded batches, idempotent; missing/unreadable block header keeps the row; root computation filters by window regardless of lag |
| B17 | `ancckpt` `floor_<C>` seed/clear (R17) | Planned `AncestryCheckpointIndex.loadFloor`; key `floor_<C>` (`AncestryCheckpointIndex.java:39`) | No current floor record; `fold_` rows are best-effort and cleared on unwind (`:389-399`) | Seed exactly one `floor_<C>` from the verified `snapfloor/floor` + imported A.9 lookback/windowed rows in the atomic core-store completion transaction (A.10 step 5, not the staging transaction; R17/R24/A.10); clear only by atomic replacement with a strictly higher verified floor (the old `floor_<old>` terminator removed in the same completion transaction) or by operator full-DB reset, never by a failed or discarded pre-`COMMITTED` import, time/cleanup or branch unwind; `floor_<C>` and `snapfloor/floor` must agree or defer/pruned. Exception: node-local/derived, not in root | Atomic with the completion transaction's floor write; deterministic from the snapshot body and windowed rows; missing/corrupt/mismatched terminator defers/prunes |
| B18 | `ValidatorDutyService` duty/guard lifecycle (`proposed_slot`, `attested`, `attestation_guard_*`, `bridge_sidecar_*`, snapshot-vote guard `snapshot_vote_<sha256(pubkey)>_<epoch>`) | `ValidatorDutyService.java:215-227,293-297,562,604-686,1217-1232`; R25/A.12 | Rows are overwritten per validator key as it signs; no routine history prune; snapshot-vote guard keyed by validator epoch is checked/written atomically before a snapshot signature (R25) | **Node-local explicit exception**: validator-local slashing protection, never in root, never carried in a snapshot; reset on import. A restored validator reconstructs its own guard from committed lookback or imports a per-validator out-of-band guard and refuses snapshot-vote signing at/below the imported floor or un-acknowledged epochs; a guard may be cleared only by an explicit local key-rotation/operator reset with fail-closed refusal to sign afterwards. | No FSS/root effect; operator guard import is local, logged and authenticated; fail closed if unreadable; snapshot-vote conflict refused/logged; no time/chain delete of active guard |
| B19 | `GhostService` `attestation_votes` LMD retraction (`deleteAttestationVote`) | `GhostService.java:258-303` (`deleteAttestationVote` at `:283`) | Deletes the validator's previous vote row on a new head (`processAttestation`), and updates in place on the same head | **Node-local explicit exception**: GHOST gossip vote view, never in root; reset on import; retention follows live gossip, no consensus bound | Idempotent; no FSS/root effect; a restart/reload derives the same local view |
| B20 | `SlashingService.recordVote` / `deleteAttestation` (`slash` service) | `SlashingService.java:47-48,259-290,305-358` | Persists every received gossip attestation under `slash/attv_<pubkey>_<slot>_<targetEpoch>_<targetCheckpoint>`; prunes entries whose target epoch is below the node-local chain-epoch cut `max(0, chainEpoch - PRUNE_LOOKBACK_EPOCHS)` (`PRUNE_LOOKBACK_EPOCHS = 20`, `:47,297,336-347`) and trims to `MAX_VOTE_HISTORY = 4096` (`:48,352-354`); no on-ancestry owner exists for the key | **Node-local explicit exception**: `slash` is a gossip-recorded equivocation vote cache (A.3), never in the root, not imported; its delete path is local-only and must not change the root. Applied slashes remain in Include `posslash`/`posslash_ev`/`slashout`/`slashprogress` and `stake_deposits`. | Per-validator history synchronized; delete is best-effort (failures logged at debug); reset/rebuild on import; no floor/root boundary; idempotent |
| B21 | `CasperService` `leak/pending_<epoch>` marker writes/deletes | `CasperService.java:3788,3859-3869,3882,3995,6935` | `pending_<epoch>` is written only when local finality/lookback cannot yet evaluate the leak (`:3859-3869`) and deleted when the epoch applies (`:3788,3882,3995,6935`); presence depends on the node's local deferral stage | **Node-local explicit exception**: `leak` `pending_*` is a local deferral marker (A.3), never in the root and not carried; reset on import. Include leak keys keep the R18/R15 bounds (B15). | Delete only after the epoch's deterministic leak result is durably applied; idempotent; local marker deletion cannot change the root; pending marker plus its local basis rows are retained until then |
| B22 | `BlockStoreService` `reject` / `consensusinvalid` durable verdict caches | `BlockStoreService.java:1185-1198,1206-1268,1341-1376` | `reject` keys exact wire bytes; `consensusinvalid` keys `<blockHash>\|<prevRewardHash>\|<chainlength>` (or DAG/height fallback) with `wire=<artifactKey>;reason=<reason>`; written on invalid admission, never deleted in the tree today | **Node-local explicit exception**: both caches are invalid-block verdicts (A.3), never in the root and not imported; an invalid block is never on any confirmed ancestry so no R18 owner exists. Deterministic revalidation rejects after any local reset. Optional local bounded retention/clear-on-import is allowed and logged. | Node-local max-size/age cap optional; clearing never changes the root; deterministic revalidation must remain the authority; idempotent writes |
| B23 | `blocks`/`txreward` R15/R20 window cleanup (new path required, none in tree today) | Planned; `DatabaseFullBlockStore.pruneBlockBytes` (B5), `PostgreSQLFullBlockStore`; `blocks`/`txreward` DDL; durable `snapfloor/hdranchain_<anchorChainlength>` record (A.10) | No current header/txreward window prune; `pruneBlockBytes` blanks bodies only for confirmed TRANSFER/BEACON; headers/`txreward` remain; no durable anchor record exists | Delete only `blocks` header rows and `txreward` rows with `chainlength < C.cl - W_confirmed` using the same R18/R21 + R20 predicate as the root filter, and only after (1) the A.9 `lookback:hdrchain` / verified fold covers the deleted range and (2) the durable `snapfloor/hdranchain_<max(0,C.cl-W_confirmed)-1>` `HeaderChainAnchor` record is committed in the core store. Write the anchor record in a durable core transaction **before** the delete transaction; never delete the anchor digest/record or anything above the boundary. Exception: none for pre-window rows | Batched/idempotent key-range deletes; missing/unreadable header keeps the row; root computation filters by window regardless of lag; missing/mismatched durable anchor refuses deletion and defers restoration (never recompute over deleted headers); must not delete headers needed by `floor_<C>`/selector/`hdrchain_anchor` verification or by a future anchor extension; delete order follows R7 floor rules; crash between root computation and anchor/floor write leaves headers plus recoverable anchor |
| B24 | `snapfloor` `floor`/`journal`/`membership`/`mtree_<module>`/`hdranchain_<anchorChainlength>` and cross-store import recovery (R24/A.10) | Planned `pos_state` service `snapfloor` (`floor`, `journal`, `membership`, `mtree_<module>`, `hdranchain_<anchorChainlength>`); planned Node-local tables `snapshot_staging` (staging rows) and `snapshot_apply_state` (applied markers); `SnapshotImportStore` capability | No current `snapfloor` service, staging tables or import journal; current reset scripts stop containers/drop DB (B13) | `floor` and its compact leaf-only `membership`/`mtree_<module>` index and durable `hdranchain_<n>` records are never cleared by time/cleanup; `floor`/`membership`/`mtree`/anchor records are written/replaced atomically with a strictly higher verified floor (or a verified local floor, `floorSource=0`, with `snapshotId=snapshotCommitment=ZERO_HASH` and zero chunk fields) or cleared only by an operator full-DB reset (a failed or discarded pre-`COMMITTED` import discards staging only and leaves the existing floor authoritative and never cleared; the old `floor_<old>` terminator is removed atomically when a strictly higher floor's completion transaction commits). `hdranchain_<n>` records are retained until operator reset and written before any B23 deletion they cover. `journal` drives the A.10 two-phase protocol: pre-`COMMITTED` crash discards staging (enumerated by `snapshot_staging.snapshot_id` whenever no `PREPARED`/`COMMITTED` journal exists, including when an older transient `ACTIVE` marker or a completed attempt's staging rows exist) and leaves live untouched; post-`COMMITTED` crash rolls forward idempotently to the atomic completion transaction, which writes `floor`/`membership`/`mtree`/`hdranchain`/`floor_<C>` and clears `journal` (or writes a transient `ACTIVE` marker that recovery clears before serving); `PREPARED`/`COMMITTED` journals refuse reads/duty; a local floor advance requires no `PREPARED`/`COMMITTED` journal and deletes a matching `ACTIVE` marker in the same core transaction, so no journal goes stale against a later floor. `snapshot_staging` rows for a snapshot are deleted after the completion transaction; orphan `snapshot_id` rows are deleted by recovery. `snapshot_apply_state` markers always equal the current floor identity (`snapshotId=ZERO_HASH` for `floorSource=0`) and are updated on every import or local floor advance; when no `PREPARED`/`COMMITTED` journal exists, marker mismatches are reconciled idempotently to the current floor (never a stale-marker fatal defer). Exception: none for live serving | All staging/swap/floor/membership/mtree/anchor/journal transitions transactional and idempotent; crash tests at every A.10 matrix point including import-then-local-floor-advance; no partial cross-store swap readable; `floor`/`floor_<C>` (`H\|` + `D\|` including `snapshotId`/`snapshotCommitment`) and `membership`/`mtree_<module>`/`hdranchain_<n>` mismatch defers/pruned; `snapfloor`, `snapshot_staging`, `snapshot_apply_state` Node-local, never in root/imported |
