# Plan — Bitcoin-style single-port P2P (P2P primary, Kafka optional)

Status: implementation in progress. Goal: make block, transaction, attestation
and peer-discovery traffic use **one TCP port per chain**, the way Bitcoin Core
uses `8333` for handshake, `addr` discovery, `inv`/`getdata` and `block`/`tx`
relay. The separate HTTP requester sync (8089), gossip (9298) and DHT ports
(31117 UDP / 31118 TCP) collapse into that port.

Kafka is **not** removed: it stays as an opt-in fast path for throughput and
cross-region replication. The chain must run correctly with Kafka off (the
Bitcoin baseline) and get faster with it on.

## 0. Chain identity (must ship before the reset)

The chain id alone is not an identity: `ChainMagic.forChainId("SOCIAL")` is the
same for the old and the reset SOCIAL, and a test net can reuse a chain id.
A 0.6.8x node would otherwise pass the first frame and join the new mesh.

- The `version` payload carries the **genesis hash** (32 bytes).
- The handshake rejects a peer whose genesis differs, before any `addr` or
  `getdata` is processed. Legacy peers that omit the field are rejected when the
  local node pins a genesis (all production chains do).
- `chainMagic` remains a fast chain-id filter, but genesis is the authority.
- Acceptance: an old-genesis node is refused at `version`, even with matching
  magic and chain id.

## 1. Why

Today a prediction/L0 node needs **four ports + a broker**:

| Path | Port | Code |
|---|---|---|
| chain-data sync | 8089 HTTP | `server.requester` → `SyncBlockService` |
| raw gossip | 9298 TCP | `GossipProtocol` |
| peer discovery | 31117 UDP / 31118 TCP | `PeerManager` / `DiscoveryService` (DHT) |
| block/tx/attestation transport | 9092 Kafka | `KafkaMessageProducer` + `*StreamHandler` |

Consequences:

- Five moving parts to firewall, monitor and explain.
- Kafka is currently a hard dependency: a broker outage (or a missing per-chain
  topic) isolates a chain even though the validators can reach each other.
- Two independent block paths (`addConnectedFromKafka`, `addConnectedFromGossip`)
  and two attestation paths (Kafka topic, HTTP `submitAttestation`).
- Discovery is split: DHT (UDP), DNS seeds, Kafka-advert frames, the HTTP peer
  exchange (`/serverinfolist`, `RequesterSeedDiscovery`) and the seeds registry.

Bitcoin has one port and no broker: peers connect, `version`/`verack`, exchange
`addr`, announce `inv`, fetch `getdata`, receive `block`/`tx`. This plan makes
that the baseline while keeping Kafka as an optional accelerator.

## 2. Target

```
                    ┌──────────── one TCP port per chain (e.g. 31318) ────────────┐
                    │ version/verack · ping/pong · addr/getaddr · inv/getdata      │
wallet/explorer ──▶ 443 Caddy ──▶ 127.0.0.1:API   · block · tx · attestation      │
                    └────────────────────── peers ───────────────────────────────┘

             optional accelerator:  Kafka topics (blocks/txs/attestations)
                                    enabled with server.runKafkaStream=true
```

- API ports (8082/8086/8089/8091) stay for RPC, wallets and operators; they are
  not the inter-node transport and can bind loopback (Caddy is the public edge).
- P2P is the default/always-available transport. Kafka is optional and is
  enabled per chain for throughput; no chain may *require* it.
- `server.requester` HTTP sync remains only as a bootstrap/backfill tool during
  migration, then is removed (P7).
- One P2P port per chain on shared hosts (all four chains share s1001, so the
  ports must be distinct): L0 31318, ORDER 31518, SOCIAL 31618,
  PREDICTION 31718. Until P7 the legacy gossip/peer ports stay separate.

Non-goals: mining/PoW, BIP37 bloom filters, wallet SPV protocol, replacing the
HTTPS API with the P2P protocol for clients.

## 3. Wire protocol

Bitcoin message header (24 bytes) with a per-chain magic:

