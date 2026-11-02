"""Makes vectors.csv for the Raydium CPMM swap math.

The formula is `CurveCalculator::swap_base_input` of `raydium-io/raydium-cp-swap`
(programs/cp-swap/src/curve/calculator.rs, fees.rs, states/pool.rs), written here again in plain Python integers:
  creator fee on input  (creator_fee_on 0, or 1 with token 0 in, or 2 with token 1 in):
      inLess = in - ceil(in * (trade + creator) / 1e6);  out = inLess * reserveOut // (reserveIn + inLess)
  creator fee on output (the other cases):
      inLess = in - ceil(in * trade / 1e6);  swapped = inLess * reserveOut // (reserveIn + inLess)
      out = swapped - ceil(swapped * creator / 1e6)
  The creator rate is 0 when enable_creator_fee is false.
Reserves of the real pools: vault amount (u64 at byte 64 of the token account) minus protocol, fund, and creator
fees owed (PoolState bytes 341/349 protocol, 357/365 fund, 397/405 creator). Trade rate: AmmConfig byte 12,
creator rate: AmmConfig byte 108. Run: python3 -I make_vectors.py > vectors.csv
"""
import base64
import os

FIXTURES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../src/test/resources/fixtures")
DEN = 1_000_000


def load(name):
    lines = [l for l in open(f"{FIXTURES}/raydium-cpmm-{name}.b64").read().splitlines() if l and not l.startswith("#")]
    return base64.b64decode("".join(lines))


def u64(data, offset):
    return int.from_bytes(data[offset:offset + 8], "little")


def ceil_fee(amount, rate):
    return (amount * rate + DEN - 1) // DEN


def swap(r_in, r_out, trade, creator, mode, enabled, zero_for_one, amount):
    creator = creator if enabled else 0
    on_input = mode == 0 or (mode == 1 and zero_for_one) or (mode == 2 and not zero_for_one)
    if on_input:
        less = amount - ceil_fee(amount, trade + creator)
        return less * r_out // (r_in + less)
    less = amount - ceil_fee(amount, trade)
    swapped = less * r_out // (r_in + less)
    return swapped - ceil_fee(swapped, creator)


cases = []
for pool in ("sol-useless", "sol-ego"):
    p = load(f"{pool}-pool")
    c = load(f"{pool}-config")
    r0 = u64(load(f"{pool}-vault0"), 64) - u64(p, 341) - u64(p, 357) - u64(p, 397)
    r1 = u64(load(f"{pool}-vault1"), 64) - u64(p, 349) - u64(p, 365) - u64(p, 405)
    cases.append((pool, r0, r1, u64(c, 12), u64(c, 108), p[389], p[390]))
# Synthetic reserve sets: the creator fee modes are switched on, as no real pool of the fixtures has it on.
cases.append(("synthetic-both-token", 1_000_000_000, 150_000_000, 2500, 500, 0, 1))
cases.append(("synthetic-only-token-0", 1_000_000_000, 150_000_000, 2500, 500, 1, 1))
cases.append(("synthetic-only-token-1", 1_000_000_000, 150_000_000, 2500, 500, 2, 1))
cases.append(("synthetic-creator-off", 1_000_000_000, 150_000_000, 2500, 500, 1, 0))
cases.append(("synthetic-huge", 10**15, 10**13, 10000, 0, 0, 0))

print("name,reserve0,reserve1,tradeFeeRate,creatorFeeRate,creatorFeeOn,enableCreatorFee,direction,amountIn,amountOut")
for name, r0, r1, trade, creator, mode, enabled in cases:
    for direction in ("zero_to_one", "one_to_zero"):
        z = direction == "zero_to_one"
        r_in, r_out = (r0, r1) if z else (r1, r0)
        for amount in (1, 7, 10_000, r_in // 1000, r_in // 10, r_in * 5):
            if amount < 1:
                continue
            out = swap(r_in, r_out, trade, creator, mode, enabled, z, amount)
            print(f"{name},{r0},{r1},{trade},{creator},{mode},{enabled},{direction},{amount},{out}")
