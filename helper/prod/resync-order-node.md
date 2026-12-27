# Resync one ordermatch (L1 ORDER) node — targeted fork/wedge recovery

Companion to `prod-order.sh` and `l0-reset.md`. Use this when **one** ORDER node has
forked or wedged while its peers are healthy and on the canonical chain — e.g.
the 2026-09-20 `ordereu3` incident (`bug.md`): confirmed head stuck at cl 37339
while `ordereu1`/`ordereu2` advanced to cl 37706+/37717, finality frozen at
37336, and the node looping on `checkSolidity` / reward reconnect.

This is **not** a chain reset. It removes one container and drops **one**
database, then lets `initsync`/`SyncBlockService` rebuild that node from the
requester peers. The peers, the shared postgres server, and the Kafka topics are
untouched, so it is safe to run against a live chain.

Do **not** use `prod-order.sh up` for this: `up` does `docker rm -f` + `docker
run` for **every** node in `ORDER_HOSTS`, so it would bounce the healthy peers
too. Do **not** use `prod-order.sh reset` (drops all nodes + purges Kafka,
fresh genesis, re-stake).

---

## 1. Confirm the divergence before touching anything

Compare the confirmed reward-chain hash at a chainlength all nodes have reached.
Run from the dev host (adjust the selector to your topology — `ordereu1` and
`ordereu3` share `social-pg` on s1001; `ordereu2` uses `l0-pg` on s2001):

```bash
# pick a cl just above the last common point, e.g. eu3 head + 1
cl=37340
ssh -i ~/.ssh/oraclevpc.key root@85.214.37.95 \
  "docker exec social-pg psql -U root -d ordermatch -tAc \
   \"SELECT substring(encode(blockhash,'hex'),1,16) FROM txreward WHERE chainlength=$cl AND confirmed=true;\""   # eu1
ssh -i ~/.ssh/oraclevpc.key root@85.215.91.140 \
  "docker exec l0-pg psql -U root -d ordermatch -tAc \
   \"SELECT substring(encode(blockhash,'hex'),1,16) FROM txreward WHERE chainlength=$cl AND confirmed=true;\""   # eu2
ssh -i ~/.ssh/oraclevpc.key root@85.214.37.95 \
  "docker exec social-pg psql -U root -d ordermatch_ordereu3 -tAc \
   \"SELECT substring(encode(blockhash,'hex'),1,16) FROM txreward WHERE chainlength=$cl AND confirmed=true;\""   # eu3
```

If the two healthy nodes agree and the suspect node differs, it is on a fork —
resync it. If **all three** disagree, this is a chain-level split, not a single
node: stop and escalate to the chain owners (`bug.md`), do not resync blindly.

Also confirm the peers are healthy and the suspect node is the outlier:

```bash
helper/prod/prod-order.sh status          # with ORDER_HOSTS/ORDER_ADVERTISED set
```

---

## 2. Export the same env as a normal deploy

The resync restarts the node via `start_one`, so it needs the **same** env the
normal `up` uses — validator key, bridge/issuance keys, `SERVER_APIKEY`, image
tag, and the full three-node topology (so the peer/gossip/requester lists are
built correctly). From the `prod-order.sh` header:

```bash
k=/home/jcui/keys/validators
export ORDER_HOSTS="s1001.bigt.ai,s2001.bigt.ai,s1001.bigt.ai"
export ORDER_ADVERTISED="ordereu1.bigtangle.org,ordereu2.bigtangle.org,ordereu3.bigtangle.org"
export IMAGE_TAG=0.6.17                     # pin a tag that contains 0e038c9f5 + 8986cc763 (see §5)
export POS_VALIDATOR_KEYS="$(grep -h ^POS_VALIDATOR_KEY= $k/ordermatch-0.env $k/ordermatch-1.env | cut -d= -f2 | paste -sd, -)"
set -a; . $k/issuance-order.env; set +a      # SERVER_APIKEY / bridge issuance keys
# export BRIDGE_VAULT_PUBKEYS=<csv of the chain vault pubkeys> BRIDGE_VAULT_M=2
# if the node runs the bridge (legacy single-key BRIDGE_VAULT_PUBKEY still works)
```

`SSH_USER`/`SSH_OPTS` must point at the deploy key (`SSH_OPTS` defaults to
`${HOME}/.ssh/oraclevpc.key`; override with `-i <path>` when the key lives
elsewhere).

---

## 3. Resync the node

```bash
helper/prod/prod-order.sh resync ordereu3    # advertised label — the only unambiguous selector
```