| Field | Size | Notes |
|---|---|---|
| magic | 4 | `f(chainId)` — fast filter only |
| command | 12 | `version`, `verack`, `addr`, `getaddr`, `inv`, `getdata`, `block`, `tx`, `attestation`, `ping`, `pong`, `getheaders`, `headers` |
| length | 4 | little-endian, capped at 32 MiB |
| checksum | 4 | first 4 bytes of SHA256d(payload) |

Handshake: `version` → `version` → `verack` → `verack`. The `version` payload
adds, beyond Bitcoin's:

- **genesis hash** (32 bytes) — authoritative chain identity (section 0);
- **services** bits: `NODE_NETWORK` (full history) and
  `NODE_NETWORK_LIMITED` (pruned), plus the **pruned-below chain length**;
- **finalized checkpoint** (epoch + hash) so a peer on a conflicting branch is
  skipped before any download (replaces the HTTP `getChainNumber` probe);
- start height, relay flag, user agent.

Messages on the same port:

- `inv`/`getdata`: block/tx/attestation hashes. **One block per `block`
  message**, even when a `getdata` asks for several: the 32 MiB cap is for one
  block (a beacon can be ~21 MB), not a batch.
- `getheaders`/`headers`: locator-based walk of the **beacon chain**.
- `attestation`: carries `AttestationData`; exists to get votes to the next
  proposers before their slot. It does not make a vote count — see section 5.
- `addr`/`getaddr`: 30-byte `(time, services, ip, port)` entries, max 1000.
  The same service bits/pruned length travel in `addr`.

Chain isolation: magic + genesis; mismatch drops the socket before payloads.

## 4. Peer management and sync

- `AddrMan`: new/tried /16 buckets, persisted across restarts (follow-up).
- Connection policy: `maxOutbound=8`, `maxInbound=64`, outbound-first, anchor
  peers, ban score, per-peer **rate limits by message type**.
- Service bits select peers:
  - genesis/old-range sync **never** chooses a `NODE_NETWORK_LIMITED` peer that
    has pruned below the requested range;
  - headers-first sync asks full peers for old ranges and pruned peers only for
    recent ones.
  This replaces the HTTP `prunedChainLength` probe and the registry
  `servermode` field.
- Bootstrapping: DNS seeds, `p2p.bootnodes`, and the **seeds registry** (stays as
  a bootstrap source alongside DNS). `addr` gossip replaces the HTTP peer
  exchange in P7; the DHT is removed.
- Initial sync is a **DAG**, not a linear header chain: fetch the beacon chain
  first, then `getdata` every block referenced by each beacon (today's
  `requestMissingReferenced`), keeping `SyncBlockService`'s finality-conflict
  check. A peer whose advertised finalized checkpoint conflicts is skipped
  before download.
- **Cheap checks before cryptography**: on `attestation`/`tx`/beacon frames,
  check assigned slot of the epoch, known validator (`ValidatorPubkeyIndex`),
  epoch window and not-already-seen **before** ML-DSA verification (~ms per
  signature). Only then verify.
- Encryption: plaintext is acceptable for a permissioned prod mesh. Before P8
  (world-reachable) decide on an encrypted transport; a PQ key exchange
  (ML-KEM) matches the chain's PQ goal.

## 5. Votes (current consensus semantics)

Fork choice and finality count votes **only after they are inside a confirmed
beacon**, and each validator signs once per epoch at its assigned slot.

- The `attestation` message is a liveness aid: get the vote to the next
  proposers in time. It is not itself counted.
- A lost vote cannot be re-signed, so re-announce it **until it appears in a
  beacon**, not "periodically".
- Acceptance for P5: **every vote is included in a beacon within N slots**
  (N to be pinned from the slot schedule), with no lost-epoch regressions.
- A node that was down learns votes from the blocks it syncs, so **durable
  replay is no longer a reason for Kafka**; Kafka is a speed/throughput option
  only.

## 6. Code changes by area

