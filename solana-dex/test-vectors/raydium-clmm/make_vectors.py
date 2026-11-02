"""Makes vectors.csv for the Raydium CLMM exact-input swap (plain case of ADR-017).

The math is the integer math of `raydium-io/raydium-clmm` master (programs/amm/src), written here again in plain
Python integers, so the Kotlin code is checked by separate code:
  libraries/tick_math.rs        get_sqrt_price_at_tick
  libraries/liquidity_math.rs   get_delta_amounts_for_swap, add_delta
  libraries/sqrt_price_math.rs  get_next_sqrt_price_from_input
  libraries/swap_math.rs        compute_swap (exact input, fee on input)
  instructions/swap.rs          swap_internal (the loop over ticks and tick arrays)
The fee is taken from the input, there is no dynamic fee and no limit order (all zero in the fixtures).

The pools are the saved mainnet fixtures in src/test/resources/fixtures (raydium-clmm-sol-usdc-ts1-* and
raydium-clmm-sol-usdc-ts10-*; each file names its source and slot). The tick arrays of a fixture are the one of the
current price and the next three initialized ones in each direction, so a swap that needs more gives NOT_ENOUGH.

Run: python3 -I make_vectors.py > vectors.csv   (and copy vectors.csv to src/test/resources/vectors/raydium-clmm.csv)
Columns: pool, direction (a_to_b = token 0 in, b_to_a = token 1 in), amountIn, amountOut (the gross output) or
NOT_ENOUGH, ticksCrossed (informational).
"""
import base64
import os
import sys

FIXTURES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../src/test/resources/fixtures")
DEN = 1_000_000
U64 = (1 << 64) - 1
U128 = (1 << 128) - 1
U256 = (1 << 256) - 1
Q64 = 1 << 64
MIN_TICK, MAX_TICK = -443636, 443636
MIN_SQRT, MAX_SQRT = 4295048016, 79226673521066979257578248091
FACTORS = [0xfff97272373d4000, 0xfff2e50f5f657000, 0xffe5caca7e10f000, 0xffcb9843d60f7000, 0xff973b41fa98e800,
           0xff2ea16466c9b000, 0xfe5dee046a9a3800, 0xfcbe86c7900bb000, 0xf987a7253ac65800, 0xf3392b0822bb6000,
           0xe7159475a2caf000, 0xd097f3bdfd2f2000, 0xa9f746462d9f8000, 0x70d869a156f31c00, 0x31be135f97ed3200,
           0x9aa508b5b85a500, 0x5d6af8dedc582c, 0x2216e584f5fa]


class Fail(Exception):
    """The program would fail the transaction (or the arrays read cannot take the input)."""


def sqrt_at_tick(tick):
    if not MIN_TICK <= tick <= MAX_TICK:
        raise Fail("tick out of range")
    a = abs(tick)
    ratio = 0xfffcb933bd6fb800 if a & 1 else 1 << 64
    for i, f in enumerate(FACTORS):
        if a & (2 << i):
            ratio = (ratio * f) >> 64
    return U128 // ratio if tick > 0 else ratio


def ceil_div(x, y):
    return (x + y - 1) // y


def delta_amounts(sa, sb, liq, zero_for_one):
    """Returns (in, out), or None for MaxTokenOverflow."""
    lo, hi = min(sa, sb), max(sa, sb)
    if lo <= 0:
        raise Fail("zero sqrt price")
    x = liq * (hi - lo)
    p = lo * hi
    if zero_for_one:
        amount_in, amount_out = ceil_div(x << 64, p), x >> 64
    else:
        if x + U64 > U256:
            raise Fail("overflow")
        amount_in, amount_out = (x + U64) >> 64, (x << 64) // p
    if amount_in > U64 or amount_out > U64:
        return None
    return amount_in, amount_out


def next_sqrt_from_input(sqrt, liq, amount, zero_for_one):
    if not MIN_SQRT <= sqrt < MAX_SQRT or liq <= 0:
        raise Fail("bad price or liquidity")
    if amount == 0:
        return sqrt
    if zero_for_one:
        n1 = liq << 64
        return ceil_div(n1 * sqrt, n1 + amount * sqrt)
    nxt = sqrt + (amount << 64) // liq
    if nxt > U128:
        raise Fail("overflow")
    return nxt


def compute_swap(cur, target, liq, remaining, fee_rate, zero_for_one):
    for_price = remaining * (DEN - fee_rate) // DEN
    d = delta_amounts(target, cur, liq, zero_for_one)
    reached = d is not None and for_price >= d[0]
    if reached:
        nxt, amount_in, amount_out = target, d[0], d[1]
    else:
        nxt = next_sqrt_from_input(cur, liq, for_price, zero_for_one)
        d2 = delta_amounts(nxt, cur, liq, zero_for_one)
        if d2 is None:
            raise Fail("overflow")
        amount_in, amount_out = d2
    if (nxt < target) if zero_for_one else (nxt > target):
        raise Fail("passed the target")
    if nxt != target:
        fee = remaining - amount_in
        if fee < 0:
            raise Fail("underflow")
    else:
        fee = ceil_div(amount_in * fee_rate, DEN - fee_rate)
    return nxt, amount_in, amount_out, fee


class Array:
    def __init__(self, data):
        self.start = int.from_bytes(data[40:44], "little", signed=True)
        self.ticks = []
        for i in range(60):
            b = 44 + 168 * i
            tick = int.from_bytes(data[b:b + 4], "little", signed=True)
            net = int.from_bytes(data[b + 4:b + 20], "little", signed=True)
            gross = int.from_bytes(data[b + 20:b + 36], "little")
            orders = int.from_bytes(data[b + 124:b + 132], "little") or int.from_bytes(data[b + 132:b + 140], "little")
            self.ticks.append((tick, net, gross, orders))

    def initialized(self, i):
        return self.ticks[i][2] > 0 or self.ticks[i][3] > 0


