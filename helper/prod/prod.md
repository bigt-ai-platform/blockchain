Copyright 2018 Inasset GmbH.

# Layer0 Production Deployment (Proof-of-Stake)

## Architecture

```
PostgreSQL ← layer0-server (API / P2P sync / PoS beacon duties) ← requester (peer node)
```

One process per node: `layer0-server` handles API requests, block sync, the
proof-of-stake slot ticker, beacon proposals/attestations, reward distribution
and epoch finality. Consensus is **proof-of-stake** — there is no proof-of-work
mining.

## Consensus: Proof-of-Stake

- Time is divided into **slots** (default 12 s, `POS_SLOT_INTERVAL_MS`) and
  **epochs** (default 8 slots ≈ 1.6 min, `POS_SLOTS_PER_EPOCH`).
- At each slot, `SlotService.selectProposer(slot)` deterministically picks a
  validator from the **active** stake set:
  `randaoMix ^ slot  mod  |active validators|`.
- Only the node whose configured `POS_VALIDATOR_KEY` pubkey matches the selected
  proposer creates the `BLOCKTYPE_BEACON` block; the other nodes attest it. This
  keeps the beacon/reward chain single-headed even with many validators.
- A beacon block carries a `RewardInfo` (chainlength, prevRewardHash and the
  referenced DAG blocks). Confirming it on the reward chain confirms the
  referenced DAG UTXOs.
- At epoch boundaries: Casper `finalizeCheckpoint`, epoch-reward distribution
  from the per-chain fee pool, and stake withdrawals (`processWithdrawal`).
- **Finality frozen at `headVoteWeight` = 1/3 with `getOptimisticFinality`
  `supermajority=false`** means a validator stopped attesting while blocks kept
  being produced (chainlength advances, `justifiedEpoch` does not). Check its
  log for `ValidatorDutyService`:
  - `Refusing to sign: legacy duty history requires explicit migration` — the
    node has the pre-per-validator `duty/attested` row but no
    `duty/attestation_guard_<pubkey>` record. A node whose database was restored
    from a peer is exactly that shape (the peer's legacy row, not its own guard).
    Migration now fails closed: set `pos.duty.migrateLegacy=true` **and**
    `pos.duty.migrateLegacyFloorEpoch=<last-unknown-epoch>`; signing resumes only
    for a candidate target epoch strictly above that operator-supplied floor and
    the seeded epoch is logged at WARN for audit. Confirm recovery with `POST /getOptimisticFinality`
    (`headVoteWeight` back to `totalStake`, justified/finalized epochs advancing).
  - `Refusing conflicting attestation` — real slashing protection; do not delete
    the guard records, investigate the chain the key already signed for.
- Restoring a node's database from a peer keeps the chain consistent but resets
  that node's own duty history. After such a restore, choose a floor epoch above
  any epoch that key may already have signed, enable the migration, and expect
  one migration WARN per validator key.
- **Fresh-chain bootstrap:** a genesis seed can reach its first assigned
  wall-clock slot after the confirmed chain already has history. With no
  per-key guard row and no chain-visible vote, the guard fails closed like any
  other key that has had a signing window. For a **brand-new chain only**,
  start the genesis seeds with `pos.duty.migrateLegacy=true` and
  `pos.duty.migrateLegacyFloorEpoch=0` until each seed has logged its first
  migration WARN and holds a guard row, then remove both properties. Never
  leave floor 0 configured on an established chain: a restored node could then
  authorize a vote for an epoch it already signed.
- **One L0 node forked (spread > 8, different head hash) and cannot recover.**
  A node that missed blocks usually reorgs back on its own; when it loops on
  `BlockStoreService: Beacon isDirectlyMissing (… MissingPredecessor…)` without
  ever fetching the missing parent, its branch is unreachable. Rebuild just that
  node from a healthy peer (proven 2026-10-27/28 on `eu1` and `ordereu1`):
  ```bash
  # 1. dump a healthy peer (eu2 here) and copy it to the forked host
  ssh root@s2001.bigt.ai "docker exec l0eu-pg pg_dump -U root -Fc layer0" > /tmp/layer0.dump
  scp /tmp/layer0.dump root@s1001.bigt.ai:/tmp/
  # 2. stop the node, replace ONLY its database
  ssh root@s1001.bigt.ai 'docker stop l0-server
    docker exec l0eu-pg psql -U root -d postgres -c "DROP DATABASE IF EXISTS layer0 WITH (FORCE)"
    docker exec l0eu-pg psql -U root -d postgres -c "CREATE DATABASE layer0"
    docker cp /tmp/layer0.dump l0eu-pg:/tmp/r.dump
    docker exec l0eu-pg pg_restore -U root -d layer0 --no-owner --no-privileges /tmp/r.dump'
  # 3. bring it back with its validator key and confirm convergence
  IMAGE_TAG=<tag> ./prod.sh up-one <idx>
  ```
  Never touch a peer's database or the Kafka topics, and never resync two nodes
  at once — the chain needs a quorum. `prod-order.sh resync <node>` does the
  equivalent rebuild for an ORDER node (drop + initsync from peers).
- A node that comes back after a host outage may be missing the blocks produced
  while it was away; if it forks instead of catching up, check
  `docker logs <container> | grep "does not serve our genesis"`. That warning
  means the sync worker considers every peer to be on another chain; since
  0.6.96 the identity is the genesis in the node's own store, so a same-chain
  peer is never rejected on that basis.

## Node topology (many nodes)

Each validator node is one independent triple: **1 PostgreSQL + 1 layer0-server
+ 1 stake generator**, each with its own ports and its own database. Nodes stay in
sync through three channels:

| Channel | Config | Purpose |
|---------|--------|---------|
| Kafka streams | `server.runKafkaStream=true` + `kafka.bootstrapServers` | **primary** transport for blocks/transactions/attestations |
| DAG sync | `server.requester` + seed DNS (`dnsSeeds` in params) | pull blocks from a peer / the network (fallback) |
| P2P gossip | `peer.udpPort`, `peer.tcpPort`, `gossip.port` | block/broadcast gossip (fallback) |
| PoS attestation mesh | `pos.gossipPeers` (`host:port,host:port,…`) | broadcast attestations, slashing proofs, beacon hashes between validators |

Every node sees the same validator set because `stakeDeposit`/`activateValidator`
write STAKE blocks into the shared DAG.

### Seed DNS contract

DNS is only a **bootstrap** for the seed set; nodes then learn the rest from the
seeds (requester lists / p2p peers). `PeerManager` now bootstraps from
`NetworkParameters.getDnsSeeds()` when the operator has not set `peer.dnsSeeds`,
so `POST /getPeers` (and `GET /discover`) populate without extra config.

`DnsDiscoveryResolver` accepts, in `peer.dnsSeeds` / params `dnsSeeds`:

| Form | Meaning |
|------|---------|
| `enrtree://<pubkey>@<domain>` | signed enrtree (needs a real Ed25519 pubkey + records; the shipped all-zero key does not verify) |
| `srv://_bigtangle-l0._tcp.<domain>` | SRV records → `host:port` (recommended, no signing) |
| `txt://_bigtangle-l0.<domain>` | TXT records, one `host[:port]` per value (default port 80) |
| `host:port` | A-record(s) of `host`, using `port` |

Publish per chain, e.g. in the `bigtangle.org` zone:

```
_bigtangle-l0._tcp    SRV 0 0 8082 eu1.bigtangle.org.
_bigtangle-l0._tcp    SRV 0 0 8082 eu2.bigtangle.org.
_bigtangle-l0._tcp    SRV 0 0 8083 eu3.bigtangle.org.
_bigtangle-l1._tcp    SRV 0 0 8086 ordereu1.bigtangle.org.
```

Note the raw `serverSeeds()` IPs (`92.5.34.128`, …) are plain-HTTP and mostly
stale; prefer SRV/TXT pointing at the TLS hosts. The enrtree path additionally
uses a non-standard hex signature and the domains `seeds.bigtangle.org` /
`testseeds.bigtangle.org` currently have no TXT records, so it resolves to
nothing — publishing SRV/TXT is the working path.

Requester probes (`getChainNumber`) on the sync path now feed `PeerManager`'s
`PeerScore` (chain length, latency, success), so UDP-discovered peers are ranked
by chain quality instead of age alone. The authoritative source choice is still
`SyncBlockService.syncChain` (LMD-GHOST fork-choice weight of the peer's head,
tie-break chain length, shared by L0 and all L1 servers).

## Kafka transport (all chains)

We use Kafka in production: the 3-broker KRaft mirror
(`kafkaeu1/kafkaeu2/kafkahk1.bigtangle.org:9092`, managed by
`helper/prod/kafka/prod-kafka.sh`) carries every chain's blocks, transactions
and attestations. P2P gossip and the peer requester stay as sync/fallback only.

- Topics are derived per chain as `bigtangle-{blocks,transactions,attestations}-<chainId>`
  (`KafkaConfiguration.chainTopic`), e.g. `…-L0`, `…-ordermatch`, `…-SOCIAL`.
  Brokers run with auto-create OFF, so a chain without its topic set is fully
  isolated — provision with `KAFKA_CHAINS="L0,ordermatch,SOCIAL" prod-kafka.sh topics`.
- Every node MUST have a distinct `kafka.consumerIdSuffix` (`CONSUMERIDSUFFIX`):
  a shared suffix puts nodes in ONE consumer group, partitions go to a single
  member, and the starved peers diverge permanently. `prod.sh`/`prod-order.sh`
  derive it from the advertised hostname and refuse duplicates.
- Chain topics keep data for 3 days (`retention.ms=259200000`): a DB-only reset
  lets recent pre-reset blocks replay. Always reset via `prod.sh reset` /
  `prod-order.sh reset`, which purge that chain's topics (`prod-kafka.sh purge`
  with `KAFKA_CHAINS=<chain>`) — the purge is fail-closed. See `l0-reset.md` §1.

