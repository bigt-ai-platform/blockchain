# Adopting the `bigtangle-seeds` registry (`../seeds`)

Status: plan. Goal: replace the broken IP/`enrtree` bootstrap with the
`bigtangle-seeds` HTTPS registry so L0 and every L1 chain are discovered from a
live, per-chain, health-checked node list.

## Problem

Discovery today is dead or misleading:

- `MainNetParams.serverSeeds()` / `TestParams.serverSeeds()` are **IP:port only**
  (`92.5.34.128:80`, `43.132.208.9:80`, `43.162.118.46:80`) and
  `RequesterSeedDiscovery` blindly prepends `http://` and treats them as chain
  APIs. They are not: those IPs are the **registry** hosts (see
  `../seeds/deploy.sh`), and the chain APIs live on the `*.bigtangle.org` TLS
  domains.
- `dnsSeeds` is `enrtree://0000…@seeds.bigtangle.org` (all-zero key) and both
  `seeds.bigtangle.org` / `testseeds.bigtangle.org` are **NXDOMAIN** → resolve to
  nothing.
- `PeerManager` DHT bootstrapped from nothing → `POST /getPeers` `count:0`,
  `GET /discover` `no_bootnodes` (now wired to `NetworkParameters.getDnsSeeds()`,
  but those are empty).
- Net: a node/client can only find the operator-configured `server.requester`
  list; there is no working public discovery.

## What `../seeds` already provides

`bigtangle-seeds` is a minimal HTTPS registry, **wire-compatible with
`OkHttp3Util`** (gzip request body + `Content-Encoding: gzip`; response is
gzipped with `Content-Type: application/octet-stream` and clients gunzip
unconditionally). No external deps; Node >= 18; persists a JSON store.

| Endpoint | Request | Response |
|---|---|---|
| `POST /register` | `{"url","servertype","chain"}` | `{}` or `{"errorcode":100,"message":…}` |
| `POST /serverinfolist` | `{}` | `{"serverInfoList":[{"url","servertype","chain","status"}],"duration":N}` |
| `POST /getPeers` | `{}` | `{"self","count","peers":[{nodeId,host,tcpPort,udpPort,seq,score}]}` |

- `/register` health-checks the candidate by calling `{url}/getChainNumber`
  before storing (`../seeds/src/client.js:75`), skips duplicates, updates
  `chain`/`status` in place.
- `chain` (`L0`, `EVM`, `ordermatch`, `SOCIAL`, …) groups nodes per chain so
  clients can pick the chain they need.

Deployment (`../seeds/deploy.sh`): HTTP-only, port **8089**, on
`asia.bigt.ai (43.132.208.9)`, `us.bigt.ai (43.162.118.46)` and
`seeds (92.5.34.128)`. The Java DTOs already exist:
`net.bigtangle.response.ServerInfo` and `ServerinfoResponse`
(`bigtangle-core/src/main/java/net/bigtangle/response/`); the client call was
never ported after the Spring module was replaced.

Observed live: `92.5.34.128:8089` accepts TCP but **does not answer HTTP**
(times out); `43.132.208.9:8089` / `43.162.118.46:8089` are unreachable from
here. So step 0 is making the registry actually serve and reachable.

## Target model

```
bootstrap (few, config)        node self-register          discovery (per chain)        verify + rank
seeds.urls = [registry hosts] ─▶ POST /register ──▶ registry ──▶ POST /serverinfolist ─▶ getChainNumber
                                   (url,chain)                    (filter chain)          fork-choice/chainlen
```

Registry entries are **hints**: the node still health-checks each candidate
(`getChainNumber`) and the existing LMD-GHOST fork-choice ranking
(`SyncBlockService.syncChain`) decides the best chain. Registration is
health-gated, so the list is already filtered, but never trusted blindly.

## Plan

### P0 — Correct the seed semantics (small, unblocks everything)

- Split the two concepts in `NetworkParameters`:
  - `registrySeeds()` → registry base URLs, e.g.
    `["http://92.5.34.128:8089", "http://43.132.208.9:8089"]` (or a new
    `server.seeds.urls` config).
  - keep `serverSeeds()` for direct chain endpoints (prefer domain/TLS URLs),
    or deprecate it.
- `RequesterSeedDiscovery.refresh()` (`:95-102`): stop doing
  `"http://" + seed` on registry hosts; make the requester builder
  **scheme-aware** (accept full URLs) and route registry hosts to the
  `/serverinfolist` client instead.

### P1 — Registry client + requester merge (Java)

- Add `ServerInfoClient` (in `bigtangle-servercore`) that gzips+POSTs
  `<registry>/serverinfolist` via `OkHttp3Util` and parses
  `ServerinfoResponse` (`ServerInfo` already exists).
- Extend `RequesterSeedDiscovery` to, when `server.requester` is empty:
  1. seed from registry entries whose `chain == serverConfiguration.getChain()`
     (`L0`, `ordermatch`, `SOCIAL`, …), `status == "active"`;
  2. then merge the existing `serverSeeds()` + UDP peers as fallback.
- Keep `server.requester` as the highest-priority operator override (unchanged
  deterministic test/private nets).

### P2 — Node self-registration (heartbeat)

