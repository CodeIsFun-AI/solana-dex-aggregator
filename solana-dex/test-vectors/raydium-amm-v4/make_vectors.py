"""Makes vectors.csv for the Raydium AMM v4 swap math.

The formula is the one of `raydium-io/raydium-amm`, `Calculator::swap_base_in` (program/src/processor.rs):
  fee      = ceil(amountIn * swapFeeNumerator / swapFeeDenominator)
  inAfter  = amountIn - fee
  out      = floor(reserveOut * inAfter / (reserveIn + inAfter))
It is written here again with plain Python integers, so the Kotlin code is checked by a second, separate code.
Reserves of the real pools come from the saved fixtures: vault amount (token account data, u64 at byte 64)
minus need_take_pnl (AmmInfo bytes 192 coin, 200 pc). Run: python3 -I make_vectors.py > vectors.csv
"""
import base64
import os

FIXTURES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../src/test/resources/fixtures")


def load(name):
    lines = [l for l in open(f"{FIXTURES}/{name}.b64").read().splitlines() if l and not l.startswith("#")]
    return base64.b64decode("".join(lines))


def u64(data, offset):
    return int.from_bytes(data[offset:offset + 8], "little")


def swap(reserve_in, reserve_out, fee_num, fee_den, amount_in):
    fee = -(-amount_in * fee_num // fee_den)
    after = amount_in - fee
    return reserve_out * after // (reserve_in + after)


print("name,coinReserve,pcReserve,feeNumerator,feeDenominator,direction,amountIn,amountOut")
cases = []
for pool in ("sol-usdc", "sol-usdt", "ray-usdc"):
    data = load(f"raydium-amm-{pool}-pool")
    coin = u64(load(f"raydium-amm-{pool}-coin-vault"), 64) - u64(data, 192)
    pc = u64(load(f"raydium-amm-{pool}-pc-vault"), 64) - u64(data, 200)
    num, den = u64(data, 176), u64(data, 184)
    cases.append((pool, coin, pc, num, den))
cases.append(("synthetic-small", 1_000_000_000, 150_000_000, 25, 10_000))
cases.append(("synthetic-fee-rounding", 1_000_000, 1_000_000, 25, 10_000))
cases.append(("synthetic-huge", 10**15, 10**13, 25, 10_000))
for name, coin, pc, num, den in cases:
    for direction in ("coin_to_pc", "pc_to_coin"):
        r_in, r_out = (coin, pc) if direction == "coin_to_pc" else (pc, coin)
        for amount in (1, 7, 10_000, r_in // 1000, r_in // 10, r_in * 5):
            if amount < 1:
                continue
            print(f"{name},{coin},{pc},{num},{den},{direction},{amount},{swap(r_in, r_out, num, den, amount)}")
