# Bigt-ai Blockchain Server

Bigt-ai is a distributed blockchain platform with a **Proof-of-Stake (PoS)**
architecture: stake-weighted GHOST fork choice with slot-based block proposals
and deterministic Casper FFG finality.

## Architecture

One Layer 0 (settlement) chain worldwide; many L1 application chains.

| Layer | Chains | Purpose |
|-------|--------|---------|
| **Layer 0** | `L0` | BIG mint, settlement, anchors |
| **L1** | `ordermatch`, `L1-contract`, `EVM`, `NFT`, `PAYMENT` | Application-specific |

Full design: [blockchain.md](blockchain.md)

## Technical Stack

- **Languages**: Java (main), C++ (secp256k1 native)
- **Build System**: Maven
- **Runtime**: Java 25
- **Database**: PostgreSQL 16
- **Messaging**: Kafka integration

## Modules

| Module | Port | Role |
|--------|------|------|
| `bigt-ai-core` | — | Data model, crypto |
| `bigt-ai-servercore` | — | Consensus engine, DB schema, services |
| `bigt-ai-bridge` | — | Cross-layer anchors + peg logic |
| `layer0-server` | 8081 | L0 full node |
| `l1-order-server` | 8083 | L1 base node + order-match |
| `l1-contract-server` | 8085 | L1 smart contracts (opt-in: build with `mvn -Pcontract ...`) |
| `l1-payment-server` | 8091 | L1 transfer-only chain |

`bigt-ai-evm` and `l1-contract-server` are excluded from the default Maven
reactor; enable them explicitly with the `contract` profile (`-Pcontract`).

## Quick Start

```bash
# Start PostgreSQL
docker compose -f helper/docker-compose-base.yml up -d

# Run all tests
bash helper/testall.sh

# Start individual nodes
mvn -pl layer0-server spring-boot:run
mvn -pl l1-payment-server spring-boot:run -DCHAIN_ID=PAYMENT-US
```

## Key Features

- **PoS consensus**: Stake-weighted GHOST fork choice + deterministic Casper FFG finality
- **Multi-layer**: Isolated L1 chains with bridge peg-in/peg-out
- **Configurable L1 chain ID**: Run many instances via `CHAIN_ID` env var
- **Post-quantum crypto**: ML-DSA-87 (FIPS 204) signatures, with an optional height-gated SLH-DSA-SHA2-256s backstop
- **Fee pool**: Per-chain fee accumulation distributed to validators at epoch boundaries
- **Attack resilience**: Mempool double-spend + signature verification at ingress

## Requirements

- Java 25 (Temurin)
- Maven 3.6+
- Docker (for PostgreSQL)
- PostgreSQL 16

## Repositories

- **Server** (this repo): All chain modules
- **Seeds**: [bigt-ai-platform/seeds](https://github.com/bigt-ai-platform/seeds)
