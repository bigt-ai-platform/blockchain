# Validator keys as password-protected files (pass)

Validator seeds (and bridge issuance keys) are currently plaintext in
`*.env` files, operator shells, and container env on both prod hosts
(`docker inspect` prints them). This doc specifies the migration to
password-protected keystore files: what it protects against, the format,
server loading, tooling, deploy-script support, and the rollout.

## 1. Threat model (read first — scope is deliberate)

Two secrets, never conflated:

- **Inside the file:** the validator seed (key material).
- **Password for the file:** a separate, independent secret. Never the seed
  itself (circular and pointless).

What this fixes:

- At-rest theft: stolen disk, backups, snapshots, decommissioned hardware.
- Single-sided leaks: workstation copy, git accident, log/ticket paste of
  *either* side alone is useless without the other.
- Accidental exposure surface: no seed in shell history, process env, or
  `docker inspect` output.

What this does **not** fix:

- Host-root compromise (reads the mounted files and process memory).
- JVM heap / core dumps (the key is decrypted in memory at runtime).
- Both sides leaking together.

The end state that survives host-root is a **remote signer** (key off the
node; node requests signatures over mutually-authenticated TLS, slashing
protection enforced inside the signer) — a separate, larger project. This
doc is at-rest hygiene, not HSM-grade security. Do not claim more.

## 2. Keystore format (v1)

One JSON file per validator, `validator-keystore.json`:

```json
{
  "version": 1,
  "keyType": "PQ-SEED",
  "pubkey": "<hex ML-DSA pubkey, PLAINTEXT>",
  "address": "<base58, PLAINTEXT>",
  "kdf": { "name": "scrypt", "salt": "<hex>", "n": 32768, "r": 8, "p": 1 },
  "cipher": { "name": "aes-256-cbc", "iv": "<hex>" },
  "data": "<hex: AES-256-CBC(scrypt(password) -> raw seed bytes)>"
}
```

Notes:

- `pubkey`/`address` are plaintext on purpose: the loader re-derives the
  pubkey after decryption and compares — deterministic wrong-password
  detection (AES-CBC has no integrity tag; padding alone is not a reliable
  check). They also let monitoring/whistleblower paths read the identity
  without the password.
- `data` holds the raw seed bytes (32-byte ML-DSA or 64-byte dual), the
  same bytes `PQKey.fromPrivateKeyHex` accepts as hex.
- KDF/cipher parameters travel in the file; the loader must honor them, not
  assume defaults (forward-compatible with stronger params later).
- Implemented in `net.bigtangle.crypto.ValidatorKeyStore` (bigtangle-core):
  `write(Path, byte[] seed, char[] password)` / `read(Path, char[]
  password)` (throws on wrong password / tampered pubkey). Password
  `char[]` is zeroed after use.

## 3. Server loading

New Spring properties (env names via relaxed binding):

| Property | Env | Contents |
|---|---|---|
| `pos.validatorKeyFile` | `POS_VALIDATORKEYFILE` | container path, e.g. `/validator-keystore.json` |
| `pos.validatorKeyPasswordFile` | `POS_VALIDATORKEYPASSWORDFILE` | container path, e.g. `/validator-keystore.pass` |

`ValidatorDutyService.init()`:

- File set → read password file (UTF-8, trimmed), `ValidatorKeyStore.read`,
  `PQKey.fromPrivateKeyHex`, install. Any failure → duty key stays null and
  the node logs (fail toward non-validating, never toward a wrong key).
- File unset → existing `pos.validatorKey` hex path, unchanged.

`StakeService.localReporterPubkey()` (whistleblower identity) needs only the
**pubkey**: when `pos.validatorKeyFile` is set it reads the plaintext
`pubkey` field from the envelope — no password, no second decryption, no
new dependency edge (it cannot autowire the duty service; the duty service
already autowires stake). Hex path unchanged as fallback.

File mode wins over hex when both are configured (log which source won).

## 4. Tooling (`ValidatorKeyTool`)

