# ADR-005 — Route Search

| Field                | Value                                               |
|----------------------|-----------------------------------------------------|
| Status               | Accepted                                            |
| Date                 | 2026-10-27                                          |
| Related requirements | FR-2, FR-5, FR-6, NFR-1, PD-2, PD-11, PD-15, FX-3, FX-4 |
| Related tasks        | T-015                                               |

## Context

Step 1 gives one route (no split, FX-10) for an exact input amount (FX-3), with
the most output after pool fees and transfer fees (FR-2, PD-11), up to the hop
limit (FR-5, default 3), using only fresh pools (FR-6). It must answer in less
than 500 ms (NFR-1).

## Decision

* The search looks at every **simple token path** (no token twice) from the
  input token to the output token, with 1 to hop-limit hops.
* On one path, the best pool for each hop is the one that gives the most output
  for the amount that arrives at that hop. Because a pool's output grows when
  its input grows, this choice gives the best result for the path.
* The best route is the path with the most final output. Ties: fewer hops
  first, then pool addresses in text order, so the answer is always the same.
* All swap math uses whole numbers (`BigInteger` or exact `Long` math). No
  floating point.
* Refusals are found in a fixed order (`architecture.md` 5.7).
* The Developer chooses the inner algorithm (for example, path enumeration with
  saved amounts per token), as long as the result is the same as checking every
  path, and the speed budget in `architecture.md` 5.6 is met.

## Options Considered

| Option                                  | For                                  | Against                                                  |
|-----------------------------------------|--------------------------------------|----------------------------------------------------------|
| Check every simple path (chosen)        | Always the best single route; simple to test | Can be slow for big hops; fine for 3 hops            |
| Best price graph search (Dijkstra-like) | Fast                                 | Price is not linear in the amount; may miss the best route |
| Only routes through hub tokens          | Fast                                 | May miss the best route; hub list is a product choice    |

## Consequences

* Step 3 (split routes) needs a new search on top of this one, with a new ADR.
* A very high hop limit set by the owner can make quotes slow.