## Single-Instance Guarantee via DB Lock

Each critical service acquires a row-level lock in the `lockobject` table before
doing work. This prevents duplicate processing even if multiple JVM processes
share the same database.

| Service | Lock ID |
|---------|---------|
| `SyncBlockService` | `net.bigtai.server.service.SyncBlockService` |
| `BlockStoreService` | `net.bigtai.store.BlockStoreService` |
| `AVGPriceService` | `net.bigtai.layer1.service.AVGPriceService` |

The protocol: `selectLockobject(LOCKID)` → if free, `insertLockobject` and
proceed; if stale (locktime expired), delete and re-acquire; if active, skip;
release with `deleteLockobject` after the work. You can safely run several JVMs
against one DB, but it is still recommended to run exactly one `layer0-server`
per database to avoid resource contention.

## Prerequisites

- Java 25, Maven 3.6+
- PostgreSQL 16
- Docker (optional, for containerized deployment)
- One PQ validator key per validator (see §3)

## 1. Database Setup

One database **per node**:

```sql
CREATE DATABASE layer0;
CREATE USER root WITH PASSWORD 'test1234';
GRANT ALL PRIVILEGES ON DATABASE layer0 TO root;
```

Or via Docker:

```bash
docker run -d --name l0-pg --network host \
  -e POSTGRES_USER=root -e POSTGRES_PASSWORD=test1234 -e POSTGRES_DB=layer0 \
  -e PGPORT=5432 -v /data/l0-pg:/var/lib/postgresql/data \
  postgres:16 -c port=5432 -c listen_addresses=localhost
```

## 2. Build

```bash
mvn package -DskipTests
```

Produces (version 0.6.0):
- `layer0-server/target/layer0-server-0.6.0-exec.jar`

(Or build the Docker images with `helper/deploy.sh`.)

## 3. Generate validator keys

Each validator needs a PQ seed (ML-DSA-87). The seed is the private key
(`POS_VALIDATOR_KEY`); its pubkey (`VALIDATOR_PUBKEY`) is registered on-chain.

- ML-DSA-only seed: **32 bytes = 64 hex chars**.
- Dual seed (ML-DSA + SLH-DSA, for the post-activation phase): **64 bytes = 128 hex chars**.

```
POS_VALIDATOR_KEY=<64 or 128 hex>
VALIDATOR_PUBKEY=<hex of the prefixed key bundle>
API_KEY=<openssl rand -hex 32>
```

Keep `POS_VALIDATOR_KEY` and `API_KEY` secret — put them in a gitignored
`validator.env`:

```bash
POS_VALIDATOR_KEY=...
VALIDATOR_PUBKEY=...
API_KEY=...
```

`POS_VALIDATOR_KEY` is passed to the process as the `POS_VALIDATOR_KEY`
environment variable (NOT a CLI arg, so it never appears in `ps` output);
`API_KEY` is passed as `SERVER_APIKEY`. When `server.apiKey` is set the
sensitive PoS endpoints (`stakeDeposit`, `activateValidator`,
`processWithdrawal`, `setValidatorKey`) require the key in the `X-Api-Key`
header, and the server logs a security warning on Mainnet when it is unset.

Concrete generation procedure + the production key inventory: §11.

## 4. Start the first node

### layer0-server (API + P2P sync + PoS beacon duties) — creates the schema on first start

```bash
DB_PASSWORD=<PROD_DB_PASSWORD> POS_VALIDATOR_KEY=<POS_VALIDATOR_KEY_0> \
CONSUMERIDSUFFIX=node-0 SERVER_APIKEY=<API_KEY> \
java -Xmx5028m --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
  -jar layer0-server/target/layer0-server-0.6.0-exec.jar \
  --server.port=8081 --server.net=Mainnet --server.chain=L0 \
  --db.hostname=localhost --db.port=5432 --db.dbName=layer0 \
  --db.username=root \
  --server.createtable=true \
  --service.schedule.chainlength=true --service.schedule.blockbatch=true \
  --service.schedule.microbatch=true --service.schedule.initsync=true \
  --server.runKafkaStream=true \
  --kafka.bootstrapServers=kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092 \
  --pos.dutyEnabled=true \
  --peer.udpPort=30307 --peer.tcpPort=30308 --gossip.port=9095
# Secrets (DB_PASSWORD, POS_VALIDATOR_KEY, SERVER_APIKEY) travel as env vars,
# never CLI args — CLI args are visible in `ps`. CONSUMERIDSUFFIX must be
# unique per node (see "Kafka transport" below).
```

(`--server.chain=L0` runs the shared Layer-0 chain; leave it unset for the
network default. `--server.net=Mainnet` selects the mainnet `NetworkParameters`,
whose genesis is fixed at chain launch. The server must have
`POS_VALIDATOR_KEY` set so `stakeDeposit` can sign, and `--pos.dutyEnabled=true`
so it proposes/attests — validator duties run on the `layer0-server` itself
in PoS mode.)

## 5. Fund, stake and activate validators

For **every** validator `i` (funding/activation can target any reachable node;
the STAKE blocks propagate through the DAG). Validators are funded in the
genesis distribution (`GENESIS_CSV` — the `/fundAddresses` faucet was removed
from the server, so there is no other funding path). The `stakeDeposit` call
must be submitted to validator `i`'s **own** node, because it signs with that
node's configured `--pos.validatorKey` and the request `pubkey` must match:

```bash
# 1) Fund the validator's address — bake it into the genesis CSV
#    (see GENESIS_CSV above; e.g. value 1000000000000 for <VALIDATOR_PUBKEY_i>)

# 2) Stake (amount must be >= 32,000,000,000 satoshis = 32,000 BIG). No
#    private key is sent over HTTP: the STAKE block is signed with the server's
#    configured POS_VALIDATOR_KEY, which must match <VALIDATOR_PUBKEY_i>. The
#    endpoint requires the X-Api-Key header when server.apiKey is set
#    (Mainnet: always).
curl -X POST http://127.0.0.1:8081/stakeDeposit -H 'Content-Type: application/json' \
  -H 'X-Api-Key: <API_KEY>' \
  -d '{"pubkey":"<VALIDATOR_PUBKEY_i>","amount":"32000000000"}'

# 3) Activate (join the proposer set at the given epoch)
curl -X POST http://127.0.0.1:8081/activateValidator -H 'Content-Type: application/json' \
  -H 'X-Api-Key: <API_KEY>' \
  -d '{"pubkey":"<VALIDATOR_PUBKEY_i>","epoch":0}'
```

