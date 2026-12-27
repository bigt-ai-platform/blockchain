# Fee Market v1 — Phase 0 Baseline and Calibration

Date: 2026-12-26
Branch: `fee-market`
Schedule: `FeeSchedule.v1()` (`policyVersion=1`)

## Calibrated v1 numbers

| Parameter | Value | Unit |
|---|---:|---|
| `baseFee` | 500,000 | BIG smallest units (0.5 BIG) |
| `feeRatePerKb` | 10,000 | BIG smallest units per 1,000 billable weight |
| `includedWeight` | 13,000 | weight |
| sigop weight | 64 | weight per sigop |
| extra-output weight | 64 | weight per output beyond the first |
| persistent-byte multiplier | 2 | canonical bytes + persistent bytes |
| execution units | 0 | EVM disabled in v1 |
| `maxTxBytes` | 1,048,576 | 1 MiB |
| `maxTxPersistentBytes` | 262,144 | 256 KiB |
| `maxBlockBytes` | 20,971,520 | 20 MiB (existing consensus ceiling) |
| `maxBlockPersistentBytes` | 2,097,152 | 2 MiB |
| `maxBlockWeight` | 25,000,000 | weight |

## Measured Java probes

The canonical-byte measurement is produced by `TransactionFeePolicy` on the
same serialized transaction bytes used on the wire. The shared golden vector
set is `bigt-ai-core/src/test/java/fee-market-v1-vectors.json`
(`FeeVectorParityTest`).

| Transaction class | Canonical bytes | SigOps | Persistent bytes | Weight | Billable weight | Required fee (units) |
|---|---:|---:|---:|---:|---:|---:|
| Simple 1-in/1-out transfer (no sigop/data) | 38 | 0 | 0 | 38 | 0 | 500,000 |
| Same + 10 outputs | 100 | 0 | 0 | 100 | 576 | 505,760 |
| `UserSettingDataInfo` 100 B payload | 156 | 0 | 100 | 256 | 0 | 500,000 |
| `UserSettingDataInfo` 10,000 B payload | 10,056 | 0 | 10,000 | 20,056 | 7,056 | 570,560 |
| Simple ML-DSA-87 PQ payment (measured plan probe) | 12,025 | 1 | 0 | 12,089 | 0 | 500,000 |
| Dual-suite ML-DSA-87 + SLH-DSA payment (measured plan probe) | 71,682 | 1 | 0 | 71,746 | 58,746 | 1,087,460 |

The standard ML-DSA-87 payment stays inside the 13,000 included weight and pays
exactly 0.5 BIG. Dual-suite PQ and large persistent payloads pay above it.

## Resource-limit rationale

- Existing hard ceilings (`MAX_TX_BYTES`, `MAX_BLOCK_SIGOPS`,
  `MAX_EXECUTED_SIGOPS`, 20 MiB consensus block ceiling) remain in force.
- `maxTxPersistentBytes=256 KiB` caps one cheap stored payload per transaction.
- `maxBlockPersistentBytes=2 MiB` aligns with the production 2 MiB batch
  practice and bounds database/index growth per block.
- `maxBlockWeight=25,000,000` is below the sum of the worst-case existing
  caps, so weight is a real independent ceiling while leaving room for normal
  ~2 MiB batches.
- `maxTxBytes` and `maxBlockBytes` retain the existing 1 MiB / 20 MiB
  consensus values; a separate operator decision is still required before
  changing the 20 MiB block ceiling.

## Phase 0 exit

- Baseline fee curve frozen for v1: 0.5 BIG additive base, 10,000 units per
  1000 billable weight, 13,000 included weight.
- Two-number chain policy is committed when enabled in
  `NetworkParameters.consensusDigest()`.
- Network deployment remains an operator decision requiring fresh genesis or
  an explicitly approved coordinated upgrade.