| Area | Change |
|---|---|
| `P2PCodec` / messages | Done: Bitcoin header, per-chain magic, checksum, version/addr/inv/getheaders payloads, genesis-bound version. |
| `P2PNode` | Done: one port, handshake, ping/pong, addr, inv/getdata, block/tx/attestation relay, multi-hop, orphan pool. Open: headers-first DAG sync, service-bit peer selection, rate limits. |
| `AddrMan` | Done: new/tried /16 buckets, dedup, eviction. Open: persistence. |
| `BlockSaveService` | Done: announces blocks/txs over P2P independent of Kafka. |
| `MempoolService` | Done: announces fresh transactions. |
| `ValidatorDutyService` | Done: announces locally signed votes. Open: re-announce until beacon inclusion. |
| `SyncBlockService` | Open: replace HTTP requester pulls with `getheaders`/`getdata`; keep finality-conflict check. |
| `P2PRelayService` | Done: serves/applies blocks/txs/attestations, pins the genesis hash. |
| `Kafka*` | Retained as an optional accelerator; `runKafkaStream` stays. |
| `RequesterSeedDiscovery` | Becomes bootstrap-only; HTTP peer exchange removed in P7. |

## 7. Port / deploy changes

Per chain: **one P2P TCP port** (always) and **optionally Kafka**.

- `P2P_ENABLED=true P2P_PORT=<port>` starts the P2P listener; `P2P_SEEDS`
  overrides the derived peer list; `P2P_MAX_PEERS` bounds it.
- Remove/deprecate from `prod*.sh`: `--gossip.port`, `--gossip.peers`,
  `--pos.gossipPeers`, `--peer.udpPort`, `--peer.tcpPort`,
  `--server.requester`, and the HTTP peer exchange.
- `ensure_peer_firewall` shrinks to one TCP port per chain.

Kafka stays deployable but optional:

- `RUN_KAFKA=true` + `KAFKA_BOOTSTRAP` enables it; `RUN_KAFKA=false` (or no
  bootstrap) runs the Bitcoin-style baseline. The producer is asynchronous
  (`max.block.ms=250`, callback-logged failures) and P2P is announced first, so
  Kafka can never stall a slot.
- Topics and `CONSUMERIDSUFFIX` are needed only when Kafka is enabled; no chain
  startup may depend on a topic existing.
- `prod-kafka.sh purge` is still used on reset when Kafka is enabled.

Cloud firewalls are a deploy step, not an afterthought: the Tencent Lighthouse
hosts (hk1002/hk1003/hk1004) only expose 22/80/443 by default; the seeds
registry hit this in the previous rollout. Add the per-chain P2P port (and any
remaining peer ports) to each instance's Lighthouse firewall, peer-scoped.
P8 needs those rules opened beyond the peer set.

## 8. Phases

The reset gives every chain a new genesis, so the old "shadow for weeks" plan
does not apply. The reset image can ship with P2P on from day one and Kafka
optional.

- [x] **P0 — Baseline & telemetry.** Record Kafka/gossip latency, orphan rate,
      vote inclusion and finality for comparison.
- [x] **P1 — Protocol skeleton.** Bitcoin header, `version/verack/ping`,
      per-chain magic, genesis-bound handshake, self-connection rejection,
      max-message cap. `net.bigtangle.p2p.wire`, tests green.
- [x] **P2 — Discovery.** `AddrMan`, `addr`/`getaddr`, seeds + bootnodes,
      service bits + pruned floor in `version`/`addr`, checkpoint-aware
      `syncCandidates`, addrman file persistence (`p2p.addrFile`).
      Inbound peers are stored under `version.addr_from`'s listening port (the
      TCP source port is ephemeral and must never enter addrman); our own
      `addr_from` carries the listen port. Self-connections are forgotten, and
      failed connects back off (30s → 30m) and drop after 8 attempts, so one
      bad `addr` entry cannot turn into a dial storm. Only tried-table entries
      are persisted.
- [x] **P3 — Block relay + DAG sync.** Done: `inv`/`getdata`/`block`,
      multi-hop relay, orphan pool, `getheaders`/`headers` beacon index,
      checkpoint peer filter, and the beacon-first DAG sync loop
      (`P2PRelayService.syncTick`: beacon headers → block `getdata` → recursive
      tx-input/reward/parent references). HTTP sync stays as fallback until P7.
      The loop sends `getheaders` to every candidate instead of gating on the
      peer's advertised `startHeight` (it is fixed at 0 in `P2PNodeConfig`, so
      the gate made backfill impossible). The legacy HTTP fallback must use the
      peer's public HTTPS endpoint: the node API ports are cloud-firewalled
      between sites, and `http://<ip>:<port>` requesters only produce
      `SocketTimeoutException` noise.