After activation the node proposes when selected (`getValidators` shows the
active set). Other PoS endpoints: `processWithdrawal`, `submitSlashingProof`,
`getBaseFee`, `setValidatorKey`, `getValidatorKey`.

### 5.1 User onboarding helper (`add-validator.sh`)

`helper/prod/add-validator.sh` packages the identity → fund → stake/activate
flow for L0 and the live L1 chains (`l1`/`social`, `order`/`ordermatch`).
Prediction markets run on the ORDER chain and have no chain of their own. It
does **not** deploy a node: start your own node with the
generated key first, then register through that node's loopback API (the STAKE
tx must be signed by the validator's own key).

```bash
# L0 example. Use --chain social|order for an L1.
helper/prod/add-validator.sh keygen --chain l0 --name alice
#  -> ~/.bigtai/validators/alice/validator.env (mode 600; never printed)

# Start your L0 node with that key (prod.sh / helper/prod/validators) and
# let it sync. Then fund the validator address and register it:
helper/prod/add-validator.sh fund --chain l0 \
  --validator ~/.bigtai/validators/alice/validator.env --wallet <wallet.json>
helper/prod/add-validator.sh register --chain l0 \
  --validator ~/.bigtai/validators/alice/validator.env \
  --url http://127.0.0.1:8082 --api-key-file <file>

# Read-only verification from any public node:
helper/prod/add-validator.sh status --chain l0 \
  --validator ~/.bigtai/validators/alice/validator.env
```

- `keygen` uses `ValidatorKeyTool` from the newest local numeric
  `layer0-server` image (override with `TOOL_IMAGE`/`IMAGE_TAG`).
- `fund` sends a plain L0 transfer for L0. For L1 it performs the L0→L1 vault
  peg-in to the validator pubkey (`prod-social-fund.sh` backend), then waits
  for the target-chain balance. Default amount is 33,000 BIG; override with
  `--amount-big`/`--amount-sat`.
- `register` verifies the node's configured key matches the requested pubkey,
  checks the funded balance, calls `stakeDeposit` + `activateValidator` with
  `X-Api-Key`, and waits for the validator to appear active in
  `getValidators`. Add `--dry-run` to inspect the plan without sending a tx.
- Minimum stake is 32,000 BIG = 32,000,000,000 sat. The private key never
  leaves the env file and is never sent over HTTP.

## 6. Add more nodes (N validators)

Repeat §4 for nodes 1..N-1 with, per node:

- its own database (different `db.dbName` or PostgreSQL instance),
- unique ports (`server.port`, `peer.udpPort`, `peer.tcpPort`, `gossip.port`),
- its own `--pos.validatorKey`,
- `--server.requester` pointed at node 0 (or a seed node),
- `--pos.gossipPeers="<node0 host:port>,<node1 host:port>,…"` on every node so
  attestations/slashing proofs reach the validator set.

Example for node 1 (ports derive from node 0: server 8081+1, peer/gossip
30307/30308/9095 + 2·1, etc. — see `helper/prod/validators/`):

```bash
POS_VALIDATOR_KEY=<POS_VALIDATOR_KEY_1> java ... -jar layer0-server-0.6.0-exec.jar \
  --server.port=8082 ... --db.dbName=layer0_1 \
  --server.requester=http://<node0>:8081 --server.createtable=true \
  --pos.dutyEnabled=true --server.apiKey=<API_KEY> \
  --peer.udpPort=30309 --peer.tcpPort=30310 --gossip.port=9097 \
  --pos.gossipPeers="<node0 host>:8081,<node1 host>:8082"
```

The network converges: every node syncs the same DAG, sees the same activated
validator set, and only the slot-selected proposer mints each beacon block.

## 7. Docker deployment

Build images (`helper/deploy.sh`) then, per node, run a postgres + server
container. The `layer0-server` image runs `java -jar app.jar`, so pass the same
CLI flags as §4 (override the entrypoint to run `java`). Use `--network host`
so the DB on `localhost` stays reachable and the node's ports bind directly on
the host — postgres runs the same way (a loopback `-p` publish gets a
docker-proxy that busy-loops on the host; `-c port=… -c listen_addresses=localhost`
keeps it loopback-only, `PGPORT=…` keeps bare `docker exec … psql` working, and
the `-c` flags go *after* the image since docker's own `-c` is cpu-shares).
Example for node 0:

```bash
docker run -d --name l0-pg --network host \
  -e POSTGRES_USER=root -e POSTGRES_PASSWORD=<PROD_DB_PASSWORD> -e POSTGRES_DB=layer0 \
  -e PGPORT=5432 -v /data/l0-pg:/var/lib/postgresql/data \
  postgres:16 -c port=5432 -c listen_addresses=localhost

docker run -d --name l0-server --network host \
  -e POS_VALIDATOR_KEY=<POS_VALIDATOR_KEY_0> \
  -e SERVER_APIKEY=<API_KEY> \
  -e DB_PASSWORD=<PROD_DB_PASSWORD> \
  -e CONSUMERIDSUFFIX=node-0 \
  -e HEALTHCHECK_PORT=8081 \
  --entrypoint java ghcr.io/bigt-ai-platform/layer0-server \
  -Xmx5028m --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
  --add-exports java.base/java.lang=ALL-UNNAMED -jar /app/app.jar \
  --server.port=8081 --server.net=Mainnet --server.chain=L0 \
  --db.hostname=localhost --db.port=5432 --db.dbName=layer0 \
  --db.username=root \
  --server.createtable=true \
  --service.schedule.chainlength=true --service.schedule.blockbatch=true \
  --service.schedule.microbatch=true --service.schedule.initsync=true \
  --server.runKafkaStream=true \
  --kafka.bootstrapServers=kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092 \
  --pos.dutyEnabled=true \
  --peer.udpPort=30307 --peer.tcpPort=30308 --gossip.port=9095
```

(Prefer `helper/prod/prod.sh up` over hand-rolled `docker run`: it pins
`IMAGE_TAG`, enforces the credential/TLS/quorum/genesis launch gates, wires
per-node consumer suffixes and Caddy HTTPS, and verifies `/readiness` +
`getChainNumber` before declaring success.)

Repeat for the remaining nodes with unique ports/DBs and `--pos.gossipPeers`.
The per-validator `helper/prod/validators/` scripts automate exactly this
(container names `node-<i>-server`, `--network host`, env-var secrets).

The image entrypoint is `java ... -jar app.jar`, so configuration can also be
passed as environment variables via Spring relaxed binding (e.g. `SERVER_PORT`,
`SERVER_REQUESTER`, `DB_DBNAME`, `SERVICE_SCHEDULE_CHAINLENGTH`). Secrets
(`POS_VALIDATOR_KEY`, `SERVER_APIKEY`, `DB_PASSWORD`) must be env vars — never
CLI flags. The CLI flags above mirror §4 and are the recommended form for
non-secret settings.

### 7.1 Local read-only observer (alongside prod.sh)

`helper/prod/prod-observer.sh` runs a persistent L0 observer on the current
machine and syncs the production chain from its public HTTPS API. It is not a
mesh member: no validator key, no PoS duties, no Kafka consumer/producer, no
P2P seeds or advertised peer identity, and the API binds loopback only. It
keeps its own PostgreSQL (database `layer0_observer`, container
`l0-observer-pg`, host port 5442) and stages the source node's genesis CSV so
the local chain derives the same genesis hash.

```bash
helper/prod/prod-observer.sh up       # expect ~5 min cold sync, waits by default
helper/prod/prod-observer.sh status   # local chain vs prod source
helper/prod/prod-observer.sh logs 200
helper/prod/prod-observer.sh down     # keeps DB + genesis for a fast restart
helper/prod/prod-observer.sh reset --yes   # wipe local DB and cold-sync again
```

Defaults: API `127.0.0.1:18082`, source = first two L0 advertised hosts from
`prod.sh nodes` (`eu1`/`eu2`; a distant/rate-limited third site is opt-in via
`OBSERVER_SOURCE`), image tag inherited from the source container, data under
`~/.local/share/bigtangle/l0-observer`. The first `up` generates
`~/.local/share/bigtangle/l0-observer/api.key` (mode 600); send it as
`X-Api-Key` for state-changing endpoints (read endpoints need nothing).
Override ports, DB, image, source or wait budgets with the `OBSERVER_*` env
vars documented at the top of the script. `IMAGE_TAG` can be pinned explicitly;
otherwise the script reads the tag the source prod container currently runs.
The source container's `GENESIS_VALIDATORS` is inherited automatically (it is
part of the genesis hash); set `OBSERVER_GENESIS_VALIDATORS` only to match a
source whose list cannot be inspected — a mismatch with an inspected source is
rejected. The source's mounted genesis CSV is verified by sha256; if that file
was refreshed ahead of a chain re-cut and no longer matches the running chain,
pass the CSV that produced the live genesis with `OBSERVER_GENESIS_CSV=...`
and `OBSERVER_ALLOW_GENESIS_MISMATCH=1`.

