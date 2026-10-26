# F-07 — RPC Provider Statistics

| Field        | Value                         |
|--------------|-------------------------------|
| Epic         | E-1 Chain Data Access         |
| Requirements | FR-11, FX-12, FX-16           |
| Decisions    | PD-9, PD-16                   |
| Priority     | Medium                        |
| Depends on   | F-01, F-05                    |
| Actors       | The owner                     |

## Value

The owner sees how each RPC provider behaves, and can choose better providers.

## Behaviour

1. For each provider, the service counts:
   * the number of requests and the number of errors;
   * the response time at the 80th, 90th, 95th, and 99th percentile. Example:
     a 95th percentile of 200 ms means 95 of 100 requests took 200 ms or less;
   * the data delay: how far its newest data is behind the newest data from
     all providers, in seconds (FR-11).
2. The numbers are counted from the start of the service. After a restart they
   start again from zero.
3. The owner sees the numbers in the API and on a web UI page.
4. There is no RPC credit count (FX-16) and no budget check (FX-12).

## Error and Edge Cases

* **A provider fails:** its error count goes up, and the page still shows it.
* **A provider was never used**, for example the paid backup: it is shown with
  zero for every number, and its data delay is "not known" (PD-16). As soon
  as it gives data once, its data delay is a number.

## Acceptance Criteria

1. Each set provider is shown with its requests, errors, the four response
   time percentiles, and its data delay.
2. The provider with the newest data shows a data delay of 0 seconds.
3. When a provider fails (as in F-01), its error count goes up.
4. After a restart, all numbers start from zero.
5. The API and the web UI page show the same numbers.
6. No credit count is shown.
7. A provider that has given no data since the start shows its data delay as
   "not known", and zero for the other numbers (PD-16).
8. Automated tests cover the counts, the percentiles, the data delay (also
   "not known"), and the restart.
