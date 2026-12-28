# Option B: consensus era rebase (deferred design)

**Status: deferred design only. Not part of the implementation target, not approved.**
Date: 2026-12-27.
Parent plan: `plan/consensus-state-snapshot-history-compaction.md` (R8).
Related: `plan/fresh-reset-l0-order.md`, `helper/prod/l0-reset.md`,
`helper/prod/reset-order.md`, `AGENTS.md`.

## Why this is separate

The review recommended dropping Option B from the snapshot/pruning plan until a
need beyond history size appears (review "Recommended order" item 6). The
revised parent plan accepts that recommendation: Option B is **deferred** and
the previous "A+B working target" is withdrawn. This document records the
design so Option A remains compatible with a possible future era transition,
and so no future implementer mistakes `prod.sh reset` or an operator CSV for
the era rule.

## Entry criteria before this design is reopened

1. Option A is shipped and proven on ORDER L1: finalized state snapshots, the
   committed root and quorum certificate, the mandatory pinned `TrustAnchor`
   (operator-trusted as finalized, `C == A` accepted, `C != A` refused for
   both `C < A` and `C > A`; a future `C > A` path requires its own approved,
   versioned `AnchorChain` protocol and is not promised here), coverage
   manifest, snapshot sync and the Docker drills in the parent plan §8.
2. A concrete need beyond history size is documented (for example a required
   chain-identity boundary, a governance-mandated era, or a bridge generation
   that cannot interoperate with the old era).
3. A separate design review approves the rule from genesis: repair,
   verification, abort paths, external migration and archive. There is no
   runtime toggle or activation height.
4. Explicit user/operator approval and a fresh-genesis decision per `AGENTS.md`
   (consensus changes are unconditional from genesis; all nodes run the same
   image; a mixed mesh forks).
5. All parent-plan §13.1 gate conditions hold, plus the additional items in
   §13.2 of the parent plan.

If any criterion is unmet, no Option B code is written.

## B.1 Transition rule

At a deterministic era boundary (an epoch/height or a quorum-certified
governance decision encoded in chain parameters, **never wall-clock time**):

1. The boundary checkpoint's state is finalized and its FSS/stateRoot is
   computed on that ancestry (the parent plan's primitive). The root/coverage
   manifest must be reproducible by at least two independent nodes.
2. Validators certify `stateRoot`, `checkpointHash`, previous-era hash, next
   era id and the carried-state manifest with a quorum certificate using the
   same strict supermajority threshold as ordinary epochs (`voted * 3 >
   total * 2`, `CasperService.isSupermajority`). A missing, conflicting or
   wrong root invalidates or aborts the transition.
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

- **Minimal carry:** UTXO + token/stablecoin current state + stake/validator
  and safety guard state + lookback/election/finality facts + bridge/vault
  state. This already removes manual issuer-key recreation and manual
  re-staking.
- **Full carry:** all selected module state from the parent plan Appendix A
  (orders, matching, predictions, contract/EVM, security, DID, social,
  payment).

Validator continuity is part of the transition: carried stake rows keep their
activation/slash/exit status, and the initial validator set is committed in
the new era genesis. If a fresh bootstrap set is deliberately chosen instead,
the rule must specify the deterministic re-stake list and quorum certificate;
it must not depend on an operator typing a new list.

## B.2 Era identity and domain separation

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

## B.3 Differences from the current operator reset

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

## B.4 External impact and abort conditions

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

## B.5 Gate checklist (future work only)

- [ ] Explicit user/operator approval and fresh-genesis decision, one
      coordinated image, no mixed old/new era nodes.
- [ ] The era transition references an independently anchored, finalized A
      snapshot/QC, not an operator artifact, CSV or issuer keys.
- [ ] Deterministic trigger boundary (slot/epoch boundary, era id, chain
      parameters), never wall-clock or operator timing.
- [ ] Chosen checkpoint finalized with full quorum; no pending unconfirmed
      blocks/transitions, slash/exit withdrawals, leak epochs, bridge
      locks/peg-ins/peg-outs, order/prediction transitions or contract
      operations cross the cut.
- [ ] Complete state manifest agreed from the parent plan Appendix A,
      including carried validator guards and bridge/`vault` state, and an
      explicit signed list of intentionally dropped state.
- [ ] Validator set, stake continuity and initial bootstrap specified (no
      manual re-staking required if state carries stake; carried
      slashed/exited status preserved).
- [ ] Era/domain separation specified and tested.
- [ ] External systems (L0 vault/anchor, wallets, indexers, contracts,
      archive) handled.
- [ ] Failure-abort rules specified: abort and keep the old era intact; never
      start a partial new era or delete old data before the new state is
      verified.
- [ ] Post-cut verification: new era tip finalizes, full-replay vs snapshot
      node state roots match, UTXO/token/module multisets match, bridge/wallet
      smoke tests pass, old era archive verified.