def swap(pool, amount_in, zero_for_one):
    """swap_internal for exact input. Returns (gross out, ticks crossed) or ("NOT_ENOUGH", crossed)."""
    spacing, liq, sqrt, tick = pool["spacing"], pool["liquidity"], pool["sqrt"], pool["tick"]
    per_array = 60 * spacing
    cur_start = (tick // per_array) * per_array
    arrays = sorted(pool["arrays"], key=lambda a: a.start, reverse=zero_for_one)
    # the arrays of this direction, nearest first, starting with the one of the current price if it is there
    ordered = [a for a in arrays if (a.start <= cur_start if zero_for_one else a.start >= cur_start)]
    contains_pool_tick = bool(ordered) and ordered[0].start == cur_start
    limit = MIN_SQRT + 1 if zero_for_one else MAX_SQRT - 1
    remaining, calculated, crossed, idx = amount_in, 0, 0, 0
    try:
        if not ordered:
            raise Fail("no array")
        arr = ordered[0]
        while remaining != 0 and sqrt != limit:
            nxt = None
            if arr.start == (tick // per_array) * per_array:
                off = (tick - arr.start) // spacing
                rng = range(off, -1, -1) if zero_for_one else range(off + 1, 60)
                nxt = next((i for i in rng if arr.initialized(i)), None)
            if nxt is None:
                if not contains_pool_tick:
                    contains_pool_tick = True
                else:
                    idx += 1
                    if idx >= len(ordered):
                        raise Fail("not enough")
                    arr = ordered[idx]
                rng = range(59, -1, -1) if zero_for_one else range(60)
                nxt = next((i for i in rng if arr.initialized(i)), None)
                if nxt is None:
                    raise Fail("empty array")
            t_next, net, gross, orders = arr.ticks[nxt]
            t_next = max(MIN_TICK, min(MAX_TICK, t_next))
            s_next = sqrt_at_tick(t_next)
            target = limit if ((s_next < limit) if zero_for_one else (s_next > limit)) else s_next
            if sqrt == target:
                step = (target, 0, 0, 0)
            else:
                step = compute_swap(sqrt, target, liq, remaining, pool["fee"], zero_for_one)
            remaining -= step[1] + step[3]
            if remaining < 0:
                raise Fail("underflow")
            calculated += step[2]
            if step[0] == s_next:
                if orders:
                    if remaining != 0:
                        raise Fail("limit orders")
                elif gross > 0:
                    liq = liq + (-net if zero_for_one else net)
                    if not 0 <= liq <= U128:
                        raise Fail("liquidity")
                crossed += 1
                tick = t_next - 1 if (zero_for_one and not orders) else t_next
            elif remaining != 0:
                raise Fail("stalled")
            sqrt = step[0]
        if remaining != 0:
            raise Fail("not enough")
        return calculated, crossed
    except Fail:
        return "NOT_ENOUGH", crossed


def load(name):
    lines = [l for l in open(f"{FIXTURES}/raydium-clmm-{name}.b64").read().splitlines() if l and not l.startswith("#")]
    return base64.b64decode("".join(lines))


def load_pool(prefix, array_files):
    d = load(f"{prefix}-pool")
    cfg = load(f"{prefix}-config")
    return {
        "spacing": int.from_bytes(d[235:237], "little"),
        "liquidity": int.from_bytes(d[237:253], "little"),
        "sqrt": int.from_bytes(d[253:269], "little"),
        "tick": int.from_bytes(d[269:273], "little", signed=True),
        "fee": int.from_bytes(cfg[47:51], "little"),
        "arrays": [Array(load(f"{prefix}-{f}")) for f in array_files],
    }


POOLS = {
    "sol-usdc-ts1": load_pool("sol-usdc-ts1", [f"tickarraym{n}" for n in (23640, 23700, 23760, 23940, 24000, 24060, 24120)]),
    "sol-usdc-ts10": load_pool("sol-usdc-ts10", [f"tickarraym{n}" for n in (22200, 22800, 23400, 24000, 24600, 25200, 25800)]),
}
# SOL (token 0, 9 decimals) in, and USDC (token 1, 6 decimals) in, in smallest units. From tiny to more than the
# arrays that were read can take.
AMOUNTS = {
    ("sol-usdc-ts1", "a_to_b"): [1, 7, 1_000, 250_000_000, 1_000_000_000, 5_000_000_000, 8_000_000_000, 12_000_000_000,
                                 10**18],
    ("sol-usdc-ts1", "b_to_a"): [1, 5, 1_000, 1_000_000, 200_000_000, 1_000_000_000, 1_500_000_000, 2_000_000_000, 10**18],
    ("sol-usdc-ts10", "a_to_b"): [1, 7, 1_000, 250_000_000, 1_000_000_000, 100_000_000_000, 300_000_000_000,
                                  600_000_000_000, 10**18],
    ("sol-usdc-ts10", "b_to_a"): [1, 5, 1_000, 1_000_000, 150_000_000, 20_000_000_000, 50_000_000_000, 100_000_000_000,
                                  10**18],
}


def main():
    assert sqrt_at_tick(MIN_TICK) == MIN_SQRT and sqrt_at_tick(MAX_TICK) == MAX_SQRT
    print("pool,direction,amountIn,amountOut,ticksCrossed")
    for name, pool in POOLS.items():
        for direction in ("a_to_b", "b_to_a"):
            for amount in AMOUNTS[(name, direction)]:
                out, crossed = swap(pool, amount, direction == "a_to_b")
                print(f"{name},{direction},{amount},{out},{crossed}")


if __name__ == "__main__":
    main()
