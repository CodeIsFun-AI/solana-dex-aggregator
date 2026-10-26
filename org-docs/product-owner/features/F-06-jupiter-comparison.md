# F-06 — Jupiter Comparison

| Field        | Value                         |
|--------------|-------------------------------|
| Epic         | E-5 Quote Check with Jupiter  |
| Requirements | FR-9, BR-4                    |
| Decisions    | PD-5                          |
| Priority     | High                          |
| Depends on   | F-04, F-05, R-01 (AS-3)       |
| Actors       | The owner                     |

## Value

The owner checks our quotes against Jupiter's. This is how the owner accepts
step 1 (BR-4).

## Behaviour

1. The owner gives one token pair and one input amount, on a web UI page or by
   an API call.
2. The tool gets our quote and Jupiter's quote for the same pair and amount.
3. Where Jupiter allows it, the tool asks Jupiter to use only the FR-1 DEXes
   and no split routes.
4. The tool shows:
   * both routes and both output amounts;
   * the difference in percent, against Jupiter's output. Example: ours 99,
     Jupiter 100 gives -1 %. A plus means our output is higher;
   * which limits Jupiter applied: FR-1 DEXes only, no split routes (PD-5).
5. There is no pass or fail. The owner judges the result.

## Error and Edge Cases

* **Jupiter does not answer or gives an error:** the tool still shows our
  quote and says that Jupiter's quote is not available (PD-5).
* **Our quote is refused:** the tool shows our reason (an F-04 error case)
  next to Jupiter's quote.

## Acceptance Criteria

1. On the web UI page and through the API, the owner compares one pair and one
   amount.
2. The result shows both routes, both output amounts, and the difference in
   percent, with the sign as in the example.
3. The result says which limits Jupiter applied.
4. The result has no pass or fail verdict.
5. When Jupiter fails, our quote is shown with a clear "Jupiter quote not
   available" message.
6. When our quote is refused, our reason is shown with Jupiter's quote.
7. The web UI page and the API give the same result for the same request.
8. Automated tests cover criteria 2, 5, and 6, with Jupiter's answers faked.
