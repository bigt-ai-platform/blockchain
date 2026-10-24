# SOCIAL on-chain records for a decentralized dai

Goal: any operator can run dai (gateway, graph-indexer, feed-api) and arrive at
the same groups, identities, social graph and value state, because the source
of truth is the SOCIAL chain, not one operator's Kafka topic and database.

## 1. Today

- dai never writes to l1-social. Records go to the graph-indexer `/events`
  endpoint and Kafka `social.v1`; the operator's indexer database is the
  authority (`../dai/services/graph-indexer/src/store.ts`).
- l1-social is used only for BIG payments (feed-api `/chain/*` relay) and
  settlement balance checks (`graph-indexer/src/settlement.ts`).
- Record ids are random (`randomTxid()`), not chain tx hashes.
- Records carry an author signature (`sig`); it is required only for chat and
  group types (`recordSigRequired`), optional for the rest
  (`graph-indexer/src/records.ts`).
- l1-social has a group gate (`SocialGroupStore`) that runs at submission, is
  never fed by dai, and drops its tables on every start.

## 2. What goes on chain

Rule: on chain only what needs a single agreed order, carries value or
ownership, or must be verifiable by every operator. Never private data
(the chain is permanent; dai chat keys are P-256, not post-quantum).

| Category            | Record types                                                                                                                                                                                                                                                          | Why on chain                                                  |
| ------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------- |
| Identity and keys   | `username`, `profile` (content hash only), `rekey`, `chatkey`                                                                                                                                                                                                         | Usernames must be unique; everyone must agree on current keys |
| Groups              | `group-create`, `-join`, `-leave`, `-request`, `-request-decline`, `-invite`, `-kick`, `-add-admin`, `-remove-admin`, `-transfer`, `-settings`, `-dissolve`; `-rename`, `-description`, `-announcement`, `-photo`, `-avatar`, `-display-name` as content-hash anchors | Permissions depend on current state and order                 |
| Social graph        | `follow`, `unfollow`, `block`, `unblock`                                                                                                                                                                                                                              | Needed to rebuild feeds without the operator                  |
| Value and ownership | `payout`, `pledge`, `campaign`, `campaign-update`, `campaign-milestone`, `subscription-plan`, `subscription`, `payment-request`, `contract`, `ip-register`, `ip-license`, `ip-transfer`, `market-product`, `market-intent`                                            | Money and transfers need consensus                            |
| Attestations        | `kyc-attestation` (attester signature + hash, no personal data), `git-repo`, `worklog`, `project`, `project-application`                                                                                                                                              | Claims that payouts and reputation depend on                  |

Borderline, decide per feature: `space-access` (on chain if spaces are shared
across operators), `chat-commitment` (a hash, can be anchored).

## 3. What stays off chain

- **Posts:** `post-anchor`, `post-retract`, `repost`. Signed records carried
  by Kafka `social.v1` and replicated between operators' indexers; bodies and
  media in MinIO addressed by CID. The author signature becomes mandatory so
  any operator can verify authorship and retractions without trusting the
  relay.
- **Reactions:** `like`, `dislike` (high volume, low value; signed records,
  optionally anchored in periodic batches by Merkle root).
- **Messaging:** `message`, `message-retract`, `whatsapp`, `sms`, `mobile`,
  `mls-keypackage`.
- **Assistant data:** `dai-memory`, `dai-fact`, `dai-knowledge`, `dai-state`,
  `dai-task`, `agent-session`, `skill-install`, `skill-remove`,
  `calendar-event`.
- **Derived data:** counts, embeddings, translations, view/read events,
  notifications.

## 4. Chain changes (l1-social)

1. **Record transaction.** A `SocialRecord` transaction (data class already
   exists) carries one or more records, each with its author `sig`. Chain
   rules check: type is in the on-chain set (section 2), schema, author
   signature against the author's registered key. Records of off-chain types
   are rejected.
2. **Key registry.** A PQ `did:key` is ~3.6k characters and an ML-DSA public
   key 2.6 KB. Register each key once (`username` / first record) and refer to
   it by hash160 in later records, like `ValidatorPubkeyStore` does for
   validators.
3. **State machines in consensus.** Port the `store.ts` rules for groups,
   usernames and ownership transfers into l1-social and apply them when a
   block is confirmed, revert them on unconfirm, persist them (no table drop
   at startup). Invalid ops are rejected by every node, not just one
   indexer. The l1-social Java rules and `store.ts` share one test-vector
   suite so they cannot drift.
4. **Fees and spam.** Each record transaction pays a fee in BIG; a relay may
   pay the fee while the user signs the record. Many records per transaction
   amortize the ~4.6 KB ML-DSA signature of the transaction itself.
5. **Pruning.** Record bytes below finality can be pruned on validators
   (`servermode=fullpruned`); archive nodes keep the full history for
   indexers replaying from genesis.
6. **Privacy for private groups.** For `encrypted` / invite-only groups, store
   membership commitments (hash of group id + member) instead of plain DIDs,
   or keep membership off chain and anchor only admin actions.

## 5. dai changes

1. **Write path.** The client signs every record. On-chain types are sent as
   a `SocialRecord` transaction to any l1-social node (directly or through any
   operator's gateway acting as relay); off-chain types keep going to
   `/events` and Kafka.
2. **Read path.** graph-indexer projects on-chain types from finalized SOCIAL
   blocks (reorg-safe, `final` from chain finality); Kafka remains the source
   for off-chain types and an early "pending" view for on-chain ones.
3. **Ids.** On-chain records use the chain tx hash plus record index as
   `txid`; off-chain records keep their own id.
4. **Replay.** Wipe + replay from SOCIAL genesis (on-chain types) plus Kafka
   (off-chain types) reproduces the projection on any operator.
5. **Settlement.** `payout` / `pledge` settle against the same chain, so the
   indexer no longer needs separate `getBalances` reconciliation.

## 6. Migration

With the SOCIAL reset (`plan/social-migration.md`), the new chain enables
these rules from genesis. Existing dai state for on-chain types is exported
from Kafka `social.v1` / the indexer database and imported once:

- Records with an author `sig` keep it and stay independently verifiable.
- Records without one are imported as operator-attested (marked as such),
  until their authors re-sign.
- Group state after import must equal the indexer's current
  `groups` / `group_members` / `group_tombstones`.

## 7. Order of work

1. Mandatory author `sig` for all on-chain types and posts in dai.
2. Shared rule test vectors (groups, usernames, transfers) for Java and TS.
3. l1-social: record transaction validation, key registry, consensus state
   machines with revert.
4. dai: write path to chain, indexer projection from finalized blocks.
5. Migration import on the reset SOCIAL chain.
