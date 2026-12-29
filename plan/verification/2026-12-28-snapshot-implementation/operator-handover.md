# Operator handover: operational gates not run in this tree

This file lists the operational verification steps from
`plan/consensus-state-snapshot-history-compaction.md` that require a running
environment (drills, fresh-genesis mesh, production-like PostgreSQL/Kafka
dataset, image pinning) and therefore were **not** executed by agent work.
The code-bearing gates, unit/DB tests and layer dependency guard are recorded
in `README.md`.

Do not treat this file as evidence that the steps passed. Record the command
output, exit code, date and commit/image digest in this directory when an
operator runs them.

## 1. Full-test drills (Phase 3a/3c)

Run on a disposable cluster; these are destructive to that cluster only:

```bash
helper/fulltest/run-tests.sh
helper/fulltest/fault-drill-5.sh
helper/fulltest/seed-outage-drill.sh
helper/fulltest/leak-drill-5.sh
```

Capture for each drill: exit code, final snapshot, `p2p.prunedBelow` value,
persisted floor, and the node logs. Expected: all exit 0; `prunedBelow`
equals `BlockPruneService.prunedChainLength`; cleanup never removes Include
rows above the finalized checkpoint or outside the R15 windows; the floor is
monotonic across the drill.

## 2. Fresh-genesis two-node mesh (Phase 2/3b/3c)

1. Create a fresh genesis using the v6 slot codec parameters and the signed
   `ModuleSelectionManifest` with the genesis-pinned
   `moduleSetAuthorityPubkey`. A nonzero authority key is required for the
   epoch-boundary `SnapshotCommitmentService` producer/validator path; the
   all-zero default is the unconfigured pre-protocol mode that keeps
   `snapshotCommitment = ZERO_HASH`.
2. Start two nodes with the same image/commit and the same genesis bundle.
3. Let them pass an epoch boundary where `snapshotCommitment` is nonzero
   (this requires the configured-authority key above and retained state for
   the selected checkpoint; a genuine state deferral skips the proposal
   rather than emitting a wrong commitment).
4. Confirm: identical `snapshotCommitment`, state root and floor membership;
   the two stores compute the same root after different cleanup stages; a
   fresh node synced from a verified snapshot plus tail reaches the same
   state root and tip as full replay.

Expected evidence: `two-node-mesh.md` with the genesis hash, image digest,
commit, parameter digest, authority key fingerprint, epoch/boundary hashes
and the two nodes' root/floor/terminator values.

Serving credentials (new opt-in properties): a node that serves a locally
computed snapshot to other nodes needs operator-produced out-of-band
credentials, because the authority private key never belongs in node config:
`snapshot.serving.manifestPath` (signed canonical `ModuleSelectionManifest`)
and `snapshot.serving.qcPath` (canonical `SnapshotQC` over the computed
body/commitment/checkpoint), or explicit inline
`snapshot.serving.manifestBase64`/`snapshot.serving.qcBase64`. Missing,
corrupt or mismatched credentials fail closed and the source is not
registered/advertised; absent credentials preserve the previous opt-in source
without manifest/QC. The operator must also enable `snapshot.enabled=true`
and, for local floor computation, `snapshot.localFloorAdvanceEnabled=true`.

Optional QC trust-anchor pinning: set
`snapshot.serving.trustAnchorPath=/secure/trust-anchor.bin` (or explicit
inline `snapshot.serving.trustAnchorBase64`) to a canonical persisted
`TrustAnchorCodec.TrustAnchor` file. The file contains public data only (no
private keys). When configured, the anchor is decoded canonically and
validated per R3/R16 (1..1024 sorted raw validator pubkeys, activation indexes,
recomputed `validatorSetRoot`, and exact `C == A` binding of chain/era/
genesis/parameters/schema/rule/checkpoint hash/chainlength/slot/epoch/validator
root to the computed snapshot body); the QC is then verified against the
anchor's pinned validator set. A wrong/unsorted/non-canonical anchor, a
missing file, a commitment/checkpoint mismatch, or an explicit validator-set
override that disagrees with the anchor is refused fail-closed. When no trust
anchor property is configured, QC verification preserves the existing
computed-validator-set behaviour and the validation log/reason reports
`computed validator set`. Trust-anchor files are operator-pinned public anchor
bundles encoded with `TrustAnchorCodec.TrustAnchor.encode()`; they are never
derived from a snapshot or peer and are separate from the node's private keys.

### 2.1 Operator tool for signed manifest and snapshot QC

The operator tool is a non-production-invoked command
(`net.bigtai.server.service.SnapshotServingCredentialTool`); node startup
never calls it. Build it with the normal package step, then invoke via the
helper wrapper (which resolves the runtime classpath with Maven):

