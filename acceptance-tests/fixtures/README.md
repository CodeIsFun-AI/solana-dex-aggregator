# Acceptance fixtures for indexing

`indexing.json` is the account snapshot that the fake Solana RPC servers load for the `acceptance` profile
(`technical-standards.md` 10). The format is the one of the fake server (`architecture.md` 4.4):
`{"slot": <start slot>, "epoch": <epoch>, "accounts": [{"pubkey", "owner", "lamports", "executable", "data"}]}`.

Start a fake with it:

```bash
./gradlew :test-support:fake-rpc:run --args='--port 18001 --ws-port 18101 --snapshot acceptance-tests/fixtures/indexing.json'
```

The `acceptance` profile starts three providers (`free-1`, `free-2`, `paid`), so QA starts this fake three times on
the ports of the profile.

## Source and slot

* The real accounts are copied from the adapter fixtures in `solana-dex/src/test/resources/fixtures/`. Each of those
  files names its mainnet address, its owner, and the slot it was read at in its first comment lines. The real
  slots are 464,570,186 to 464,681,249.
* The snapshot starts at slot **464,700,000**, just above the real slots, with epoch **700**.
* The Clock sysvar account holds slot 464,700,000, epoch 700, and the chain time **1,795,000,000** (2026-11-24), so
  every pool is open.
* The fake server adds 1 to the slot when slot ticks are on (`POST /admin/slot-ticks`, `{"intervalMs": 400}`); the
  Clock sysvar stays at its start value.

## The pools

All amounts are the real mainnet amounts unless a line says otherwise. The limit is 10,000 USD
(`dexagg.indexing.liquidity-limit-usd`). The SOL price comes from the Raydium AMM v4 SOL/USDC pool, about 93 USD.

| DEX | Pool | Tokens | Above or below the limit | Why it is here |
|-----|------|--------|--------------------------|----------------|
| Raydium AMM v4 | `58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2` | SOL / USDC | Above (about 10 million USD) | The anchor pool: it gives SOL its USD price. Its vaults come from `getTokenAccountsByOwner`. |
| Raydium CPMM | `HKRn6cDo5ACgWYY4N52ScCNzziAMSgS5YaEfwsBu4nu3` | SOL / EGO | Above (about 645,000 USD) | EGO has no price while the first indexed set is computed: the first pass does not read the EGO vault, so the EGO side counts 0 USD (PD-17). The pool is indexed because of SOL. EGO gets a price a few seconds later: the catch-up read reads its vault, and the next price round (every 2 s) uses the SOL/EGO pool. |
| Raydium CPMM | `Q2sPHPdUWFMg7M7wwrQKLrn619cAucfRsmhVJffodSp` | SOL / USELESS | Below (about 4,700 USD) | A pool below the limit: it must not be indexed. The two vault amounts are lowered to 50 SOL and 1,000 USELESS for this. USELESS never gets a price, because its only pool is never indexed and its vault is never read. |
| Raydium CLMM | `8sLbNZoA1cfnvMJLPfp98ZLAnFSYCFApfJKMbiXNLwxj` | SOL / USDC | Above (about 450,000 USD) | A concentrated pool with its live accounts: vaults, AmmConfig, bitmap extension, and seven tick arrays. |
| Orca Whirlpools | `Czfq3xZZDmsdGdUyrNLtRhGc47cXcZtLG4crryfu44zE` | SOL / USDC | Above (about 25 million USD) | A concentrated pool with its live accounts: vaults and nine tick arrays. |
| Meteora DLMM | `BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y` | SOL / USDC | Above (about 3 million USD) | A concentrated pool with its live accounts: reserves, bitmap extension, and seven bin arrays. |
| Raydium CPMM | `BCrsW6xuEeoizZzzv5TQRz1QwcVuuMmdNFeAn2WjKKjS` | SOL / USDC (a second token with the symbol USDC) | Above (about 465,000 USD) | Two tokens with the same symbol: this pool holds a token whose symbol is also `USDC`, so a symbol search returns both. |
| Raydium CPMM | `HVJVKe2QKMAYmYsBPEvKpTRNtATTsgLzLNwcnCrxoUss` | SOL / PYUSD | Above (about 465,000 USD) | A token with a transfer fee: PYUSD is a Token-2022 mint whose `TransferFeeConfig` takes 100 basis points (1 %), at most 10,000,000 units (10 PYUSD, 6 decimals), from epoch 605. At epoch 700 that fee is active, so a quote whose output or input is PYUSD loses 1 % to the fee. The fee values are made for this snapshot (see below). |

## Accounts made for this snapshot

These accounts are made for this snapshot, or changed from their mainnet data:

* The SOL mint, the EGO mint, the USELESS mint, and the second USDC mint. EGO, USELESS, and the second USDC have a
  Metaplex metadata account (symbols `EGO`, `USELESS`, `USDC`). SOL has no metadata account in this snapshot, so the
  API shows SOL with an empty symbol and `query=SOL` finds nothing: use the SOL mint address
  `So11111111111111111111111111111111111111112`. The USDC mint and its metadata are real fixtures. The PYUSD mint is
  the real mint, but its transfer fee values are made for this snapshot (next lines).
* The `TransferFeeConfig` of the PYUSD mint: the real mint has a fee of 0, which QA could not test. This snapshot
  gives it 100 basis points and a maximum of 10,000,000 units (10 PYUSD), with epoch 605 for both the older and the
  newer fee, so the fee is active at epoch 700. The rest of the PYUSD mint data is real.
* The two extra Raydium CPMM pools (`BCrsW6...` and `HVJVKe...`): their pool accounts are copies of the real SOL/EGO
  CPMM pool with other vault addresses and, for the PYUSD pool, the PYUSD mint. Their vault token accounts are made
  here, with the CPMM vault authority as the owner so that `getTokenAccountsByOwner` finds the SOL vaults. The PYUSD
  vault `4ieVmCFv...` is owned by the Token-2022 program, as on mainnet for the vault of a Token-2022 mint; its data
  is unchanged.
* The Clock sysvar account.
* The lowered amounts of the SOL/USELESS vaults, named above.

Everything else (the five real pools, their vaults, their live accounts, the USDC mint and metadata, and the PYUSD
mint apart from its fee values named above) is the mainnet data of the adapter fixtures, unchanged.