## 8. Config reference

| Property (CLI `--key=value`) | Description | Example |
|----------|-------------|---------|
| `server.port` | HTTP listen port | `8081` |
| `server.net` | `Mainnet` / `Test` (selects NetworkParameters) | `Mainnet` |
| `server.chain` | Chain id; `L0` for the shared Layer-0 chain | `L0` |
| `server.requester` | Peer node URL for DAG sync (operator override, used alone) | `https://peer.bigtangle.org:8088` |
| `server.seeds.urls` | bigt-ai-seeds registry URLs for discovery when `server.requester` is blank | `NetworkParameters.registrySeeds()` (3 hosts :8089) |
| `server.seeds.register` / `.interval` / `.servertype` | self-register this node (heartbeat seconds / label) | `true` / `60` / `bigt-ai` |
| `server.createtable` | Auto-create schema (`true` server only, first start) | `false` |
| `server.apiKey` | API key guarding the sensitive PoS endpoints (`stakeDeposit`/`activateValidator`/`processWithdrawal`/`setValidatorKey`); send via `X-Api-Key` header. **Required on Mainnet** (env: `SERVER_APIKEY`) | `<openssl rand -hex 32>` |
| `server.corsAllowedOrigins` | Comma-separated CORS origin allow-list (default: CORS disabled) | `https://app.bigtangle.org` |
| `HEALTHCHECK_PORT` (env) | Port the container healthcheck probes (must match `server.port`) | `8081` |
| `db.hostname` / `db.port` / `db.dbName` / `db.username` / `db.password`  | PostgreSQL connection | `localhost / 5432 / layer0 / root / … / postgresql` |
| `service.schedule.chainlength` / `service.schedule.syncrate` | Chain-length update scheduler + sync rate | `true / 50000` |
| `service.schedule.blockbatch` / `service.schedule.blockbatchrate` | Batch block service + rate | `true / 50000` |
| `service.schedule.syncrate` | Block sync rate | `50000` |
| `service.schedule.initsync` | Sync on startup | `true` |
| `service.schedule.microbatch` | Micro-batch service | `true` |
| `server.runKafkaStream` | Kafka stream processing — the **primary** block/tx/attestation transport in production (`true`); P2P gossip is sync/fallback only | `true` |
| `POS_VALIDATOR_KEY` (env) | Validator private seed (64 or 128 hex). Env var only — never a CLI arg | `…` |
| `pos.dutyEnabled` | This process proposes/attests (validator duties run on `layer0-server`) | `true` |
| `pos.slotIntervalMs` | Slot duration | `12000` |
| `pos.gossipPeers` | Comma-separated `host:port` attestation mesh | `10.0.0.1:8081,10.0.0.2:8081` |
| `peer.udpPort` / `peer.tcpPort` / `gossip.port` | P2P gossip ports (unique per node) | `30307 / 30308 / 9095` |
| `SSL` / `KEYSTORE` / `KEYSTOREPW` / `KEYSTORETYPE` | TLS (PKCS12; use a deployment-specific keystore generated with `helper/prod/generate_keystore.sh`) | `true / /app/ca.pkcs12 / <generated pw> / PKCS12` |

## 9. Verify

```bash
# Server is up (returns chain height)
curl -X POST http://localhost:8081/getChainNumber -H 'Content-Type: application/json' -d '{}'

# Active validator set
curl -X POST http://localhost:8081/getValidators -H 'Content-Type: application/json' -d '{}'

# PoS beacon progression
docker logs -f l0-server
```

## Security notes

- `POS_VALIDATOR_KEY` is a private seed, `server.apiKey` guards the PoS
  endpoints, and `db.password` is the database credential. Keep all three in a
  gitignored `validator.env`, never log them, and never commit them. Pass them
  as env vars (`POS_VALIDATOR_KEY`, `SERVER_APIKEY`, `DB_PASSWORD`), never as
  CLI args — CLI args are visible in `ps`/`docker inspect`.
- There is no coin-minting endpoint: the `/fundAddresses` faucet was removed
  from the server. All funds originate in the genesis distribution — audit
  `GENESIS_CSV` instead of looking for a faucet flag.
- `stakeDeposit` signs with the node's configured `POS_VALIDATOR_KEY` (it
  rejects a `privateKey` in the request), and `stakeDeposit` /
  `activateValidator` / `processWithdrawal` / `setValidatorKey` require the
  `X-Api-Key` header when `server.apiKey` is set — set it on Mainnet. In
  addition enable TLS (`SSL=true` + a deployment-specific `KEYSTORE`, see
  `helper/prod/generate_keystore.sh`) so the API key never travels in
  cleartext.
- On Mainnet the server logs startup warnings when the API key, TLS, or a
  non-default DB password is missing — and `prod.sh`/`prod-order.sh` enforce
  each as a launch blocker (refusing the deploy unless the corresponding
  `ALLOW_*` opt-out is explicitly set).
- Use one DB per node and one `layer0-server` per DB.
- Genesis and the domain-permission root are fixed at chain launch (defined in
  the `NetworkParameters` for `server.net`).

## Notes