```bash
mvn -q -DskipTests package -am -pl bigt-ai-core,bigt-ai-servercore

# Signed ModuleSelectionManifest (module flags or --coverage <canonical A.13 bytes>)
helper/snapshot/snapshot-serving-credentials.sh manifest \
  --authority-key /secure/authority-mldsa87.key \
  --authority-pubkey /secure/authority-mldsa87.pub \
  --chain-id L0 --era-id 0 \
  --genesis-hash <64-hex> \
  --parameters-digest <64-hex> \
  --module-set-version 1 --module core=1 --module validator=1 \
  --out /out-of-band/manifest.bin

# Canonical snapshot QC over a computed snapshotCommitment
helper/snapshot/snapshot-serving-credentials.sh qc \
  --snapshot-commitment <64-hex> \
  --checkpoint-hash <64-hex> \
  --checkpoint-chainlength <n> \
  --checkpoint-epoch <n> \
  --validator /secure/validator-0.pub:1 \
  --validator /secure/validator-1.pub:1 \
  --validator /secure/validator-2.pub:1 \
  --validator /secure/validator-3.pub:1 \
  --vote /collected/vote-0.bin \
  --vote /collected/vote-1.bin \
  --vote /collected/vote-2.bin \
  --out /out-of-band/qc.bin
```

`--vote` takes canonical `SnapshotVote.encode()` files collected from
validators; `--signer-key /secure/validator-0.key` is an alternative that
signs a vote locally with an operator-held validator key (the derived pubkey
must be in `--validator`). A strict supermajority is required; unknown,
duplicate, invalid or minority signatures are refused. Private key files may
contain a raw 32-byte ML-DSA-87 FIPS seed, a raw 4896-byte expanded private
key, or ASCII hex; pubkey files contain a raw 2592-byte pubkey or its hex.
`--authority-key` is read only from that explicit argument, is never logged or
persisted, and is zeroed after use; `--authority-pubkey` optionally proves the
private key matches the genesis-pinned authority before signing. Both commands
refuse missing/invalid inputs and write canonical output atomically
(same-directory temp file plus atomic rename).

Node properties for the produced artifacts:

```properties
snapshot.enabled=true
snapshot.localFloorAdvanceEnabled=true
snapshot.serving.manifestPath=/out-of-band/manifest.bin
snapshot.serving.qcPath=/out-of-band/qc.bin
# Optional: pin QC verification to the persisted public trust anchor
snapshot.serving.trustAnchorPath=/secure/trust-anchor.bin
```

Explicit-wiring alternatives are `snapshot.serving.manifestBase64`,
`snapshot.serving.qcBase64` and `snapshot.serving.trustAnchorBase64`. Do not
put any private key in node configuration.
The node-local persisted root cache (`settings` row `snaprootcache`) restores
only after snapshot runtime initialization and is invalidated on
unconfirm/reorg; it is bounded by the in-code defaults and excludes nothing
from consensus state.

## 3. Production-like benchmarks (Phase 0.5/3b/3c)

On a restored production-scale dataset (disposable cluster):

- Phase 0.5 baseline: `baseline.sql`, `baseline-kafka.txt`,
  `baseline-timing.txt`, `snapshot-size.md` as named in the plan.
- Phase 3b: `FloorMembershipImage` scale test at 10k/100k/1M leaves; startup
  and proof-page benchmarks; prune throughput and body-blanking percentages.
- Phase 3c: snapshot artifact bytes vs baseline full-history DB bytes
  (25% target), wire bytes vs artifact (1.5x target), snapshot sync time vs
  full replay (25% target), 14-day DB growth reduction (50% target).

Expected: record all measured values with date, commit and dataset size. Do
not substitute unit-test timings for these measurements.

## 4. L0 release boundary (R12)

No production deployment or L0 mesh change is performed by agent work. The
operator must choose and record one of:

- **Option A (pre-v6 pinned L0):** pin L0 production to a pre-v6 image and
  core artifact (built before the v6 codec/parameter change, not rebuilt
  from this tree). Record the L0 image digest, commit, parameter digest and
  core artifact version; verify no v5/v6 mixed mesh exists.
- **Option B (coordinated fresh-genesis cut):** obtain explicit approval,
  build a fresh genesis with the new parameters, and roll one node at a time
  with a database backup and a divergence stop rule.

Also record the `moduleSetAuthorityPubkey` fingerprint (the private key is
held out of band and never shipped in node config) and the signed
`ModuleSelectionManifest` digest.

Expected evidence: `l0-release-pin.md` containing the chosen option, L0
image digest/commit, L0 parameter digest, `moduleSetAuthorityPubkey`
fingerprint, manifest digest and operator approval reference.

## 5. Archive and pruned-history RPC checks (Phase 0.5/3a)

- Generate the archive preflight report on a disposable archive node and
  confirm the downgrade policy matches `ConsensusHistoryPreflightPolicy`.
- Confirm pruned-history reads return deterministic errors (not silent
  empty results) once the R20 window cleanup is enabled.

Record exact commands and outputs in this directory.
