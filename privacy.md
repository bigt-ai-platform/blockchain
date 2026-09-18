# Bigtangle Privacy: Unlinkable Payments

This document specifies how to let a user **pay to another address so that the
on-chain payment can no longer be tied back to the address that funded it** —
i.e. break the payer → payee link — and reviews **Zcash** privacy features as
the reference design.

> Status: design proposal. Nothing in this document is implemented yet.
> Existing privacy-relevant hooks already reserved in the codebase:
> `bigtangle-core/src/main/java/net/bigtangle/core/Transaction.java:171` and
> `bigtangle-core/src/wallet.proto:284` ("privacy boosting/mixing").

---

## 1. Goal

Today every Bigtangle transfer is fully transparent: a UTXO transaction names
the sender's input(s) and the recipient's output address in the clear, and the
amount is visible. Anyone can walk the transaction graph.

The target property is **unlinkability between the funding address and the
destination address** for a chosen payment:

- The recipient (and any chain observer) cannot tell which address funded the
  payment.
- The payer's remaining funds (change) do not re-link to the payment.
- The payment still verifies under the chain's post-quantum (PQ) rules.

This is *not* the same as full value privacy. We separate three properties and
handle them in phases:

| Property | Meaning | Phase |
| --- | --- | --- |
| **Sender↔receiver unlinkability** | Payment cannot be tied to the funding address | 1–2 |
| **Anonymity set** | Payment hides among N equal users | 3 |
| **Value / full privacy** | Amounts and both parties hidden | 4 |

---

## 2. Current state — what leaks

- **UTXO + P2PKH.** An input reveals the spender's public key/address; an output
  reveals the recipient address. Amounts are public (`Coin`).
- **Change re-links.** Change outputs are sent back to the sender's own wallet
  address, which directly joins input and output in the graph.
- **Address reuse.** Reusing a receive address clusters all payments to it.
- **Deterministic derivation.** `KeyChainGroup.freshAddress(...)`
  (`bigtangle-core/.../wallet/KeyChainGroup.java:246`) exists but is used mainly
  for change, not for per-invoice receive addresses.
- **Post-quantum keys.** Addresses are now 35-byte `PQAddress` values committing
  to an ML-DSA-87 `KeyBundle` (`crypto/pq/PQAddress.java`), not 20-byte
  hash160. Any privacy scheme must work with ML-DSA, not ECDSA.

---

## 3. Zcash privacy features — review