- On startup and periodically, `POST /register {"url": serverConfiguration
  .getServerurl(), "servertype":"bigtangle", "chain": serverConfiguration
  .getChain()}` to each configured registry. `serverConfiguration.url` already
  exists (`ServerConfiguration.java:142/433`), as does `getChain()` (`:331`).
- Idempotent (registry updates in place); re-register on a timer so dead nodes
  age out and URL/chain changes propagate.

### P3 — Clients (`bigtangle-ts`, wallet)

- `bigtangle-ts` `pool/server` (the `ServerPool`/`ServerState`/`PeerDiscoveryClient`
  surface) gains a `serverinfolist` client per chain; `wallet`'s
  `services/discovery.ts` can read the registry instead of/alongside DoH.
- Retire the `enrtree` path in practice (keep the code, drop the broken
  defaults).

### P4 — Decentralization / censorship-resistance hardening

- **Multiple independent registries** (already 3 hosts) with client-side
  cross-check and union; registries should **peer/replicate** so no single one
  is authoritative.
- **TLS + signed entries**: registry over TLS; each entry carries the node's
  key signature so any registry can serve it and tampering is detectable.
- **Durable source = chain**: an on-chain `ServerRecord {nodeKey, layer,
  endpoints[], seq, ts}` makes the list survive any registry/host takedown and
  reach full decentralization (the chain is already the trust root). Registries
  then become caches.
- **Transport diversity**: register multiple endpoints per node (TLS domain,
  IP fallback, `.onion`) so a domain/IP seizure cannot sever access; clients
  verify the same key across transports.

## Config surface (proposed)

| Key | Meaning | Default |
|---|---|---|
| `server.seeds` | comma-separated registry base URLs; overrides params | `NetworkParameters.registrySeeds()` |
| `server.chain` | chain id used to filter registry entries | existing (`L0`) |
| `server.serverurl` | public URL sent as `url` on register | existing |
| `server.seeds.register` | self-register this node (P2) | planned |
| `server.seeds.interval` | re-register period (P2) | planned |

### Implemented

P0 — seed semantics:
- `NetworkParameters.registrySeeds()` (empty default; `MainNetParams` returns the
  three `:8089` registries). `serverSeeds()` is no longer the registry path.
- `RequesterSeedDiscovery.toUrl()` is scheme-aware (full URL kept, bare
  `host:port` gets `http://`).

P1 — registry discovery:
- `ServerInfoClient.list()` (`POST /serverinfolist`, reused gzip `OkHttp3Util`)
  and `activeUrlsForChain()` (chain-matched first, unlabelled entries last; a
  different chain's node is never returned).
- `RequesterSeedDiscovery`: when `server.requester` is blank, merges registry
  entries for `server.chain`, then `serverSeeds()`, then DNS/UDP peers.

P2 — self-registration:
- `ServerConfiguration.Seeds` (`server.seeds.urls|register|interval|servertype`).
- `SeedRegistryRegistrar`: daemon heartbeat that `POST /register`s
  `{url, servertype, chain}` to every registry; idempotent, failures retried,
  never affects consensus. Needs `server.serverurl` set.

P3 — clients:
- `bigtangle-ts`: `ServerInfoClient` (`list`, `listAll`, `activeUrlsForChain`,
  `chainMatches`), exported from the package.

Tests: `ServerInfoClientTest` (3), `RequesterSeedDiscoveryTest` (7),
`SeedRegistryRegistrarTest` (4), `bigtangle-ts` `ServerInfoClient.test.ts` (4).

### P4 status

- Multi-registry union: **done** server-side (`RequesterSeedDiscovery`) and
  client-side (`ServerInfoClient.listAll`).
- Registry TLS + signed entries, `.onion`/IP endpoint diversity: **open** —
  needs `../seeds` (`ServerInfo` gains `endpoints[]` + node signature) and
  client verification.
- On-chain `ServerRecord` (durable, most censorship-resistant): **open** — a
  consensus/data-model change (new block type + handler + validation +
  projection) that must ship with its own activation gate and testnet rollout,
  not folded into this discovery pass.

## Testing / acceptance

- **Unit**: `ServerInfoClient` parses a canned `serverinfolist` envelope; the
  chain filter selects only matching entries; gzip round-trip matches
  `OkHttp3Util`.
- **Integration**: start `../seeds` (`npm test` / docker), register a stub node
  whose `getChainNumber` answers, assert `RequesterSeedDiscovery.getRequesters()`
  contains it and that `server.requester` still wins when set.
- **Live**: `curl` the registry's `/serverinfolist` per chain and compare
  against `checkchains.sh`; a client discovers L0 and `ordermatch` without any
  hardcoded chain URL.

## Risks / open questions

- The registry is itself a bootstrap single point: mitigate with ≥3 independent
  hosts, replication, and the on-chain registry as the durable source.
- Registry reachability/firewall (asia/us :8089 currently unreachable) and the
  hung `92.5.34.128:8089` must be fixed/deployed before P1 pays off.
- Public URL correctness: a node behind NAT must be configured with its public
  `serverurl` or it registers an unusable address.
- Overlap with the p2p `/getPeers`: decide whether the seeds registry supersedes
  it or they stay complementary (registry = HTTP nodes, `/getPeers` = DHT).
- Anti-spam: `/register` is unauthenticated; a signed entry (P4) is the fix.
