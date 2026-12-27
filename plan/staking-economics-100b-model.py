#!/usr/bin/env python3
"""Reproducible arithmetic for plan/staking-economics-100b.md.

Stdlib only. Run: python3 plan/staking-economics-100b-model.py

All BIG amounts are whole BIG (1 BIG = 1,000,000 base units, 1e6).
"""

import math

S = 100_000_000_000  # fixed total supply, BIG
SLOTS_PER_EPOCH = 8  # MainNetParams
SLOT_SECONDS = 12
EPOCH_SECONDS = SLOTS_PER_EPOCH * SLOT_SECONDS  # 96 s
EPOCHS_PER_DAY = 86400 / EPOCH_SECONDS  # 900
SECONDS_PER_YEAR = 365 * 24 * 3600
EPOCHS_PER_YEAR = SECONDS_PER_YEAR / EPOCH_SECONDS
ATTESTATIONS_PER_BEACON_CAP = 180
WITHDRAWAL_DELAY_SLOTS = 8192
WITHDRAWAL_DELAY_EPOCHS = WITHDRAWAL_DELAY_SLOTS / SLOTS_PER_EPOCH
SLASH_CORRELATION_WINDOW_EPOCHS = 64
CORRELATION_MULTIPLIER = 3


def section(title):
    print(f"\n## {title}\n")


def current_model():
    section("Current model in the tree")
    min_stake = 32_000
    max_eff = 32_000
    n_active = 64
    capacity = min_stake * n_active
    print(f"MIN_STAKE = {min_stake:,} BIG")
    print(f"MAX_EFFECTIVE_BALANCE = {max_eff:,} BIG")
    print(f"MAX_ACTIVE_VALIDATORS = {n_active}")
    print(f"max effective stake = {capacity:,} BIG = {capacity / S * 100:.6f}% of supply")
    print(f"1/3 attack cost = {capacity / 3:,.0f} BIG = {capacity / 3 / S * 100:.6f}% of supply")
    print(f"2/3 attack cost = {2 * capacity / 3:,.0f} BIG = {2 * capacity / 3 / S * 100:.6f}% of supply")
    print(f"withdrawal delay = {WITHDRAWAL_DELAY_EPOCHS:.0f} epochs = "
          f"{WITHDRAWAL_DELAY_EPOCHS * EPOCH_SECONDS / 3600:.1f} h")
    print(f"slashing correlation window = {SLASH_CORRELATION_WINDOW_EPOCHS} epochs = "
          f"{SLASH_CORRELATION_WINDOW_EPOCHS * EPOCH_SECONDS / 3600:.2f} h")
    print(f"epoch = {EPOCH_SECONDS:.0f} s, {EPOCHS_PER_DAY:.0f} epochs/day")


def candidates():
    section("Candidate active-set parameter sets (constant capacity ~32.77% of supply)")
    rows = [
        (256, 128_000_000, 4_000_000),
        (512, 64_000_000, 2_000_000),
        (1024, 32_000_000, 1_000_000),
        (2048, 16_000_000, 500_000),
        (4096, 8_000_000, 250_000),
    ]
    print("| N | min BIG | cap BIG | capacity BIG | cap % supply | avg @20B | avg @30B | attestations/slot |")
    print("|---|---|---|---|---|---|---|---|")
    for n, cap, mn in rows:
        capacity = n * cap
        print(f"| {n} | {mn:,} | {cap:,} | {capacity:,} | {capacity / S * 100:.2f}% | "
              f"{20e9 / n / 1e6:.2f}M | {30e9 / n / 1e6:.2f}M | {n / SLOTS_PER_EPOCH:.0f} |")


def assignment_overflow():
    section("Random slot-assignment overflow risk (P(X > 180) per slot, Binomial(N, 1/8))")
    slots_per_day = SLOTS_PER_EPOCH * EPOCHS_PER_DAY
    for n in (512, 768, 1024, 1280, 1440, 2048):
        num = sum(math.comb(n, i) * (1 ** i) * (7 ** (n - i)) for i in range(181, n + 1))
        p = num / (8 ** n)
        print(f"N={n}: mean={n / 8:.1f}/slot, P={p:.3e}, overflow slots/day={p * slots_per_day:.3f}")