Reference: [ZIP index](https://zips.z.cash/) and the Zcash address/value-pool
documentation.

| Zcash feature | What it does | Status |
| --- | --- | --- |
| **Transparent addresses (t-addr)** | Bitcoin-like; sender, receiver and value public | Shipped |
| **Sprout shielded pool (z-addr, `zc…`)** | zk-SNARK shielded notes; legacy | Shipped, being retired |
| **Sapling shielded pool (`zs…`)** | Groth16 zk-SNARK over BLS12-381; ~90% smaller proofs, HD support | Shipped |
| **Orchard shielded pool** | Halo 2 recursive proofs (no trusted setup), Pallas/Vesta curves | Shipped (NU5) |
| **Shielded notes + nullifiers** | Notes in a Merkle tree; nullifiers prevent double-spend without revealing which note | Core mechanism |
| **Encrypted memos** | 512-byte memo attached to a shielded output (ZIP-302) | Shipped |
| **Viewing keys** | Separate spend vs. view authority; selective disclosure / audit (ZIP-310) | Shipped |
| **Unified Addresses / UIVKs** | One address encoding multiple receivers across pools (ZIP-316) | Active |
| **Value pools + turnstile** | Publicly track total value per pool; reject negative pool balance (ZIP-209/211/219) | Shipped |
| **Shielding / deshielding** | t→z reveals value at sender end; z→t reveals at receiver end | Inherent tradeoff |
| **Sprout→Sapling migration** | Turnstile migration path (ZIP-308) | Active |
| **Shielded coinbase** | Allow coinbase to shielded output (ZIP-213) | Shipped |
| **Orchard temporary mitigation** | Vulnerability mitigation (NU6.2 / ZIP-257) | Active |
| **Quantum recoverability** | Proposals to make some funds PQ-recoverable (ZIP-2005/2007) | Proposed |

### 3.1 What we should borrow

- **Shielded note + nullifier model** for full privacy (Phase 4).
- **Value pools + turnstile** as a supply-integrity invariant — Bigtangle already
  has a fixed supply, so a per-pool accounting check maps cleanly.
- **Viewing keys** for auditability/compliance without giving up spend authority.
- **Unified address** idea: one user-facing string that can route to transparent
  or private receivers, so users do not have to choose a "privacy mode" manually.
- **Memos** already exist as a concept in `Transaction` (`MemoInfo`), so an
  encrypted-memo convention is natural.

### 3.2 Critical finding — Zcash privacy is not post-quantum

Zcash's privacy rests on **elliptic-curve / pairing cryptography**:

- Sapling uses **Groth16 over BLS12-381**.
- Orchard uses **Halo 2 over Pallas/Vesta**.
- Stealth-style one-time addresses (see Phase 2) traditionally use **ECDH on
  secp256k1**.

None of these are post-quantum. Bigtangle signs with **ML-DSA-87 (FIPS 204)**
and deliberately offers an **SLH-DSA-SHA2-256s** backstop
(`docs/technical.md`, "Post-Quantum Security"). A naive port of Zcash would
introduce a non-PQ break: an attacker with a quantum computer could forge
shielded proofs or recover one-time-address secrets, even though the signatures
remain secure. **Any shielded design must use a PQ-friendly proof system**
(hash-based STARKs, or a lattice-based proof) rather than Groth16/Halo 2. This
is the single most important constraint and is why Phase 4 is explicitly
deferred.

Zcash itself is only beginning to address this (ZIP-2005/2007 are still
proposals), which reinforces that this is an open problem, not a drop-in.

---

## 4. Design options (phased)

### Phase 1 — Address hygiene (no consensus change)

Cheapest, immediate, wallet-only:

1. **One-time receive address per invoice.** Each payment request generates a
   fresh `PQKey`/`PQAddress`; never reuse a receive address.
2. **Fresh change address per transaction.** Route change to a new key, not the
   input address.
3. **Avoid exact-amount correlation** in the UI (rounding/consolidation policy).

Limits: no anonymity set — a chain analyst can still cluster keys if they can
link derivation, and the funding address is still visible as an input.

### Phase 2 — One-time output addresses ("pay to another address")

Make the output of a payment be a **fresh, unlinkable one-time address** derived
by the sender for the recipient. This is the concrete meaning of "pay to another
address to break the payment from address": the funding input and the destination
output never share a visible address, and the destination address is not the
recipient's published address.

Classic design (DKSAP / stealth addresses):

```
recipient publishes:  scanPub, spendPub          (meta-address)
sender:  shared   = ECDH(ephemeralPriv, scanPub)
         oneTime  = spendPub + H(shared)·G
         output   = P2PKH(oneTime)
         emits    = ephemeralPub
recipient: shared = ECDH(scanPriv, ephemeralPub)
         oneTime  = spendPriv + H(shared)
         -> detects and spends the output
```

**PQ adaptation (required for this chain):** replace ECDH with a **KEM**
(ML-KEM-768/1024, FIPS 203). The sender encapsulates to the recipient's KEM
public key, derives a one-time ML-DSA key from the shared secret via
`PQKeyDerivation`, and commits the KEM ciphertext (plus any ephemeral material)
in the output metadata. The recipient decapsulates, derives the same one-time
key, and detects/spends. The on-chain output is a normal P2PKH to a one-time
`PQAddress`; the sender's input address and the recipient's published address
never appear together.

Breaks: sender→receiver link, and receive-address reuse.
Does not hide: amount, timing, or the funding input itself.

### Phase 3 — CoinJoin / equal-output mixing (anonymity set)

Combine inputs from several payers into one transaction with **equal-value
outputs**, so the mapping input→output is hidden among `N` participants:

- Works with the existing UTXO + ML-DSA verification (no new cryptography).
- Coordinator-based (like Wasabi) or Chaumian blind-signature coordinator
  (like JoinMarket).
- `Purpose` enum already reserves a "mixing" value; add
  `PRIVACY_MIX` to `Transaction.Purpose` and `wallet.proto`.
- Anonymity set = number of participants; requires wallet UX, round scheduling,
  and mempool policy (no re-admission of mixed txs — already relevant to
  `mempool` handling).

### Phase 4 — Shielded pool (Zcash-style, long-term)

Notes committed to a Merkle tree, nullifiers for double-spend prevention, and a
proof of balance. Gives sender + receiver + value privacy. **Only viable with a
PQ-friendly proof system**; otherwise it weakens the chain's PQ guarantee. Needs
consensus, store and value-pool changes (turnstile accounting).

---

## 5. Recommended path

| Phase | Deliverable | Consensus change | Privacy gained |
| --- | --- | --- | --- |
| 1 | Fresh receive + change addresses | No | Prevents clustering/reuse |
| 2 | PQ one-time output addresses | Output format / wallet scan | Breaks payer→payee link |
| 3 | CoinJoin rounds | Mempool + tx purpose | Anonymity set |
| 4 | Shielded pool (PQ proofs) | Full consensus | Value + both parties |

Ship 1 → 2 → 3. Treat 4 as a separate research track gated on a PQ proof system.

---

## 6. Risks and value review

Assessment of each phase. Value is measured against the goal in §1; risk is
engineering, operational, and cryptographic.

| Feature | Value | Biggest risk | Recommendation |
| --- | --- | --- | --- |
| P1 Address hygiene | Low–Med (hygiene, not privacy) | False sense of privacy | Do now, label honestly |
| P2 PQ one-time addresses | High (breaks payer→payee link) | O(chain) scan cost + metadata fingerprint | Do, but design scan/metadata first |
| P3 CoinJoin | Highest real anonymity | Liquidity/coordination + amount fingerprinting | Do, hardest operational problem |
| P4 Shielded pool | Highest ceiling (full privacy) | Consensus rewrite + non-PQ proofs | Defer to research track |

### 6.1 Phase 1 — Address hygiene

- **Value:** Free (no consensus change). Removes address reuse and change
  linkage, the two easiest deanonymization wins.
- **Risks:** Anonymity set stays 1 — inputs still name the funder, amounts are
  public, and the wallet still queries the server by address. Users may believe
  they are "private" when they are only "not reused." Key sprawl complicates
  backup and UX.
- **Verdict:** Necessary hygiene, not privacy. Ship it, but do not market it as
  anonymity.

### 6.2 Phase 2 — PQ one-time output addresses

- **Value:** Delivers the stated goal: the funding address and the recipient's
  published address never co-occur, and every payment lands on a unique output.
  ML-KEM (FIPS 203) keeps it post-quantum.
- **Risks:**
  - **Scanning scalability is the killer.** The recipient must trial-decapsulate
    every output. ML-KEM-768 ciphertexts are ~1.1 KB on top of already-large
    ML-DSA keys. That is O(chain) work per wallet and a real DoS/UX problem;
    needs view tags or a fuzzy filter.
  - **Metadata fingerprint.** If the KEM ciphertext/ephemeral data is visible,
    stealth payments self-identify, shrinking the anonymity set to "stealth
    users."
  - **Scan-key compromise** retroactively links all incoming payments (privacy,
    not spend authority).
  - **Amount and timing remain public**, so the link is broken only against the
    published address.
  - **Derivation safety:** one-time ML-DSA keys derived from KEM secrets must be
    strictly domain-separated to avoid key reuse.
- **Verdict:** High value for link-breaking; the engineering risk is scan
  scalability, not the cryptography.

### 6.3 Phase 3 — CoinJoin

- **Value:** The only phase that gives a genuine anonymity set, and it needs no
  new cryptography — existing ML-DSA signatures suffice. The `Purpose` enum
  already reserves a mixing slot.
- **Risks:**
  - **Liquidity/coordination:** a centralized coordinator is a trust,
    censorship and metadata chokepoint; decentralized coordination is unsolved
    in practice.
  - **Amount fingerprinting** defeats it unless outputs are equal fixed
    denominations.
  - **PQ size blow-up:** N inputs × ~2.5 KB ML-DSA material makes rounds large
    and verification-heavy (even at ~306 µs/verify).
  - **Mempool policy** (mixed-tx re-admission, fees) plus griefing/DoS.
  - Regulatory perception.
- **Verdict:** Best real anonymity per unit of cryptography, but the blocker is
  liquidity and coordination, not math.

### 6.4 Phase 4 — Shielded pool

- **Value:** Sender + receiver + value privacy; matches Zcash's strongest
  property.
- **Risks:** Essentially a second protocol. New commitment/nullifier stores,
  value-pool accounting (a bug means inflation), huge audit surface, and — the
  showstopper — **no mature post-quantum zk proof**. Groth16/Halo 2 would
  silently downgrade the chain's PQ guarantee; hash-based STARKs are PQ but
  large and slow. Nullifier-set growth and O(chain) wallet scanning persist.
- **Verdict:** Highest ceiling, highest cost. Keep as a research track until a
  PQ proof system is production-viable.

### 6.5 Cross-cutting risks

- **Wallet→server query leakage.** Perfect on-chain privacy is undone if the
  server sees which addresses you query. All phases inherit this.
- **Network layer.** Broadcast IP links a tx to a user; needs Tor/Dandelion-style
  propagation.
- **Post-quantum erosion.** P2/P4 both tempt EC primitives (ECDH, pairings); the
  ML-KEM adaptation is mandatory, not optional.
- **Anonymity-set paradox.** Early adoption makes private users *more*
  identifiable.
- **Compliance.** Privacy features attract AML/KYC scrutiny; viewing keys are
  the pressure valve.

### 6.6 Bottom line

- **P1 is cheap hygiene, not privacy** — ship it, but do not sell it as
  anonymity.
- **P2 is the right answer to the literal request**, contingent on solving scan
  scalability and not leaking stealth metadata.
- **P3 buys the most real anonymity per unit of cryptography**, but liquidity
  and coordination are the gating factors.
- **P4 stays a research track** until a PQ proof system is production-viable;
  shipping it today would contradict the chain's core PQ claim.

---

## 7. Code touch points (proposed)

| Area | File / symbol |
| --- | --- |
| Tx purpose (mixing reserved) | `bigtangle-core/.../core/Transaction.java:171`, `wallet.proto:284` |
| Output construction | `TransactionOutput`, `Script` / `PQScriptUtils` |
| Address type | `crypto/pq/PQAddress.java`, `crypto/pq/PQKeyDerivation.java` |
| Wallet key mgmt | `wallet/KeyChainGroup.java:246` (`freshAddress`), `Wallet.pay(...)` |
| KEM (new) | add ML-KEM (FIPS 203) alongside `crypto/pq/` |
| L1 transfer path | `l1-payment-server/.../handler/TransferHandler.java` |
| Mempool policy | mempool admission/requeue (mixed tx handling) |

---

## 8. Threat model and limitations

- **Wallet–server leakage.** The server sees which addresses a wallet queries.
  Perfect on-chain privacy can still be defeated by query patterns. Mitigate
  with a local full node, batched/decoy queries, or PIR — this is out of scope
  for Phase 1–3 but must be documented to users.
- **Network-layer deanonymization.** Broadcast origin (IP) can link a tx to a
  user; use Tor/Dandelion-style propagation.
- **Amount correlation.** Distinctive amounts defeat address privacy; equal
  amounts are what make CoinJoin work.
- **Timing correlation.** Inputs spent together and tight timing link parties.
- **Small anonymity sets.** Phase 2 alone gives an anonymity set of 1 (link
  broken, but the payment is still singular). Only Phase 3/4 add real hiding.
- **Memo leakage.** Memos must be encrypted; never put identity data in a
  transparent memo.
- **Fee fingerprinting.** Wallet-specific fee behavior can cluster users.
- **Post-quantum regression.** As noted in §3.2, adopting EC/pairing privacy
  primitives would break the chain's PQ story. Do not ship Phase 4 without a PQ
  proof system.

---

## 9. Verification checklist

- **Unlinkability test:** given a payment from address `A` to recipient meta-key
  `R`, assert the on-chain output address is not `A`, not `R`, and is
  re-derived differently for every payment.
- **Stealth scan test:** recipient with `(scan, spend)` detects and spends a
  one-time output; a third party with only the chain cannot.
- **Change test:** change never returns to an input address.
- **CoinJoin test:** for `N` participants, every input→output mapping is
  consistent with all `N` permutations.
- **PQ regression:** existing `PQCrossPlatformCompareTest`, `PQACVPVectorsTest`
  and genesis-hash vectors must remain unchanged; ML-DSA verification unchanged.
- **Supply invariant:** if a value-pool/turnstile model is added, assert total
  pool value equals fixed supply and never goes negative.
- **No plaintext memos** in private flows.

---

## 10. References

- Zcash ZIP index — https://zips.z.cash/
- ZIP-224 Orchard Shielded Protocol; ZIP-205 Sapling
- ZIP-316 Unified Addresses and Unified Viewing Keys
- ZIP-310 Security Properties of Sapling Viewing Keys
- ZIP-302 Standardized Memo Field Format
- ZIP-209/211/219 Value pool / turnstile rules
- ZIP-213 Shielded Coinbase; ZIP-308 Sprout→Sapling Migration
- ZIP-257 Orchard temporary vulnerability mitigation (NU6.2)
- ZIP-2005 / ZIP-2007 Quantum recoverability (proposals)
- Zcash addresses and value pools — https://zcash.readthedocs.io/en/latest/rtd_pages/addresses.html
- This repo: `docs/technical.md` (Post-Quantum Security),
  `docs/eckey-to-pqkey-migration.md`, `blockchain.md`