- [x] **P4 — Transactions.** Mempool submit announces; `getdata` serves from the
      recent-tx cache; Kafka optional second path.
- [~] **P5 — Votes.** Transport done; re-announce until beacon inclusion
      (`CasperService.includedAttestations`), cheap pre-checks before ML-DSA
      (assigned slot, validator index, epoch window, seen), per-peer/per-type
      rate limits. Open: the inclusion-within-N-slots chaos acceptance.
- [~] **P6 — Reset-day rollout (L0 + L1s).** Deployment done (acceptance suite
      still open). All four production chains now run
      `P2P_ENABLED=true RUN_KAFKA=false`; Kafka can be re-enabled per chain with
      `RUN_KAFKA=true`. The L1 deploy scripts previously only skipped the reset
      purge, so `RUN_KAFKA=false` left the producer/streams on; they now pass
      `--server.runKafkaStream=false` and omit the bootstrap. Run the 3-node
      acceptance suite
      (section 11). Then optionally enable Kafka as the accelerator. No shadow
      phase: there is no live history to protect. Deploy step: add the P2P TCP
      port to every Tencent Lighthouse firewall (hk1002/hk1003/hk1004) — the
      scripts only manage host iptables, not the cloud firewall.
- [ ] **P7 — Remove the old paths.** Remove HTTP requester sync and the HTTP
      peer exchange; keep the seeds registry as bootstrap; remove gossip/DHT
      ports; bind APIs to loopback.
- [ ] **P8 — Open the mesh (optional).** World-reachable P2P, DNS seeds, anchor
      peers; decide on PQ-encrypted transport (ML-KEM); open cloud firewalls.
- [ ] **P9 — Benchmark both modes.** P2P-only vs P2P+Kafka on the same mesh;
      Kafka-on must never be a correctness requirement.

## 9. Kafka as an optional accelerator

- **Default:** P2P only. A chain starts and finalizes with no broker/topic.
- **Opt-in:** `server.runKafkaStream=true` + `kafka.bootstrapServers` publishes
  blocks/txs/votes in addition to P2P; receivers dedup by block hash / txid /
  (validator, slot).
- **Never a correctness dependency:** readiness, sync and finality must not
  require a broker when Kafka is disabled.
- **Use it for:** burst throughput (large block batches) and cross-region
  mirrors. **Not** for vote durability: votes are learned from synced beacons.
- **Cost:** brokers, topics, consumer suffixes, purge on reset.
- **Guardrail:** integration tests run every P2P test with Kafka off (must pass)
  and on (must pass, no slower).

## 10. Risks and mitigations

| Risk | Mitigation |
|---|---|
| Old-genesis / same-chain-id peer joins the mesh | Genesis hash in `version`, enforced at handshake (done) |
| Wrong peer for genesis/old-range sync | Service bits + pruned-below length; never start genesis sync from a limited peer |
| Vote loss before beacon inclusion | Re-announce until included; cheap slot/validator/seen checks before ML-DSA verify; per-type rate limits |
| DoS on a public port | size cap, handshake before work, ban score, rate limits; permissioned mode until P8 |
| Initial sync cost (DAG + PQ) | beacon chain first, then bounded parallel `getdata` of referenced blocks; verify sequentially; skip conflicting checkpoints |
| Eclipse/partition | addrman bucketing, anchors, outbound-first, /16 diversity |
| Chain mixing on shared hosts | magic + genesis + distinct ports |
| Plaintext transport | acceptable for the permissioned mesh; PQ-encrypted transport decided before P8 |

## 11. Acceptance (overall)

On the reset 3-node mesh, with **only one P2P port open per node**:

1. **Kafka off:** reach finality; sync a fresh node from genesis; survive one
   node restart and one link drop; every vote is included in a beacon within N
   slots; no double-ingest.
2. **Old-genesis node rejected** at handshake, even with the same chain id and
   magic.
3. **A pruned peer is never chosen for genesis sync**, and a pruned peer serves
   only recent ranges.
4. **Kafka on:** same results, equal-or-better finality latency, removable with
   `RUN_KAFKA=false` without topology changes.
5. A `getdata` for several blocks still yields **one `block` message per
   block**.