```bash
java -cp <exec.jar> net.bigtangle.tools.ValidatorKeyTool generate
  # unchanged: prints POS_VALIDATOR_KEY / VALIDATOR_PUBKEY / PUBKEY_HASH / ADDRESS

java -cp <exec.jar> net.bigtangle.tools.ValidatorKeyTool encrypt <seedHex> <outFile>
  # password via console prompt, or VALIDATOR_KEYSTORE_PASSWORD_FILE env
  # (a file path — never pass the password as a CLI arg). Prints the
  # plaintext pubkey/address for the ceremony record; never the seed.

java -cp <exec.jar> net.bigtangle.tools.ValidatorKeyTool check <keystoreFile>
  # password via prompt/file; verifies decryption + pubkey match, prints
  # pubkey/address. Use before every deploy (wrong-password files must never
  # reach a host — a node with an undecryptable keystore comes back
  # keyless).
```

## 5. Deploy scripts (`prod*.sh`)

Per-node files (keys differ per node — never one file for all):

- `POS_VALIDATOR_KEYFILES` (CSV parallel to `*_HOSTS`, local keystore paths)
  and `POS_VALIDATOR_KEY_PASSWORD_FILES` (CSV, local password files);
  singular `POS_VALIDATOR_KEYFILE` / `POS_VALIDATOR_KEY_PASSWORD_FILE`
  apply to all nodes when set.
- Staged per host to `/data/<container>-keystore.json` and
  `/data/<container>-keystore.pass` (per-container names — co-located nodes
  must never share one path; `chown 10001:10001`, `chmod 400` — the
  container UID; host root can still read them, which is the documented
  boundary), mounted read-only at `/validator-keystore.json` and
  `/validator-keystore.pass`, with `-e POS_VALIDATORKEYFILE=…` /
  `-e POS_VALIDATORKEYPASSWORDFILE=…`.
- `start_one` (all three scripts) implements the full precedence, so
  deploy, resync and rolling upgrade share one construction path:
  1. explicit file env (staged fresh) →
  2. reuse of the live container's mounts at those fixed destinations
     (secretless rolling upgrade for file mode too) →
  3. hex path exactly as today (with the existing live-env inheritance).
  File mode wins over hex when both resolve. Fresh `up` with no live
  container and no file env behaves as today (explicit hex or keyless).
- `upgrade.sh` duty proof accepts file continuity: env keys, live
  `POS_VALIDATOR_KEY`, **or** live `POS_VALIDATORKEYFILE` — else refuse.
- Genesis-CSV staging is the pattern to copy (`ensure_genesis`); key
  password files additionally get the 400/chown treatment (the CSV is
  public distribution data and stays 644).

Same treatment applies to `BRIDGE_ISSUANCE_PRIKEY` later (also a signing
key); out of scope for the first rollout.

## 6. Migration (per validator, one node at a time)

1. Offline/air-gapped: `encrypt` each existing seed → keystore; `check`
   each file; confirm the printed pubkey equals the `VALIDATOR_PUBKEY`
   already in the corresponding `.env` (self-consistency, same standard as
   `initprodtest.sh`).
2. Record pubkeys/addresses only (public). Store passwords in KeePass
   (`Database.kdbx`), never next to the files.
3. Rolling deploy per chain with `up-one` (or `upgrade.sh` once file-aware):
   explicit file env, verify attestations/proposals resume on the node,
   verify the hex env is gone from the new container
   (`docker inspect` shows `POS_VALIDATORKEYFILE`, no `POS_VALIDATOR_KEY`),
   then next node.
4. Retire: delete the plaintext seeds from the workstation (keep the
   KeePass backup + one offline copy). Verify no `POS_VALIDATOR_KEY` with a
   value remains in any live container env.
5. Keep `Database.kdbx` as the offline disaster-recovery copy (needs its
   master password) — it must hold the keystore passwords (and, sealed
   separately, the original seeds until the operator is confident).

## 7. Operational rules

- Passwords travel via KeePass/manual step or 400-perm files — never CLI
  args, never chat/tickets, never next to the keystore they open.
- `check` every keystore before it touches a host.
- Rotation = new file + explicit-env restart + verify + retire old (same
  shape as §6 step 3).
- Slashing protection is unaffected: it keys off slot records in the DB
  (`ValidatorDutyService` duty state), and key continuity per node is
  preserved by the rolling procedure — never swap two validators' files.
