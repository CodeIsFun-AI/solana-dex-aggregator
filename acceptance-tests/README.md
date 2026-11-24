# Acceptance tests

QA tests the product from the outside against fake Solana RPC providers (`technical-standards.md` 10). The test
project is Playwright with TypeScript; run it with `npx playwright test` in this folder.

## Fixtures and the `acceptance` profile

`fixtures/indexing.json` holds the account snapshot that the fakes load. `fixtures/README.md` names its source, its
slot, and what each pool is for. The `acceptance` profile in `app/src/main/resources/application-acceptance.yaml`
points the three providers at the fake ports below and uses short times.

## Start the fakes and the service by hand

Run every command from the repository root. The `acceptance` profile has three providers (`free-1`, `free-2`, and
`paid`), so start three fakes on its ports:

```bash
./gradlew :test-support:fake-rpc:run --args='--port 18001 --ws-port 18101 --snapshot acceptance-tests/fixtures/indexing.json' &
./gradlew :test-support:fake-rpc:run --args='--port 18002 --ws-port 18102 --snapshot acceptance-tests/fixtures/indexing.json' &
./gradlew :test-support:fake-rpc:run --args='--port 18003 --ws-port 18103 --snapshot acceptance-tests/fixtures/indexing.json' &
```

Turn slot ticks on in each fake, so the streams are live:

```bash
curl -sS -X POST http://127.0.0.1:18001/admin/slot-ticks -H 'Content-Type: application/json' -d '{"intervalMs":400}'
curl -sS -X POST http://127.0.0.1:18002/admin/slot-ticks -H 'Content-Type: application/json' -d '{"intervalMs":400}'
curl -sS -X POST http://127.0.0.1:18003/admin/slot-ticks -H 'Content-Type: application/json' -d '{"intervalMs":400}'
```

Start the service with the `acceptance` profile. Use an **empty throwaway database**, never the owner's database:
each run must be a very first start. Override the database values on the command line. If port 8080 is used by
something else, add `--server.port=<free port>`:

```bash
./gradlew :app:bootRun --args='--spring.profiles.active=acceptance --spring.datasource.url=jdbc:postgresql://<host>:<port>/<database> --spring.datasource.username=<user> --spring.datasource.password=<password>'
```

The indexer starts only through `main` (`startService` in `DexAggApplication.kt`, `architecture.md` 7.8). `bootRun`
and the boot jar run `main`; a plain Spring context made in a test does not start the indexer.

## Check the run

The first indexing ends within 30 seconds on these fixtures. Wait for a token, then get a quote:

```bash
curl 'http://localhost:8080/api/v1/tokens?query=USDC'
curl 'http://localhost:8080/api/v1/quote?inputMint=So11111111111111111111111111111111111111112&outputMint=EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v&amount=1000000000'
```

`query=USDC` returns two tokens with the same symbol (the real USDC and the second one in the fixtures).
`query=USELESS` returns nothing, because its pool is below the 10,000 USD limit. `query=PYUSD` returns the token
with a transfer fee; the fee values are in `fixtures/README.md`, and a quote whose output is PYUSD loses 1 % of the
output to the fee. `query=SOL` finds nothing, because the SOL mint has no metadata account in the fixtures: its
symbol is empty, so use the SOL mint address instead.

EGO has no price only while the first indexed set is computed: the first pass does not read its vault, so at that
moment the EGO side counts 0 USD. A few seconds later the catch-up read has its vault, and the next price round
(every 2 s) gives EGO a price from the SOL/EGO pool. USELESS is the only token in the fixtures that never gets a
price, and it is not indexed, because its only pool is below the 10,000 USD limit.

## The smoke test

`./gradlew :app:acceptanceSmokeTest` does all of the above by itself: it starts the three fakes, a throwaway
PostgreSQL with Testcontainers (Docker is needed), and the service through its boot jar with the `acceptance`
profile. It waits for `GET /api/v1/tokens?query=USDC`, gets a quote for SOL to USDC, and checks the pools above and
below the limit. Add `-PskipWeb` to skip the web UI build.

```bash
./gradlew :app:acceptanceSmokeTest -PskipWeb
```
