# Devnet Setup Tool

A small tool that makes the test tokens and test pools on Solana devnet for the
Solana DEX aggregator. It is not part of the service: it is its own npm project
in this folder, and no module of the service uses it (ADR-021,
`architecture.md` 13.7).

The tool has a key of its own, only for devnet. The service never reads that
key.

## What the tool does now

This version of the tool makes the test tokens of a set:

* it makes the key at its first run, prints the key's public address and the
  next steps, and stops;
* it reads the key, reads the result file `sets.json` and checks every record of
  every set first, chooses the set, checks every saved account of the set on
  devnet, lists what is missing, and checks that the key has enough devnet SOL
  for it. A record that breaks a rule of `architecture.md` 13.7.5 stops the run
  before it chooses a set or makes a chain call, and it changes no file;
* it makes the missing parts of each of the 6 test tokens, in order: the mint
  (6 decimals, the key as mint authority, no freeze authority), the Metaplex
  metadata account (`DEXAGG Test Token N`, symbol `TST1` to `TST6`, empty URI),
  and the supply of 1,000,000,000 tokens in the key's token account. It saves
  each address in `sets.json` as soon as it exists, and it skips what exists;
* it decides the supply by the mint's supply, not by the amount in the key's
  token account. When the mint's supply is less than 1,000,000,000 tokens, the
  run mints only the difference into the key's token account. Pools and stock
  take tokens out of that account, so a run after them mints nothing and no
  supply changes;
* after making a metadata account, it reads the symbol back by the rule of
  `architecture.md` 6.2. If the symbol does not come back, it stops and makes
  no more tokens (PD-13);
* it makes the three Raydium test pools with about 1,000,000 of each token at
  price 1: pool 1 on Raydium AMM v4 with its own OpenBook market, pool 2 on
  Raydium CPMM (`AmmConfig` index 0), and pool 4 on Raydium CLMM (`AmmConfig`
  index 0) with its position (ticks -1,200 to 1,200). It skips a pool that
  exists, makes the missing position of an existing CLMM pool, and never
  refills a pool (PD-38). A CPMM pool account is a PDA, so a run that stopped
  before it saved the record finds the pool on devnet and records it.

The Orca and Meteora pools (3 and 5), and the stock, come in later tasks of the
same feature.

## What the machine needs

* Node.js 22.12 or newer, and npm
* HTTPS access to a devnet RPC address

No Docker, no `sudo`, no Solana command line tools.

## Install and run

```text
cd devnet-setup
npm ci
npm run setup -- [options]
```

## Options

| Option               | Meaning                                                                 |
|----------------------|-------------------------------------------------------------------------|
| `--wallet <address>` | Send the stock of the test tokens to this devnet wallet.                |
| `--set <n>`          | Work on set n. Without it: set 1, made when no set exists.              |
| `--new-set`          | Make the next set and work on it. Not together with `--set`.            |
| `--rpc <url>`        | Devnet HTTP address. Default `https://api.devnet.solana.com`.           |

A wrong option or value stops the run before any chain call. The message names
the option. The exit code is 0 when the run ends as planned, also the first run
that only makes the key, and 1 for every other stop.

## Files

The key and the result file live outside the repository, in `~/.dexagg-devnet/`
or in the folder of `DEXAGG_DEVNET_HOME`. A folder inside the repository stops
the run, because the key must never go into git.

| File             | What it is                                                                |
|------------------|---------------------------------------------------------------------------|
| `devnet-key.json` | The keypair of the tool: the 64 bytes as a JSON list of numbers. Folder mode 700, file mode 600. |
| `sets.json`      | Every test set the tool made, with the address of each account. A run only adds. Every run checks the whole file first, before it chooses a set or calls the chain, and leaves it as it is when a record is wrong. |
| `run.lock`       | One run at a time. The run ID, the start time, and the lock time. A working run renews it every 30 seconds. A lock not renewed for 5 minutes is taken over. |

The secret part of the key is never printed, logged, or sent. Only the public
address is shown.

## The owner's part

The steps of the owner for step 2 (`architecture.md` 13.7.8):

1. Create the empty database `dexagg_devnet`.
2. Run `npm run setup` in `devnet-setup/`. The tool makes the key and prints its
   public address.
3. Get 10 devnet SOL for that address at <https://faucet.solana.com>, in two
   requests of 5 SOL.
4. Run `npm run setup -- --wallet <a devnet wallet of the owner>`. The tool makes
   the test set and sends the stock to that wallet.
5. Copy `application-devnet.example.yml` to `application-devnet.yml`, put the
   anchor mint in `dexagg.pricing.usd-anchor-mints`, and start the service with
   the profile `devnet`.

The owner, the Developer, and QA run as the user `dev` and share the same key
folder, so `DEXAGG_DEVNET_HOME` is not needed.

## Messages

| Case                                     | The message holds                                                                                     |
|------------------------------------------|-------------------------------------------------------------------------------------------------------|
| First run: the key is made                | The public address, that the key is only for devnet, and the next steps (faucet, then `--wallet`).    |
| Too little devnet SOL                     | The public address, the balance, the SOL needed, the faucet address, and that what was made is kept.  |
| Another run holds the lock                | The lock file path, the lock time, and that a lock is taken over when it was not renewed for 5 minutes. |
| The run lost its lock                     | The lock file path, that another run took it over or the file is gone, that this run stopped and saved nothing more, and to run again after the other run ends. |
| Result file not valid                     | The file path; the first wrong place (the set, the record, and the field) and the rule it breaks, or that the file is not JSON; that the run made nothing and did not change the file; to fix it or put back a good copy, because a run without the file makes a new set 1 with new addresses. |
| A saved account is gone                   | The set number, the account, and that a new set is needed (`--new-set`).                              |
| A chain call failed after every try       | The step that failed, and that a later run goes on from there.                                        |
| End of a run on a complete set            | The set, the anchor token and its mint, every token and pool, the stock, the result file, and the anchor setting of `application-devnet.yml`. |

## Develop

```text
npm ci
npm run build   # type check
npm test        # Vitest, with a fake chain and a temporary key folder
```

No automated test calls devnet. Every chain call goes through `src/chain.ts`,
and the tests replace it with a fake chain. The balances and amounts are whole
numbers of lamports (`bigint`), never JavaScript numbers.

The test of a real devnet run is a manual check. A task that names it runs
`npm run setup` twice and writes the addresses into its report.