def yield_tables():
    section("Fee revenue at sustained throughput (R = fee x TPS x seconds/year)")
    print("| TPS | 0.001 BIG | 0.01 BIG | 0.1 BIG | 0.5 BIG | 1 BIG |")
    print("|---|---|---|---|---|---|")
    for tps in (1, 10, 100, 1000):
        cells = []
        for fee in (0.001, 0.01, 0.1, 0.5, 1.0):
            r = fee * tps * SECONDS_PER_YEAR
            cells.append(f"{r / 1e9:.3f}B ({r / S * 100:.3f}%)")
        print(f"| {tps} | " + " | ".join(cells) + " |")

    section("Yield on staked share at 0.5 BIG base, fee-only")
    print("| staked share | E (BIG) | 10 TPS | 100 TPS | 1000 TPS |")
    print("|---|---|---|---|---|")
    for share in (0.05, 0.10, 0.20, 0.30, 0.32768):
        e = share * S
        cells = []
        for tps in (10, 100, 1000):
            r = 0.5 * tps * SECONDS_PER_YEAR
            cells.append(f"{r / e * 100:.2f}%")
        print(f"| {share * 100:.2f}% | {e / 1e9:.2f}B | " + " | ".join(cells) + " |")

    section("Equilibrium stake share for a 5% yield target (s* = R / (0.05 x S))")
    print("| TPS | fee 0.1 BIG | fee 0.5 BIG |")
    print("|---|---|---|")
    for tps in (1, 10, 100, 1000):
        cells = []
        for fee in (0.1, 0.5):
            r = fee * tps * SECONDS_PER_YEAR
            share = min(1.0, r / (0.05 * S))
            cells.append(f"{share * 100:.2f}% ({share * S / 1e9:.2f}B)")
        print(f"| {tps} | " + " | ".join(cells) + " |")


def fee_for_target():
    section("Base fee needed to pay a 5% yield on 30B staked (1.5B BIG/year)")
    target_budget = 0.05 * 30e9
    print("| TPS | required base fee (BIG/tx) |")
    print("|---|---|")
    for tps in (10, 100, 1000):
        print(f"| {tps} | {target_budget / (tps * SECONDS_PER_YEAR):.4f} |")


def attack_costs():
    section("Attack cost by total effective stake E")
    print("| E (BIG) | share of supply | 1/3 cost BIG | 1/3 % supply | 2/3 cost BIG | 2/3 % supply |")
    print("|---|---|---|---|---|---|")
    for e in (2_048_000, 3_150_000_000, 10_000_000_000, 20_000_000_000,
              30_000_000_000, 32_768_000_000):
        print(f"| {e:,} | {e / S * 100:.4f}% | {e / 3:,.0f} | {e / 3 / S * 100:.4f}% | "
              f"{2 * e / 3:,.0f} | {2 * e / 3 / S * 100:.4f}% |")


def reserve_need():
    section("Pre-minted reserve top-up to hold 30B staked at 5% yield (fee base 0.5 BIG)")
    need = 0.05 * 30e9
    for tps in (10, 100):
        fees = 0.5 * tps * SECONDS_PER_YEAR
        gap = max(0.0, need - fees)
        print(f"TPS={tps}: fees={fees / 1e9:.3f}B/yr, gap={gap / 1e9:.3f}B/yr, "
              f"10B reserve lasts {10e9 / gap if gap else float('inf'):.1f} years at that gap")


