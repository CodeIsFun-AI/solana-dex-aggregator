# F-04 — Best-Route Quote in the REST API

| Field        | Value                                                   |
|--------------|---------------------------------------------------------|
| Epic         | E-3 Quotes                                              |
| Requirements | FR-2, FR-5, FR-6, FR-7, NFR-1, NFR-2, NFR-3, FX-3, FX-4  |
| Decisions    | PD-2, PD-3, PD-9, PD-10, PD-11, PD-14, PD-15            |
| Priority     | High                                                    |
| Depends on   | F-02, F-03                                              |
| Actors       | An API client (the web UI, a script of the owner)       |

## Value

This is the main product promise: for a swap, the user learns which route
gives the most output, and how much.

## Behaviour

1. The client sends an input token, an output token, and an exact input
   amount. Only exact input is offered (FX-3).
2. The service looks at routes through indexed pools with fresh data (FR-6),
   with no more hops than the hop limit (FR-5, default 3).
3. It picks the route with the most output tokens after all pool fees.
   Network fees are not counted (FX-4).
   * Some tokens (Token-2022 tokens with a "transfer fee") take a fee each
     time they move. The quote takes this fee from the output amount, and
     the best route counts it, so the output is what the user really gets
     (PD-11).
   * A route whose pools cannot take the whole input amount is not used
     (PD-15).
4. The quote shows:
   * the route: for each hop, the DEX, the pool, and the tokens in and out;
   * the input amount and the output amount;
   * the age of the oldest pool data in the route.

## Error and Edge Cases

Each case gives a clear message, and each message is different:

| Case                                                         | What the client sees     | Source |
|--------------------------------------------------------------|--------------------------|--------|
| Routes exist, but none has fresh data                        | "Data too old"           | FR-6   |
| No route connects the two tokens within the hop limit        | "No route found"         | PD-2   |
| Fresh routes exist, but none can take the whole amount       | "Not enough liquidity"   | PD-15  |
| Amount is zero, below zero, or not a number                  | "Amount not valid"       | PD-3   |
| Amount has more decimal places than the token allows         | "Amount not valid"       | PD-14  |
| Amount is larger than the token can hold                     | "Amount not valid"       | PD-14  |
| Input and output token are the same                          | "Same token"             | PD-3   |
| A token is not found                                         | "Token not found"        | F-03   |

The exact message text is free; each case must be easy to tell apart.

* **Right after a restart:** pool data is old until the service reads it
  again, so quotes get "Data too old" for a short time (PD-10).
* **Amount format:** the REST API takes amounts in the token's smallest unit,
  as a whole number (PD-14). The web UI uses token units (PD-4).

## Acceptance Criteria

1. For a test set of pools with known state, the quote picks the route with the
   most output after pool fees, and its output amount is correct. The tests
   cover 1-hop, 2-hop, and 3-hop best routes.
2. Network fees do not change the chosen route.
3. No quote has more hops than the hop limit. When the owner sets the limit to
   1, only direct pools are used. The owner changes it in the settings, with
   no code change and no new build; it applies after a restart (PD-9).
4. A pool with data older than the freshness limit is never in a route. When a
   fresh route exists, the quote uses it, even if an old pool would give more.
5. Every quote shows the age of its oldest pool data, and that age is within
   the freshness limit.
6. Each error case in the table above gives its own clear message.
7. Only exact input quotes are offered.
8. For a token with a transfer fee, the output amount is after that fee, and
   the best route is chosen with it (PD-11).
9. A route whose pools cannot take the whole amount is never chosen. When no
   fresh route can take it, the quote is refused with "Not enough liquidity"
   (PD-15).
10. On a local machine, 95 of 100 quote requests are answered in less than
    500 ms (NFR-1). The Tech Lead states the test load and the token pairs.
11. The Tech Lead and the Reviewer confirm that a new DEX or a new chain can
    be added with no change in the routing core (NFR-3).
12. Automated tests cover criteria 1 to 9.
