# F-05 — Quote Web UI

| Field        | Value                         |
|--------------|-------------------------------|
| Epic         | E-4 Quote Web UI              |
| Requirements | FR-8, FR-17, FX-7             |
| Decisions    | PD-4, PD-13, PD-14            |
| Priority     | High                          |
| Depends on   | F-03, F-04                    |
| Actors       | The user (the owner or an internal user) |

## Value

The owner gets quotes without writing API calls. This is the main way the owner
uses step 1.

## Behaviour

1. The user picks the input token and the output token with the token search
   of F-03.
2. The user types the input amount in token units, for example 1.5 SOL (PD-4).
3. The user asks for a quote.
4. The page shows the route (for each hop: the DEX and the tokens in and out),
   the output amount in token units, and the age of the oldest pool data.

## Error and Edge Cases

* Every error case of F-04 is shown on the page as its clear message. The page
  does not show a route or an amount then.
* An amount with more decimal places than the token allows gets the "Amount
  not valid" message (PD-14).
* A token with no symbol is shown by its mint, in the token search and in the
  route (PD-13).
* There is no wallet connection and no swap button (FX-7).

## Acceptance Criteria

1. The user picks both tokens by symbol or by address, as in F-03.
2. The user types an amount in token units, and the quote uses that amount.
3. The page shows the same route, output amount, and data age as the REST API
   gives for the same request.
4. Each F-04 error case shows its own clear message on the page.
5. The page has no wallet connection and no swap action.
6. Automated tests cover a successful quote and each error case.