def wire_and_db_budget(n_active=1024, slots_per_epoch=SLOTS_PER_EPOCH):
    """Exact AttestationData.serializedSize() values and storage/write budget."""
    section("Attestation wire and storage budget at N=1024")
    fixed = 8 * 4 + 32 * 3
    pubkey = 2592       # ML-DSA-87 public key
    sig = 4627          # ML-DSA-87 signature
    randao = 32
    bridge_typical = 4627  # a second ML-DSA-87 signature in the sidecar
    bridge_max = 8192      # MAX_BRIDGE_SIGNATURE_BYTES
    frame = lambda n: 4 + n
    # framed fields: pubkey, randao commitment, randao reveal, signature, bridge sidecar
    minimal = fixed + frame(pubkey) + 4 + 4 + frame(sig) + 4
    with_randao = fixed + frame(pubkey) + frame(randao) + frame(randao) + frame(sig) + 4
    typical = fixed + frame(pubkey) + frame(randao) + frame(randao) + frame(sig) + frame(bridge_typical)
    maximum = fixed + frame(pubkey) + frame(randao) + frame(randao) + frame(sig) + frame(bridge_max)
    per_slot = n_active / slots_per_epoch
    for name, size in (("minimal (no RANDAO/bridge)", minimal),
                       ("with RANDAO, no bridge", with_randao),
                       ("with RANDAO + typical bridge sidecar", typical),
                       ("with RANDAO + max bridge sidecar", maximum)):
        epoch_bytes = size * n_active
        slot_bytes = size * per_slot
        mbps = epoch_bytes / EPOCH_SECONDS * 8 / 1e6
        print(f"{name}: {size:,} B/attestation; "
              f"{epoch_bytes / 1e6:.2f} MB/epoch; {slot_bytes / 1e6:.2f} MB/beacon; "
              f"{mbps:.2f} Mbps")
    row_bytes = 32 + pubkey + 8 + 8 + 16 + 16  # blockhash, pubkey, weight, slot, uuid, row overhead
    rows_per_day = n_active * EPOCHS_PER_DAY
    print(f"attestation_votes row ~{row_bytes:,} B (pubkey dominates); "
          f"{rows_per_day:,.0f} upserts/day; worst-case ~{rows_per_day * row_bytes / 1e9:.2f} GB/day")
    reward_txs = -(-n_active // 50)
    print(f"reward outputs: {n_active} -> {reward_txs} txs/epoch, "
          f"{reward_txs * EPOCHS_PER_DAY:,.0f} reward txs/day at 50 outputs/tx")


def bridge_committee():
    section("Bridge committee security and certificate size (stake-weighted sortition, K points)")
    n_total = 1024
    epochs_per_year = SECONDS_PER_YEAR / EPOCH_SECONDS

    def hyper_tail(k_adv, threshold, k_draw):
        num = sum(math.comb(k_adv, i) * math.comb(n_total - k_adv, k_draw - i)
                  for i in range(threshold, min(k_adv, k_draw) + 1))
        return num / math.comb(n_total, k_draw)

    def binom_tail(k_draw, threshold, p):
        return sum(math.comb(k_draw, i) * p ** i * (1 - p) ** (k_draw - i)
                   for i in range(threshold, k_draw + 1))

    print("| K points | quorum | cert KiB | adv 25% | adv 30% | adv 33% | adv 40% | 33%/yr | 40%/yr |")
    print("|---|---|---|---|---|---|---|---|---|")
    for k in (64, 80, 96, 128, 192):
        q = math.floor(2 * k / 3) + 1
        # One signer entry: ML-DSA pubkey 2592 + signature 4627 + ~12 SHA-256
        # range-proof hashes (384) + framing (24), before small header overhead.
        cert_kib = q * (2592 + 4627 + 32 * 12 + 24) / 1024
        probs = [binom_tail(k, q, p) for p in (0.25, 0.30, 1 / 3, 0.40)]
        print(f"| {k} | {q} | {cert_kib:.0f} | " +
              " | ".join(f"{p:.2e}" for p in probs) +
              f" | {probs[2] * epochs_per_year:.2e} | {probs[3] * epochs_per_year:.2e} |")
    print("(probabilities are per checkpoint, Binomial(K, adversarial stake share); "
          "without-replacement hypergeometric is slightly lower)")
    for frac in (1 / 3, 0.4):
        k_adv = int(n_total * frac)
        print(f"hypergeometric K=64 adv={frac:.1%}: P(>=43)={hyper_tail(k_adv, 43, 64):.3e}, "
              f"K=128 P(>=86)={hyper_tail(k_adv, 86, 128):.3e}")


if __name__ == "__main__":
    current_model()
    candidates()
    assignment_overflow()
    yield_tables()
    fee_for_target()
    attack_costs()
    reserve_need()
    wire_and_db_budget()
    bridge_committee()
