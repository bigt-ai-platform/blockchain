# Bigt-ai: A Scalable Multi-Layer Blockchain

## How Bigt-ai Works

Bigt-ai combines two technologies:

- A **DAG (Directed Acyclic Graph)** that allows many transactions to be
  processed simultaneously for high speed.
- A **Proof-of-Stake (PoS) beacon chain** that periodically confirms those
  transactions and makes them permanent.

Think of the DAG as a highway that moves traffic quickly, while the beacon
chain acts as a traffic authority that periodically certifies everything is
correct.

Every 12 seconds, one validator is chosen to create a **beacon block**. This
beacon confirms all recent transaction activity and makes it irreversible.

### Post-quantum security and key transitions

Bigt-ai is post-quantum from genesis, and migration does not require a flag day.

- **ML-DSA-87 (FIPS 204) is mandatory** for every PQ-owned input and proposer
  signature. Signatures are ~4.6 KB and verify in ~1 ms.
- **SLH-DSA-SHA2-256s (FIPS 205) is an optional backstop.** It is verified
  whenever present but never required, and there is no activation height. A
  dual key is authentic only when both signatures verify, so breaking the
  lattice scheme alone is not enough.
- **Legacy EC keys stay valid.** Migration is a normal spend-and-send: the EC
  input is signed with ECDSA and the output is owned by a PQ key. There is no
  special transaction type and no chain-wide cutover.
- **Deterministic policy.** The signature requirement is code, not node-local
  configuration, so two nodes cannot disagree about whether SLH-DSA is
  required. Genesis and domain-permission roots are ML-DSA-only; validators
  load either a 64-hex ML-DSA seed or a 128-hex dual seed.

