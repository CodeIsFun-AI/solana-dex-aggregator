# F-02 — Pool Indexing

| Field        | Value                         |
|--------------|-------------------------------|
| Epic         | E-2 Pool Indexing             |
| Requirements | FR-1, FR-4, NFR-2, NFR-5, FX-5, FX-15 |
| Decisions    | PD-9, PD-10, PD-17            |
| Priority     | High                          |
| Depends on   | F-01                          |
| Actors       | The owner (sets the limits); the service |

## Value

The service keeps the current state of every pool that can give a useful
route. Quotes use this data.

## Behaviour

1. The service finds the pools of the FR-1 DEXes on Solana mainnet-beta.
2. It indexes every pool whose liquidity is above the limit (FR-4, default
   10,000 USD), whatever its tokens are. A token with no US dollar price
   counts as 0 USD in the liquidity (PD-17). So a pool where no token has a
   price is never indexed. Example: a pool with 6,000 USD of SOL and 1 million
   of a token with no price counts as 6,000 USD.
3. It keeps the data of each indexed pool within the freshness limit (NFR-2,
   default 10 seconds).
4. The set of indexed pools follows the chain while the service runs: a new
   pool above the limit is added, and a pool that falls below the limit is
   removed.

## Error and Edge Cases

* **A pool falls below the limit:** it is no longer indexed, so quotes do not
  use it.
* **Chain data is late:** the pool data gets old. F-04 does not use old pool
  data (FR-6).
* **Token prices:** the service uses them only for the limit. No API call and
  no web UI page shows them (FX-5).
* **After a restart:** pool data is old until the service reads it again, so
  quotes say "data too old" for a short time (PD-10). The Tech Lead states in
  the architecture how long this takes at most.

## Acceptance Criteria

1. Pools of all five FR-1 DEXes are indexed: Raydium AMM v4, Raydium CLMM,
   Raydium CPMM, Orca Whirlpools, Meteora DLMM.
2. Every indexed pool has liquidity above the limit. Pools below the limit are
   not indexed.
3. The owner changes the liquidity limit and the freshness limit in the
   settings, with no code change and no new build. After a restart, the
   indexed pools and the freshness follow the new values (PD-9).
4. A new pool above the limit, and a pool that falls below the limit, are
   added or removed while the service runs, with no restart. The Tech Lead
   states in the architecture how long this takes at most.
5. While at least one provider works, the data of indexed pools stays within
   the freshness limit (see risk AS-2 in the product plan).
6. No API call and no web UI page shows token prices.
7. A token with no price counts as 0 USD. A pool where no token has a price
   is not indexed (PD-17).
8. Automated tests cover the limit (above, below, and a pool that crosses it),
   tokens with no price, and old data.