The db (`ordermatch_ordereu3`) and container (`l1-order-server-2`) names are not
accepted as selectors: the topology reuses `ordermatch`/`l1-order-server` on
every host, so such a selector matches all three nodes and `resync` aborts
instead of guessing.

This:

1. pulls the pinned image and retains every live-only setting before removing
   anything: `SERVER_APIKEY`, `DB_PASSWORD`, bridge/issuance keys, the genesis
   bootstrap, the validator key (into the per-node `PKEYS` entry — never one
   exported key that another node could borrow) and the keystore bind-mount
   source (staged under `/data/<container>-keystore.*`). A pull, key or keystore
   that cannot be preserved aborts while the old container still exists;
2. `docker rm -f l1-order-server-2` on s1001;
3. `DROP DATABASE IF EXISTS ordermatch_ordereu3 WITH (FORCE)` in `social-pg`
   (only that database — `ordermatch`, `social` untouched);
4. `start_one ordereu3`: pull the pinned image, ensure the DB exists, start the
   container with the correct ports (8087/30517-100/30518-100/9297), peers
   (`eu1`,`eu2`) for `--server.requester`, `--gossip.peers` and
   `--pos.gossipPeers`;
5. wait for the API, then require the node to prove it is **voting**
   (`getFinalityEvidence`: a recent attestation from its own validator key) and
   to agree with a peer at one explicit finalized checkpoint (same epoch and
   hash) while the chain keeps advancing (`verify_finality`), then print
   `status`.

`ALLOW_FRESH_CHAIN=true` is only for a chain that has no finality yet (first
deploy; `reset` sets it for its own redeploy). It is never a way to skip the
gate on a live chain.

The node keeps its Kafka `CONSUMERIDSUFFIX` (`ordereu3`), so it resumes from its
committed offsets and backfills the fresh database from the requester peers via
`initsync`/`SyncBlockService`. First boot creates the schema and is slow (the
`wait_api` gate allows ~4 min).

`resync` **refuses to run** if the selected node's validator key is not present
in `POS_VALIDATOR_KEYS`/`POS_VALIDATOR_KEY` — restarting a validator without its
key would bring it back as a non-validator and finality could not recover. Set
`ALLOW_NO_VALIDATOR=true` only for a node that is intentionally not a validator.

Run this from the deploy workstation that holds `/home/jcui/keys/validators`
(the validator seeds, `issuance-order.env`); the servers do not carry those
secrets, so the resync cannot be driven from them.

---

## 4. Verify

```bash
helper/prod/prod-order.sh logs 100 | tail -100
```

Expect: `API up`, no `checkSolidity is failed` spam, no `backward reorg refused`
loop, and the confirmed head climbing toward the peers.

```bash
# confirmed hash must now MATCH the peers at the same cl, and cl must advance
ssh -i ~/.ssh/oraclevpc.key root@85.214.37.95 \
  "docker exec social-pg psql -U root -d ordermatch_ordereu3 -tAc \
   \"SELECT max(chainlength) FROM txreward WHERE confirmed=true;\""
```

Then re-check finality across the chain with `checkchains.sh` (bigtai repo) or by
polling `getChainNumber`: finalized length should start advancing past 37336
within a few epochs once eu3 attests again.

---

## 5. Cautions

- **Deploy the root-cause fix first.** Resync onto an image that contains
  `0e038c9f5` ("treat an unsolid reorg winner as retryable, not invalid") plus
  `8986cc763` (fork-choice quarantine). Rebuilding onto `0.6.17` — which predates
  `0e038c9f5` — can re-wedge the node on the same beacon the peers already hold.
- **One node only.** Never resync two nodes at once — the chain needs a quorum.
- **Shared postgres.** `ordermatch_ordereu3` shares `social-pg` with `social` and
  `ordermatch`. The `resync` command drops only the selected database; never
  `DROP DATABASE social` or `ordermatch`.
- **Kafka topics are not purged.** That is deliberate (a purge would reset the
  whole chain — see `l0-reset.md`). If the suspect node's fork block is itself in
  the shared topic, it will replay and may re-wedge the node; if it does, this is
  a chain-level problem — escalate rather than loop the resync.
- **Resource starvation is a co-factor.** On s1001 the node shares 8 cores with
  L0-eu1, ordereu1, SOCIAL-eu1, `bigt-ai` and `bigtai-mysql`; at load ~19
  the validators fall behind. Track the co-location/overload question in
  `bug.md`.
- If the node will not converge after a resync, capture `docker logs`, the
  confirmed hashes above, and open/append a `bug.md` entry — do not fall back to
  a full `reset` without a decision to re-stake the chain.
