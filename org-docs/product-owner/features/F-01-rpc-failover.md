# F-01 — RPC Provider Failover

| Field        | Value                         |
|--------------|-------------------------------|
| Epic         | E-1 Chain Data Access         |
| Requirements | FR-10, NFR-5, NFR-6           |
| Decisions    | PD-6, PD-9                    |
| Priority     | High                          |
| Depends on   | —                             |
| Actors       | The owner (sets the providers); the service |

## Value

An RPC provider is a company that gives access to Solana chain data. Free
providers fail often. This feature keeps chain data coming when one fails, so
quotes keep working (NFR-6).

## Behaviour

1. The owner sets a list of free providers and one paid backup provider.
2. The service reads chain data from the free providers.
3. If a free provider fails, the service uses another free provider.
4. Only if no free provider works, the service uses the paid backup.
5. When a failed provider works again, the service may use it again (PD-6).

## Error and Edge Cases

* **All providers fail:** pool data gets old, so quotes are refused with the
  "data too old" message (FR-6). The service does not stop. When a provider
  works again, quotes work again, with no restart.

## Acceptance Criteria

1. The owner adds, removes, or changes a provider in the settings, with no
   code change and no new build. The change applies after a restart (PD-9).
2. When all free providers work, the paid backup gets no requests.
3. When one free provider stops answering, quotes keep working with fresh data
   (FR-6), through another free provider.
4. When all free providers stop answering, quotes keep working through the
   paid backup.
5. When a failed free provider works again, the service uses it again without
   a restart, and the paid backup gets no new requests.
6. When all providers stop answering, the service keeps running and refuses
   quotes with the "data too old" message. When one provider works again,
   quotes work again without a restart.
7. Automated tests cover cases 3 to 6.