- The seed discovery service lives in a separate repo:
  [bigt-ai-platform/seeds](https://github.com/bigt-ai-platform/seeds).
- A single-validator testnet bootstrap is scripted in
  `helper/prod/validators/` (`generate_keys.sh`, `node-<i>/setup.sh` phases
  server → stake → verify: PostgreSQL + genesis funding → `stakeDeposit` →
  `activateValidator`).

## 10. Live production inventory (deployed 2026-09-04)

### Hosts

| Host | Public IP | Roles |
|------|-----------|-------|
| `s1001.bigt.ai` | `85.214.37.95` | Kafka broker+controller 1, `l1-social-server` 1, dedicated `social-pg` |
| `s2001.bigt.ai` | `85.215.91.140` | Kafka broker+controller 2, `l1-social-server` 2, shared `l0-pg` |
| `hk1002.bigt.ai` | `43.128.57.115` | Kafka broker+controller 3, `aifeeds-asia` |
| `hk1004.bigt.ai` | `43.135.48.72` | `l1-social-server` 3 (attest-only validator `social-5`), own `social-pg`, MinIO pool node (Tencent Lighthouse 2C4G) |

SSH as `root`, except the Tencent Lighthouse boxes (hk1004), which refuse root
logins: `ubuntu` + passwordless sudo (`prod-social.sh` maps it via
`SSH_USER_MAP`, default `hk1004.bigt.ai=ubuntu`). The scripts default to
`-i ${HOME}/.ssh/oraclevpc.key`; to use
another key, override per call:

```bash
export SSH_OPTS="-o BatchMode=yes -o ConnectTimeout=10 -i ~/.ssh/other_key"
```

### DNS (Cloudflare `bigtangle.org`, DNS-only, TTL 300)

| Name | Target |
|------|--------|
| `kafkaeu1.bigtangle.org` | `85.214.37.95` (s1001) |
| `kafkaeu2.bigtangle.org` | `85.215.91.140` (s2001) |
| `kafkahk1.bigtangle.org` | `43.128.57.115` (hk1002) |
| `socialeu1.bigtangle.org` | `85.214.37.95` (s1001) |
| `socialeu2.bigtangle.org` | `85.215.91.140` (s2001) |
| `socialhk1.bigtangle.org` | `43.135.48.72` (hk1004) |
| `eu1.bigtangle.org` | `85.214.37.95` (s1001) |
| `eu2.bigtangle.org` | `85.215.91.140` (s2001) |
| `eu3.bigtangle.org` | `85.215.91.140` (s2001) |

Created with the `bigtangle.org` zone (`~/.cloudflared/token.sh` holds a
separate `bigt.ai` zone id — use zone `d0ca017dc1d5c4c9d895eba583842936`
for these names). Kafka/TCP must stay DNS-only (`proxied: false`).

### Kafka mirror cluster (`helper/prod/kafka/prod-kafka.sh`)

3-broker KRaft: `s1001`, `s2001` and `hk1002` are all combined
broker+controllers (3-voter quorum since 2026-10-28; `hk1002` was added
2026-09-25 as a broker-only mirror):

- Image `confluentinc/cp-kafka:7.7.1`, container `bt-kafka`,
  `--network host`, data dir `/data/kafka` on each host.
- The data dir **must** be owned by `1000:1000` (`cp-kafka` runs as
  `appuser`; otherwise the container crash-loops on the
  `/var/lib/kafka/data is writable` preflight). `cmd_up` now chowns it.
- Controller quorum `1@kafkaeu1…:9093,2@kafkaeu2…:9093,3@kafkahk1.bigtangle.org:9093`
  (indices `KAFKA_CONTROLLER_IDS=0,1,2`), so any ONE broker can be lost. TCP 9093
  must stay open between all three hosts. This Kafka build's
  `kafka-metadata-quorum` has no `add-controller`; the 2→3 change was an
  offline coordinated restart: stop all brokers, move
  `/data/kafka/__cluster_metadata-0/quorum-state` aside on every host (a node
  refuses to start when it disagrees with the configured voters), then start
  all three at once with `KAFKA_CONTROLLER_IDS=0,1,2 ALLOW_QUORUM_CHANGE=1
  prod-kafka.sh restart <i>` in parallel. Data and consumer offsets are kept.
  Rollback: same steps, restoring `quorum-state.bak-2voters-*` and `=0,1`.
  `prod-kafka.sh` takes the controller set from the **running** cluster
  (`KAFKA_CONTROLLER_QUORUM_VOTERS`) before `up`/`add`/`restart`, and records
  it in `helper/prod/kafka/.controllers`, so a broker-only mirror is never
  promoted to a voter by an ordinary restart — `down` removes the containers,
  and the recorded set is what restores them.
  Set `KAFKA_CONTROLLER_IDS` only to *change* the set — that is refused unless
  `ALLOW_QUORUM_CHANGE=1`, because rewriting `quorum.voters` needs one
  coordinated restart of every broker; the check compares node ids **and**
  advertised addresses, so renaming a controller also needs the flag.
- Chain topics `bigtangle-{blocks,transactions,attestations}-<chainId>`
  (`L0`, `ordermatch`, `SOCIAL`, …): 1 partition, RF=3 (mirrored on all three
  brokers), `min.insync.replicas=1`, `max.message.bytes=33554432`, 3-day
  retention (`retention.ms=259200000`, `KAFKA_RETENTION_MS`). Provision with
  `KAFKA_CHAINS="L0,ordermatch,SOCIAL" prod-kafka.sh topics` (auto-create is
  OFF — a chain without its topic set is isolated and gets no block flow).
- Internal topics RF=2, `TRANSACTION_STATE_LOG_MIN_ISR=1`.
- Client bootstrap:
  `kafkaeu1.bigtangle.org:9092,kafkaeu2.bigtangle.org:9092,kafkahk1.bigtangle.org:9092`.
- `CLUSTER_ID` is generated once and kept in
  `helper/prod/kafka/.cluster_id` (local-only, never commit — every broker
  must share it); when absent, `add`/`up` read it back from a running broker.
- The controller set is recorded the same way, in
  `helper/prod/kafka/.controllers` (0-based CSV, local-only). When there is no
  running broker *and* no record — a cluster that predates the probe — `up`
  refuses to start instead of promoting every host, and the set is stated once
  explicitly (`KAFKA_CONTROLLER_IDS=0,1`) and recorded from then on.
- Adding a broker: open TCP 9092 there, create its DNS A record, then
  `prod-kafka.sh add <idx>` (controller set auto-probed, so a broker-only
  mirror stays broker-only). RF growth goes through a
  single `kafka-reassign-partitions` plan — `kafka-topics --alter
  --replication-factor` is unsupported in this build.
- `prod-kafka.sh check` is the read-only reset preflight: besides finding a
  broker that answers `kafka-topics --list`, it requires an elected controller
  leader (`kafka-metadata-quorum ... describe --status`) and a majority of the
  listed voters reachable on their advertised `:9093` controller listener.
  A surviving broker can list topics from cached metadata while two of three
  controllers are down, but deleting/recreating the topics needs the
  controller majority.

```bash
helper/prod/kafka/prod-kafka.sh up          # rolling restart + create topics (RF=3)
helper/prod/kafka/prod-kafka.sh add 2       # add broker 3 on a live cluster
helper/prod/kafka/prod-kafka.sh check       # read-only broker + controller-majority preflight
helper/prod/kafka/prod-kafka.sh status      # broker state + URP per host
helper/prod/kafka/prod-kafka.sh bootstrap   # print client bootstrap string
```

Retired during this migration (data volumes kept for rollback):
- s1001 legacy single-node `kafka` (`apache/kafka:3.9.0`, RF=1 topics such
  as `bigt-ai`/`market-*`/`agent-*`); volume `kafka_kafka-data` (~102M)
  still on s1001 — remove with `docker volume rm kafka_kafka-data` only
  when sure.
- s2001 single-node `bt-kafka` advertising `10.8.0.1` (RF=1
  `bigtangle-blocks/transactions/attestations` without `-L0` suffix).

### Social servers (`helper/prod/prod-social.sh`)

`l1-social-server` with an explicit versioned tag (`IMAGE_TAG=<version>`,
e.g. `0.6.126`; never deploy `latest`),
one `--network host` container per host on `:8091` (`Mainnet`,
`--server.requester=http://127.0.0.1:8081`,
`--kafka.bootstrapServers=kafkaeu1,kafkaeu2,kafkahk1:9092`):

| Host | Public API | Postgres | Database |
|------|------------|----------|----------|
| s1001 | `http://socialeu1.bigtangle.org:8091/` | dedicated `social-pg` (`postgres:16`, `127.0.0.1:5432`, vol `/data/social-pg`) | `social` |
| s2001 | `http://socialeu2.bigtangle.org:8091/` | shared `l0-pg` (`postgres:16`, `127.0.0.1:5432`) | `social` (alongside `layer0`) |

- s1001 has 8 app-specific postgres containers and none on
  `localhost:5432`, hence the dedicated `social-pg`. The script pins the
  container per host through the default `PG_CONTAINER_MAP` (s1001 and
  hk1001: `social-pg`, s2001: `l0-pg`); auto-detect would pick the wrong DB on
  shared hosts. Override `PG_CONTAINERS` only with a list matching the full
  `SOCIAL_HOSTS` (three entries by default).
- `SOCIAL_ADVERTISED="socialeu1.bigtangle.org,socialeu2.bigtangle.org"`
  (positional, parallel to `SOCIAL_HOSTS`) names each instance.
- s2001's docker needed a GHCR login first
  (`docker login ghcr.io -u j0904 --password-stdin` with a token carrying
  `read:packages`).

```bash
IMAGE_TAG=<version> helper/prod/prod-social.sh up  # pull the pinned tag, ensure DB, start, verify API
helper/prod/prod-social.sh status  # container + API health per host/domain
helper/prod/prod-social.sh logs 50 # tail logs on every host
```

Verify: `curl http://socialeu1.bigtangle.org:8091/` and `socialeu2` → `200`.

#### Third node on hk1004 (2026-10-21)

`socialhk1.bigtangle.org` → hk1004 (`43.135.48.72`) runs node index 2 of the
script defaults (`SOCIAL_HOSTS=s1001,s2001,hk1004`), image 0.6.81:

- **Validator key `social-5`** from `~/keys/validators` (`createkeypass.sh
  --chains social --count 6`), address `1F2Xy1coziPaVUvB2fwyZhzxNUatBFXpuM`.
  The chain runs `--pos.singleProposer=true` (lowest snapshot pubkey proposes
  every slot), so a new validator key MUST sort above the current proposer's
  pubkey (`…0a2072e7…`) or it silently takes over block production — the
  first roll (`…0a203fc6…`) was discarded for that reason. hk1004 runs
  `proposeEnabled=false` (attest-only).
- Requester `https://socialeu1.bigtangle.org` (default: nodes 0/1 point at
  each other, further nodes at node 0 — the original pair never syncs from a
  fresh node).
- Own `social-pg` (created by the script's `PG_AUTOCREATE` path, same layout
  as s1001), `-Xmx1500m` via `SOCIAL_XMX_MAP` (3 GB RAM shared with MinIO).
- `--service.schedule.chainlength=true` is now set on every node (it drives
  sync/attest, not just the bridge PegInWatcher); without it the non-bridge
  hk1004 node never left genesis.
- Peer firewall: s1001/s2001 admit `43.135.48.72` on 9094/tcp + 30303/udp
  (`prod-social.sh firewall`; ACCEPTs are now inserted above the DROP so a
  re-run can add peers).
- GHCR login on hk1004 (root docker) reuses the prod `j0904` pull credential.
- Initial sync from genesis is CPU-bound PQ beacon verification: ~11 min per
  1000 chainlength on 2 vCPU (~30 h for ~170k).
- DNS: `socialhk1` A record created via the Cloudflare API
  (`~/.cloudflared/token.sh` token; note its `CF_ZONE_ID` is the **bigt.ai**
  zone — look up `bigtangle.org` by name: `GET /zones?name=bigtangle.org`).
  Caddy holds a Let's Encrypt cert.
- Tencent Lighthouse firewall (`lhins-0jxvm165`, ap-hongkong; `tccli` with the
  `~/.tccli` profile, `pip install tccli` into `/tmp/tccli-venv` per
  pm/check/newserver/tc.sh) now allows 443/tcp from anywhere and 9094/tcp +
  30303/udp from s1001/s2001 only. Any further Lighthouse box needs the same
  rules — host iptables alone is not enough there.
- Still open: fund + stake
  `social-5` (`BENEFICIARY_PUBKEY=<social-5 pubkey> prod-social-fund.sh pegin`,
  then `prod-social-fund.sh stakenode https://socialhk1.bigtangle.org <pubkey> <sat>`)
  once the node is synced.

#### pos_state indexes + image upgrade (2026-09-15)

`l1-social-server` 0.6.6 read `pos_state` with `service = $1 AND key LIKE $2` —
with no usable index that is a full seq scan of the table per consensus poll
(~1.3 s over 137 k rows / 1.1 GB on s1001, measured), which pinned `social-pg`
at ~100 % CPU and ~55 × 10⁹ cumulative `blks_read`. `c39c5f505` already
contains the fix (sargable `left(key, 32) LIKE` predicate + `CREATE INDEX IF
NOT EXISTS` for `pos_state_service_keyhead_idx` and `pos_state_md5key_idx`).

Applied on 2026-09-15 (both prod `social` databases, online `CONCURRENTLY`,
valid on s1001 + s2001):

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS pos_state_service_keyhead_idx
    ON pos_state (service, (left(key, 32)) text_pattern_ops);
CREATE INDEX CONCURRENTLY IF NOT EXISTS pos_state_md5key_idx ON pos_state (md5(key));
```

Then rolled both nodes to **`l1-social-server:0.6.9`** (contains `c39c5f505`;
built via `tag.sh` 0.6.8/0.6.9 and deployed per node with the exact
`prod-social.sh` run layout: `--entrypoint java`, java-opts + `-jar` as
separate argv, app args split individually — the image entrypoint is a
`sh -c` wrapper that will otherwise swallow the args). Both nodes healthy and
finalizing; after the roll `pos_state` seq_scan froze (~1,398,925) and
`social-pg` dropped from ~112 % to < 1 % CPU.

Notes:

- The plain `key LIKE` query of the old image cannot use the keyhead index —
  the CPU win lands only once the image is past `c39c5f505` (now done). The
  upgrade was schema-wise a no-op (`IF NOT EXISTS` found the hand-applied
  indexes).
- Keys reach 5.2 KB (TOAST), above the btree row-size limit — never index
  `key` itself; the head/md5 functional indexes are the supported shape and
  must stay in sync with `POS_STATE_KEY_HEAD_LEN` in
  `bigt-ai-servercore` `DatabaseFullBlockStore`.

#### image upgrade to 0.6.20 (2026-09-22)

`0.6.20` images were built from `main` at `v0.6.20` and pushed for every
server module (`layer0-server`, `l1-order-server`, `l1-social-server`, …).
They contain all post-incident fixes through `b4aca9b60` (Hazelcast loopback
bind + prod firewall rule), including the reorg-winner retry/quarantine
repairs (`0e038c9f5`, `8986cc763`, `3762e03b6`) and the lagging-proposer
deferral (`0a9f13b6b`).

- `prod.sh` needs no change: it auto-detects the latest numeric GH tag, so
  the next `up` pulls `layer0-server:0.6.20`.
- `prod-order.sh` / `prod-social.sh` defaults were re-pinned from
  `0.6.6` / `0.6.3` to `0.6.20` (a bare `up` with the old pins would have
  redeployed stale code).

Rollout — rolling, one node at a time, no downtime. Deploy and upgrade are
separated: `up-one` (and therefore `upgrade.sh`) reuses the live
container's validator key, API key and bridge keys for anything left
unset, so an upgrade needs **no secrets** on the workstation — only SSH,
the topology env and the tag. Explicit exports always win (use them to
rotate or reconfigure); fresh `up` deploys stay fully explicit (see
`resync-order-node.md` §2 for that env):

```bash
helper/prod/upgrade.sh --dry-run   # show plan: chains, tags, node order
helper/prod/upgrade.sh --yes       # l0 → order → social, then status + agreement
```

`upgrade.sh` drives each chain's `up-one` (pull the pinned image, restart
only that container, verify its API, prove it runs the pinned image, wait
until it catches back up) and finishes with `status` plus a finalized-root
agreement check. A bare per-chain `up` is the fallback: it is also rolling
now (pull on all hosts first, restart one host at a time proposer-last,
per-host API gate, abort with survivors untouched — see `UPGRADE_ORDER`),
but unlike `upgrade.sh` it needs the full secrets env and has no
catch-up/finalized-agreement gates. Prefer `upgrade.sh` (subset via
`upgrade.sh order`, per-chain pins via `L0_TAG`/`ORDER_TAG`/`SOCIAL_TAG`).

`up` only recreates containers — databases and Kafka offsets are kept, so
this is a rolling image upgrade, not a reset. Verify afterwards with each
script's `status` plus chain/finality agreement across nodes before
considering the upgrade done.

#### SlotData cold-sync fix in 0.6.85 (2026-10-24)

0.6.84 shipped `Layer0Params.compactSlotDataHeight() = 0`, so
`ServiceBaseCheck` required `SlotData2` for every L0 height. Historical L0
blocks carry the original JSON `SlotData`, which broke two paths:

- eu1 rejected block `395da0af…` (height 160343) after its rolling restart and
  looped on `Reorg reconnect failed`.
- A fresh `layer0` database could not cold-sync: it failed at height ~8293 with
  `beacon ... must carry SlotData2`.

0.6.85 adds `NetworkParameters.legacySlotDataAcceptedBelowHeight()`:
validation accepts either encoding below the compatibility floor
(`max(compactSlotDataHeight, 180000)`; L0 explicitly 180000), while the writer
still emits `SlotData2` from the configured compact height. SOCIAL's 205000
activation keeps its own higher floor. A cleared eu1 database now replays the
historical JSON beacons and advances past both former failure heights.

`upgrade.sh` also has a pre-roll finalized-root compatibility gate. Before a
chain is touched, every node must already agree on one finalized root. After
each node restarts and catches up, its finalized root must still match that
pre-roll root; a mismatch aborts before the next node is restarted.

#### image upgrade to 0.6.84 (2026-10-24)

`0.6.84` images were built from `main` at `3f744e215` and pushed for all
nine server modules (`layer0-server`, `l1-order-server`, `l1-social-server`,
`l1-prediction-server`, and the five other L1 modules). `upgrade.sh` rolled
L0, order, and SOCIAL one node at a time to `0.6.84`; all nodes passed
readiness, HTTPS, catch-up, and finalized-root agreement.

- `prod-social.sh` is re-pinned to `0.6.84` so a later bare `up` cannot
  downgrade the three SOCIAL nodes to `0.6.83`.
- `upgrade.sh` now honors `SSH_USER_MAP` (default
  `hk1004.bigt.ai=ubuntu`) and prefixes non-root remote commands with
  `sudo -n`, matching `prod-social.sh`; without it, the rolling pre-read and
  agreement gates could not reach hk1004 as root.
- The prediction chain was not part of that rollout. It was merged into the
  order chain, its deploy script is retired, and its two legacy containers were
  removed on 2026-11-17 (see "Legacy prediction deployment retired" below).

#### Three-site chain topology (2026-10-24)

`helper/prod/topology.env` is required by `prod.sh`, `prod-order.sh`,
`prod-social.sh`, and `upgrade.sh`. It defines one node per chain on s1001,
one on s2001, and one on the chain-specific HK host:

| Chain | s1001 | s2001 | HK |
|---|---|---|---|
| L0 | eu1 | eu2 | hk1003 (`hk1.bigtangle.org`) |
| ORDER | ordereu1 | ordereu2 | hk1004 (`orderhk1.bigtangle.org`) |
| SOCIAL | socialeu1 | socialeu2 | hk1004 (`socialhk1.bigtangle.org`) |

Prediction markets run on the ORDER chain; the former `l1-prediction-server`
module was merged into `l1-order-server`.

#### Legacy prediction deployment retired (2026-11-17)

The pre-merge `l1-prediction-server:0.6.112` containers on s1001 and s2001
(chain `prediction`, API `:8089`, public `predicteu1/2.bigtangle.org`) were
removed. The chain had been pinned at cl 113000 / fin 112992 and was no longer
producing blocks (the proposer skipped every slot on an unconfirmed child of the
confirmed tip).

- Containers `l1-prediction-server` removed on both hosts.
- Caddy sites `predicteu1.bigtangle.org.caddy` / `predicteu2.bigtangle.org.caddy`
  removed and Caddy reloaded; the names no longer answer.
- Databases dropped after a logical backup on each host:
  `/root/prediction-retire-20261117/prediction.dump` (~819 MB,
  `pg_dump -Fc`).
- Port 8089 is free on both hosts; no prediction containers remain there.
- Follow-up: remove the `predicteu1` / `predicteu2` DNS A records (DNS is not
  managed by this repo), and prune the old GHCR `l1-prediction-server` tags.

#### hk1002 prediction node retired (2026-11-23)

The 2026-11-17 sweep only covered s1001/s2001. A third validator,
`l1-prediction-server:0.6.112` (`CONSUMERIDSUFFIX=predicthk1`, public
`predicthk1.bigtangle.org` → `43.128.57.115`), kept running on hk1002 and
looped on `internal_error` TLS failures against the retired
`predicteu1.bigtangle.org` checkpoint plus refused gossip to
`85.215.91.140:9298`. hk1002 only appears as the third Kafka broker and has no
prediction entry in `topology.env`, which is why the sweep missed it.

- Database `prediction` (1069 MB, 128 256 blocks) dumped to
  `/root/prediction-retire-20261123/prediction.dump` (`pg_dump -Fc`, verified
  with `pg_restore -l`, 178 TOC entries; sha256
  `912653683e59010fd718554b772b7ad812000d40358fc213b50e9215d6a9f609`).
- Containers `l1-prediction-server` and `prediction-pg` removed,
  `/data/prediction-pg` deleted; port 8089 is free.
- Caddy site `predicthk1.bigtangle.org.caddy` removed and Caddy reloaded; the
  name no longer has a certificate (TLS handshake fails).
- Validator keystore `/data/l1-prediction-server-keystore.{json,pass}` deleted
  on operator instruction.
- All 16 `l1-prediction-server` image tags pruned from hk1002 (~9 GB freed).
- Follow-up: remove the `predicthk1.bigtangle.org` DNS A record (DNS is not
  managed by this repo) and the old GHCR `l1-prediction-server` tags.

The file also pins per-node containers, API ports, database names, PostgreSQL
containers, and P2P/gossip ports. `SSH_USER_MAP` maps hk1001/hk1004 to
`ubuntu`; they run privileged commands through `sudo -n`. hk1002/hk1003 use
root. The scripts fail fast if `topology.env` is missing.

`prod.sh`, `prod-order.sh`, and `prod-social.sh` expose
`key IDX KEYFILE PASSFILE` to stage one node's validator keystore and password
file at `/data/<container>-keystore.{json,pass}` (uid 10001, mode 400) without
starting the container.

#### Supply scale and validator bond

The L0 production genesis (`genesis-l0-5.csv`) mints the full fixed supply
`Bigt-aiCoinTotal = 10^17` smallest units = **100,000,000,000 BIG**:
3 × 33,000 BIG to the genesis validators (bootstrap float) and
99,999,999,901 BIG to `l0-operator-0` (treasury / bridge vault).

The CSV value column is in **smallest units** (1 BIG = 10^6), so a whole-BIG
amount must be multiplied by 10^6 before it goes in the file. Earlier CSVs
(`genesis-l0-4.csv`: 3,000,000,000) were read the same way, which minted
3,000 BIG rather than the intended multi-billion-BIG supply.

`StakeService.MIN_STAKE = MAX_EFFECTIVE_BALANCE = 32,000 BIG`
(32,000,000,000 units) — the same share of a 100 B supply as 32 ETH of
~120 M ETH. Both constants are consensus values: changing them requires a
chain reset on every node.

`stakeDeposit` bonds the **entire selected UTXO** (its `amount` only chooses a
UTXO at least that large), so a 33,000 BIG bootstrap produces a 33,000 BIG bond
whose effective weight is still capped at 32,000 BIG. There is no automatic
change/float output; send the validator a separate small UTXO before staking if
it needs liquid BIG for fees.

#### L1 genesis bootstrap (fresh chains)

A fresh L1 has no spendable BIG, and a peg-in mint cannot confirm before a
validator exists. `L1_BOOTSTRAP_PUBKEYS` (comma-separated validator pubkeys)
plus `L1_BOOTSTRAP_SAT` (default 33000000000 = 33,000 BIG, one 32,000 BIG
bond plus 1,000 BIG of fee float) make the L1 genesis mint one output
per validator; the deploy scripts pass them as
`BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB/_SAT`. Defaults are unchanged (no
bootstrap), and L0 ignores the setting. The values must be identical on every
node because they are part of the genesis hash. Stake the validators after the
first boot; later funding still uses the bridge.

A node started without them advertises a different genesis to P2P and every
handshake fails with `genesis hash mismatch` — it keeps serving reads and
syncing over Kafka/HTTPS, so the breakage is silent until a cold start has to
replay a long gap without P2P. `prod-order.sh` therefore resolves the value as
explicit env → the node's live container → a peer's live container, and refuses
a value that disagrees with a peer unless `ALLOW_GENESIS_CHANGE=true` (a
deliberate chain reset). Never drop these two env vars from a restart: they are
container env, so any `docker run` that omits them changes the node's genesis
identity (this happened to orderhk1 on 2026-11-16 and left it with no P2P peers
until the 2026-11-20 outage exposed it).

#### Bitcoin-style P2P transport (opt-in)

Every prod script accepts `P2P_ENABLED=true P2P_PORT=<port>` (and optional
`P2P_SEEDS`, `P2P_MAX_PEERS`). When enabled, the node starts
`P2PRelayService`/`P2PNode`: one TCP port carries `version/verack`, `addr`,
`inv/getdata` and `block`/`tx`/`attestation` relay. Seeds default to the other
chain hosts on `P2P_PORT`; the port is added to the peer-only firewall rules.
Kafka remains independent and optional (`RUN_KAFKA`), so a chain can run with
`P2P_ENABLED=true RUN_KAFKA=false` once the P2P rollout is accepted. `RUN_KAFKA=false`
now really turns Kafka off (no `--kafka.bootstrapServers`, `--server.runKafkaStream=false`),
not just the reset purge. The Kafka producer publishes asynchronously with a 250 ms
metadata timeout and is called after the P2P announce, so a broker hiccup cannot
delay block or vote propagation.

The scripts manage **host** iptables only. On Tencent Lighthouse hosts
(hk1002/hk1003/hk1004) the P2P TCP port must also be added to the instance
firewall, peer-scoped; hk1004/hk1001 also need `SSH_USER=ubuntu` (the script
already maps it). Use the port the container actually binds — L0 `30319`,
ORDER `30519`, SOCIAL `30719` — **not** the `31318`/`31518`/`31618` values in
`plan/bitcoin-style-p2p.md`. Those were never deployed: the hk1003/hk1004 rules
were created from that plan, so the real ports stayed closed and every chain
ran a half-connected mesh (outbound P2P only) until 2026-11-20. Verify with
`ss -lnt` on the host and a `tccli lighthouse DescribeFirewallRules`.

### Open hardening items

- `eu3.bigtangle.org` was missing (NXDOMAIN) until 2026-09-11 — record
  added (`A eu3 → 85.215.91.140`, TTL 300, DNS-only) and HTTPS verified `200`.
  If `prod.sh status` still shows `https=-` for eu3, it is a stale local
  negative-DNS cache; the record is live globally.
- **L0 Kafka topics retain 3 days (`retention.ms=259200000`)** — a DB-only reset
  leaves recent pre-reset blocks replaying (see `l0-reset.md` §1). `prod.sh reset` now purges the
  L0 topics; a manual reset path must call
  `kafka/prod-kafka.sh purge` (with `KAFKA_CHAINS=L0`) itself.
- `DB_PASSWORD` is still the default `test1234` on the live hosts — low
  severity (postgres is loopback-bound, not remotely exploitable), but worth
  rotating when convenient: the default is repo-known, `--network host`
  containers share loopback, and one shared postgres holds several chains.
  `prod.sh`/`prod-order.sh` warn on the default and pass it to the app as a
  container env var (never `--db.password`, which was visible in
  `ps`/`docker inspect`). Rotation needs `ALTER USER` in postgres plus an app
  restart. `SERVER_APIKEY` is set.
- No TLS on `:8091` (plain HTTP via the `socialeu*` names).

## 11. Key inventory & generation (`/home/jcui/keys/validators`)

All production secrets live in `/home/jcui/keys/validators` (moved from the
old `/home/jcui/validators` path — several helpers still default to the old
path, see the NOTE below). Secret `.env` files are `chmod 600` and are never
committed; only variable names and public fingerprints (addresses, pubkey
prefixes) ever appear in docs or logs.

| File | Contents (names only) | Generated | Consumed by |
|---|---|---|---|
| `genesis-0.env`, `genesis-1.env`, `genesis-2.env` | `GENESIS_SEED` (32-byte PQ seed) + `GENESIS_PUBKEY` / `PUBKEY_HASH` / `ADDRESS` | `ValidatorKeyTool generate`, vars renamed to `GENESIS_*` (ceremony, 2026-09-05) | `genesis-payout.sh` (any 2 of the 3 seeds sign the payout); self-consistency proven by `initprodtest.sh check` (seed→pubkey re-derivation + genesis-hash match) |
| `genesis-2of3.env` | public record: `GENESIS_PUBKEYS`, `EXPECTED_GENESIS`, `GENESIS_VALUE_SAT` | derived from the three ceremony keys | audit / genesis verification — no secrets |
| `issuance-social.env` | `POS_VALIDATOR_KEY` + `VALIDATOR_PUBKEY` / `PUBKEY_HASH` / `ADDRESS` | `ValidatorKeyTool generate` (same 4-line output format) | `prod-social.sh` validator identity |
| `ordermatch-0.env` (s1001), `ordermatch-1.env` (s2001) | `NODE_INDEX` / `NODE_HOST` + same 4 validator vars | `ValidatorKeyTool generate` (2026-09-08, §11.1) | `prod-order.sh` via `POS_VALIDATOR_KEYS` (CSV, same order as `ORDER_HOSTS`) |
| `issuance-order.env` | `BRIDGE_ISSUANCE_PUBKEY` / `BRIDGE_ISSUANCE_PRIKEY` + `ISSUANCE_ADDRESS` + `SERVER_APIKEY` | `ValidatorKeyTool generate` + `openssl rand -hex 32` (2026-09-08, §11.1) | `prod-order.sh` bridge mint signer + PoS API guard |
| `l0-social.env` | `KEYA_SEED` / `KEYB_SEED` / `KEYC_SEED` + `SERVER_APIKEY` | L0-side test seeds (predate the ceremony tooling; no repo consumer) | L0 social test setup |
| `v1.json`, `v2.json` (+ `.wallet.json` encrypted copies) | exported PQ wallets (`keys[0].keyType=PQ`) | wallet-app export | fund source for peg-in → stake flows (`WALLET=… prod-social-fund.sh …`; order analog pending) |
| `Database.kdbx` | offline password-database backup | manual | disaster recovery (needs its master password) |

### 11.1 Generating validator / issuance keys (procedure used 2026-09-08)

Tool: `net.bigtai.tools.ValidatorKeyTool` from the local exec jar — no
docker, no network (pure `SecureRandom` + key derivation):

```bash
JAR=layer0-server/target/layer0-server-0.6.3-exec.jar
CPDIR=/tmp/bt-keygen/cp
mkdir -p "$CPDIR" && unzip -o -q "$JAR" 'BOOT-INF/*' -d "$CPDIR"
CP="$CPDIR/BOOT-INF/classes:$CPDIR/BOOT-INF/lib/*"
java -cp "$CP" net.bigtai.tools.ValidatorKeyTool generate
# prints: POS_VALIDATOR_KEY=<64 hex> / VALIDATOR_PUBKEY=<PQ bundle> /
#         PUBKEY_HASH=<…> / ADDRESS=<base58> — store in a chmod 600 .env file
```

Verify every file by re-deriving (prints only the match result, never seeds —
the same check `initprodtest.sh` runs for the ceremony keys):

```bash
seed="$(grep '^POS_VALIDATOR_KEY=' ordermatch-0.env | cut -d= -f2-)"
want="$(grep '^VALIDATOR_PUBKEY=' ordermatch-0.env | cut -d= -f2-)"
got="$(java -cp "$CP" net.bigtai.tools.ValidatorKeyTool pubkey "$seed" \
    | grep '^VALIDATOR_PUBKEY=' | cut -d= -f2-)"
[ "$got" = "$want" ] && echo OK || echo MISMATCH
```

API keys: `openssl rand -hex 32`. Secrets travel as env vars
(`POS_VALIDATOR_KEY`, `SERVER_APIKEY`), never CLI args — pass them from the
files at invocation time (example in the `prod-order.sh` header) and keep
them out of shell history and logs.

NOTE (stale path): `prod-social-fund.sh` (`WALLET`), `genesis-payout.sh` /
`initprodtest.sh` (`GENESIS_KEYDIR` / `KEYDIR`) and `l0-reset.md` still default
to `/home/jcui/validators`. Until updated, override per call, e.g.
`WALLET=/home/jcui/keys/validators/v1.json` and
`GENESIS_KEYDIR=/home/jcui/keys/validators`.

OPEN: `issuance-social.env` is mode `664` — tighten to `600` like the rest.