See [Post-Quantum Security](#post-quantum-security) below for the full design.

---

## Why Bigt-ai

| Problem                                                                         | How Bigt-ai Solves It                                                                                                                                                                       |
| ------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Slow transactions** — Ethereum Layer 1 does ~30 tx/s, Bitcoin ~7 tx/s         | DAG parallelism: thousands of transactions per second in parallel                                                                                                                             |
| **Single-leader risk** — if a designated leader fails, the chain stalls         | Transaction processing has no single-leader bottleneck because DAG blocks can be created in parallel by many nodes. Beacon blocks are proposed by one validator per slot to provide finality. |
| **Slow finality** — Ethereum takes ~6 minutes for irreversible settlement       | Casper FFG finality in ~3.2 minutes (2 epochs on the 8-slot mainnet); beacon blocks confirmed in ~24 seconds                                                                                  |
| **No horizontal scaling** — Most chains run on a single ledger                  | Many L1 application chains, each with its own validators and consensus                                                                                                                        |
| **Quantum vulnerability** — ECDSA signatures can be broken by quantum computers | Post-quantum ML-DSA-87 signatures, with an optional SLH-DSA backstop                                                                                                                          |

---

## Architecture

Bigt-ai runs two independent layers:

```
              Beacon Chain (Security)

Beacon 1 -------- Beacon 2 -------- Beacon 3
     |                |                 |
     | confirms       | confirms        | confirms
     v                v                 v

        Transaction DAG

      A
     / \
    B   C
     \ /
      D
     / \
    E   F
```

- The **DAG** handles transaction throughput. Because many blocks can be
  created at the same time, the network needs a way to decide which existing
  blocks a new block should connect to. Bigt-ai solves this with the
  stake-weighted GHOST rule: new blocks attach to the child block carrying
  the greatest accumulated stake weight, so the heaviest branch wins while
  alternative paths are still allowed to grow.

- The **beacon chain** provides finality. Every 12 seconds, a validator
  chosen by an unbiased random process produces a beacon block that confirms
  recent DAG activity. Bigt-ai uses the same finality mechanism as
  Ethereum (Casper FFG). Once more than two-thirds of the effective stake
  agrees, the confirmed blocks become permanent.

The two layers are complementary: the DAG provides speed and parallelism;
the beacon chain provides security and finality.

---

## DAG and Parallel Processing

### How the DAG works

In a traditional blockchain, blocks are created one after another in a single
line. This creates a bottleneck — everyone must wait for the next block.

Bigt-ai uses a DAG, where each block connects to two previous blocks
instead of one. This allows multiple blocks to be produced simultaneously:

```
    ┌───┐     ┌───┐     ┌───┐
    │ G │────►│ A │────►│ B │────► ...
    └───┘     └───┘     └───┘
       \         \
        \         └───┐     ┌───┐
         └───┐    │ C │────►│ D │
              │    └───┘     └───┘
              │
              └───┐    ┌───┐
                  │ E │────► ...
                  └───┘
```

Key benefits:

- **Multiple blocks in parallel** — no waiting for a single leader.
- **Missed proposer turns do not stop intake** — DAG blocks keep arriving even
  when a beacon slot is skipped.
- **Faster confirmations** — transactions are confirmed in seconds, not
  minutes.

### How tip selection works

When a new block is created, it needs to choose two existing blocks to
connect to. Fork choice is deterministic LMD-GHOST: the walk follows the
child with the greatest accumulated attestation weight (including weight in
its descendants), with a deterministic hash tie-break, and the second tip is
the best branch after excluding the first. Missed votes therefore do not
change the walk, and every node selects the same tips from the same view.

### Transaction validation

Every transaction is checked before entering the network:

1. **Format check** — no duplicate inputs, no negative values.
2. **Signature verification** — the sender's signature is verified
   immediately.
3. **Double-spend prevention** — the same funds cannot be spent twice in
   the pending queue.
4. **Fee check** — on fee-enabled chains, each transaction must include a
   minimum fee.

Invalid transactions are rejected at submission time, not when a block is
produced.

---

## Proof of Stake and Finality

### How validators are chosen

Every 12 seconds, one validator is selected to produce a beacon block. The
selection seed is derived from the last finalized checkpoint, so every node
derives the same proposer and no single participant can bias the choice.

Validators register by depositing at least **1,000,000 BIG** and compete for
one of **1,024 active seats** under the 100B-supply staking plan. Each
validator's effective weight and rewards are capped at **32,000,000 BIG**, so
one key cannot accumulate a blocking share; the full bond remains slashable.
Eligible validators are selected by stake rank with a 256-epoch seat lease,
5% incumbent hysteresis and bounded per-epoch churn rather than first-come
admission. Validators can be penalized if they misbehave (e.g., signing
conflicting blocks); correlated slashing spans the full withdrawal delay.
Attestation duties use a deterministic, epoch-seeded round-robin schedule
over the frozen seat set, so the active validators spread evenly across an
epoch's slots instead of overflowing the per-beacon attestation cap. Finality
and inactivity weights, reward splits, slashing correlation denominators and
fork choice all read that same frozen seat set rather than a node-local view.

### How finality works

At the end of each epoch (every 8 slots on mainnet, approximately 1.6 minutes),
the network evaluates which blocks have received enough validator support:

- A checkpoint becomes **justified** when more than two-thirds of the total
  effective stake attests to its source→target link.
- A checkpoint becomes **finalized** when a later justified checkpoint links
  back to it (Casper FFG's two-epoch rule); the source of a supermajority
  link is finalized, not the target immediately.
- Once finalized, a block can never be reverted (unless one-third of all
  staked validators conspire to do so).

### Fee pool and validator rewards

The system has **zero inflation** — no new tokens are minted as block
subsidies. The total supply of BIG is fixed at 100,000,000,000 and never
increases.

On fee-enabled chains, every transaction pays a fee. Fees accumulate
throughout each epoch and are distributed at the epoch boundary to the
validators that attested, pro rata to their effective (capped) stake.
Effective balance is capped at 32,000,000 BIG per validator, so staking more
than that does not increase weight or rewards. The entire reward pool comes
from network usage (on fee-enabled chains, the v1 base fee is 0.5 BIG) rather
than monetary expansion; BIG supply remains fixed at 100,000,000,000 and no
rule mints new supply after genesis. Slashed bonds and inactivity-leak
penalties are transferred to a deterministic protocol security reserve rather
than burned, so penalties do not change total outstanding supply either.

---

## Multi-Layer Architecture

### One Layer 0, many Layer 1 chains

There is **exactly one Layer 0 chain worldwide**. It is the settlement chain
where the native token (BIG) is created and all cross-chain value is anchored.
Custom tokens are issued on the L1 that hosts them (currently the order-match
chain); L0 itself carries BIG and wrapped/bridged value only.

There can be **many Layer 1 chains**, each running independently with its own
validators, database, and consensus:

```
                    Layer 0 (settlement)
                           │
           ┌───────────────┼───────────────┐
           │               │               │
      L1-order        L1-contract       L1-payment
    (order match)    (smart contract)  (transfers only)
           │               │               │
      L1-social        (more L1s...)
    (social payments)
```

Each L1 chain:

- Has its own validators and consensus.
- Receives BIG through the vault bridge from L0 (no native minting), except
  an explicit genesis carryover/CSV bootstrap.
- Is fully isolated — a failure on one L1 does not affect others.
- Uses its own `chainId` to prevent blocks from one chain being accepted by
  another.

### Horizontal scalability

Because each L1 chain is fully isolated and the chain ID is configurable,
you can run multiple instances of the same type:

```
CHAIN_ID=PAYMENT-US  →  payment chain for US region
CHAIN_ID=PAYMENT-EU  →  payment chain for EU region
```

Each instance targets throughput comparable to L0, so total capacity grows
with the number of L1 instances. Cross-chain value still requires an L0
anchor and finality, so the chains are not fully independent for settlement.

### Available chain types

| Chain             | Purpose                                     |
| ----------------- | ------------------------------------------- |
| L0 settlement     | BIG minting, settlement, global anchors |
| L1 order match    | Decentralized exchange matching             |
| L1 smart contract | General-purpose contract execution          |
| L1 social         | Social payments                             |
| L1 payment        | Transfer-only (minimal attack surface)      |

---

## Post-Quantum Security

Post-quantum-owned transaction inputs are signed with ML-DSA-87 (NIST-approved
final standard). Legacy EC inputs remain valid and can be migrated. ML-DSA-87 is the mandatory scheme. An
SLH-DSA-SHA2-256s signature is verified whenever a key or signature carries
one, but it is never required — there is no activation height (see
`docs/technical.md`):

| Algorithm                    | Standard | Security Level |
| ---------------------------- | -------- | -------------- |
| ML-DSA-87 (Dilithium)        | FIPS 204 | Category 5     |
| SLH-DSA-SHA2-256s (SPHINCS+) | FIPS 205 | Category 5     |

While only ML-DSA-87 is active, signatures rely on a single mathematically
independent assumption (lattices). After the optional dual-suite activation, an
attacker would need to break both lattice-based and hash-based cryptography to
forge a single transaction. The switch is one-way and additive — existing
ML-DSA-only funds remain valid.

A standard BIP39 seed phrase deterministically generates the key pair(s).
If an algorithm is ever broken, the system supports upgrading to a
replacement without changing the transaction format or invalidating existing
funds.

---

## Measured performance

These are the best measured results from `docs/performance.md`, not targets.
Single-node runs used PostgreSQL 16 and the local harness
(`helper/fulltest/benchmarklocal.sh` / `ConfirmedPaymentBenchmark`) and
confirmed every submitted transaction. Mesh runs used `MeshBench` over HTTP
and are bounded by mempool admission.

| Setup | Offered load | Submit rate | Confirmed rate |
| --- | --- | --- | --- |
| Single node, 8-core host | 200,000 tx, 1 s slots | 1,626 tx/s | 1,094.8 tx/s |
| **Single node, Aliyun `g8i.16xlarge` (64 vCPU)** | **200,000 tx, 1 s slots** | **13,880 tx/s** | **2,756.5 tx/s** |
| Single node, 8-core, tuned | 60,000–100,000 tx, 500 tx/block, 4 s slots | 1,511 tx/s | **726.8 tx/s sustained** (749.6 tx/s peak) |
| Multi-node mesh, 1/3/5 nodes | HTTP load through `MeshBench` | 400–650 tx/s offered | ~500 tx/s peak confirm slope |
| **100-node mesh, 8-core hosts** (estimate, scaled from the 1/3/5-node runs) | 500 tx/block, 4 s slots | ~1,500 tx/s offered | **~500 tx/s sustained** (~600 tx/s peak slope) |

What the numbers show:

- **Confirmation is bursty.** The first beacon after assembly can absorb the
  whole pending reference set in one connect; observed waves reached
  ~1,587 tx/s. Sustained throughput depends on keeping per-beacon connect
  volume small, which is why the tuned configuration uses ~500 tx/block.
- **More nodes add resilience, not slot throughput.** The 1-, 3- and 5-node
  mesh all confirmed at roughly the same ~500 tx/s; consensus does not get
  faster just by adding replicas.
- **100 nodes on 8-core hosts stay in that band (estimate).** Because confirm
  capacity is ~constant in node count, a 100-node mesh is expected to confirm
  at ~450–600 tx/s sustained (~600 tx/s peak slope), with the tuned 8-core
  single-node ceiling of ~727 tx/s as the upper bound when every node runs its
  own database. What grows with 100 nodes is relay cost, not CPU: a 500-tx
  block is ~3–4 MB with ML-DSA-87 signatures (~4.6 KB per transaction), so at
  4 s slots each node relays ~1 MB per link per second and aggregate cluster
  traffic scales with peer fan-out.
- **PostgreSQL was not the bottleneck** in these runs (peaked around 26 %
  CPU); host CPU and per-beacon connect cost were.
- Numbers are sensitive to host size, slot cadence, backlog depth and database
  state. Recreate the benchmark database between campaigns; a shared database
  with a large `outputs` table and lagging autovacuum can halve the result.

## Comparison

| Metric             | Bigt-ai          | Ethereum L1    | Visa        |
| ------------------ | ------------------ | -------------- | ----------- |
| Ledger             | DAG + beacon chain | Single chain   | Centralized |
| Consensus          | GHOST + Casper FFG | Gasper         | Authority   |
| Slot time          | 12s                | 12s            | —           |
| Finality           | ~3.2 min\*\*       | ~6.4 min       | Instant     |
| Peak submitted tx/s | 13,880 measured on 64 vCPU (~1,500 per 8-core node) | ~30 | 24,000 |
| Peak confirmed tx/s | 2,756.5 measured on 64 vCPU; ~727 stable on 8 cores; ~500 on a 100-node mesh of 8-core hosts (estimate) | ~15–30 | ~1,700 |
| Parallel execution | DAG-native         | Sequential EVM | Sharded DB  |

\*\*Casper FFG finality (2 epochs). Beacon block confirmation ~24s (2 slots).

### Key advantages

- **No single-leader bottleneck** — transaction blocks can be created by
  any node. Beacon block proposers provide finality without limiting
  throughput.
- **Horizontal scaling** — additional L1 chains increase capacity without
  protocol changes.
- **UTXO model** — transactions are inherently parallel because they
  reference distinct inputs.
- **Post-quantum security** — ML-DSA-87 signatures from launch, with an
  optional SLH-DSA dual suite.

---

## Conclusion

Bigt-ai combines a parallel DAG for high throughput with a Proof-of-Stake
beacon chain for deterministic finality. This architecture removes the
single-leader bottleneck found in traditional blockchains while preserving
strong security guarantees.

Layer 0 provides global settlement. Independent Layer 1 chains enable
horizontal scaling across specialized applications without cross-chain
coordination overhead.

Together, these design choices deliver high transaction throughput, rapid
confirmation, modular scalability, fixed token supply, and post-quantum
security within a unified architecture.

---
