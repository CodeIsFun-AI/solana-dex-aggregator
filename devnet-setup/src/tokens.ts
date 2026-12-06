/**
 * The token step of a setup run (architecture.md 13.7.4, 13.7.5).
 *
 * It makes the missing parts of each test token, in order: the mint, then the
 * Metaplex metadata account, then the supply in the key's token account. What
 * exists is skipped. After each part the token record is saved, so a run that
 * stops keeps what it made and a later run goes on from there.
 *
 * The supply counts as made when the mint's supply is 1,000,000,000 tokens or
 * more (13.7.5). The amount in the key's token account decides nothing: pools
 * and stock take tokens out of it, and a later run must not mint them again.
 *
 * The symbol is read back from the new metadata account with the 6.2 rule
 * before the next token is made. If the Metaplex program does not give the
 * symbol, the run stops: no token is made without its symbol (PD-13).
 */

import type { Chain } from './chain.js';
import { ChainError } from './errors.js';
import {
  TEST_TOKEN_DECIMALS,
  TEST_TOKEN_SUPPLY,
  TEST_TOKEN_SYMBOLS,
  tokenName,
} from './plan.js';
import type { SetRecord, TokenRecord } from './result-file.js';

/** What the token step needs from the run. */
export interface TokenStepDeps {
  readonly chain: Chain;
  /** The setup key's public address: the mint authority and the token account owner. */
  readonly authority: string;
  /** Saves the token record after each part that made something (13.7.5). */
  readonly save: (record: TokenRecord) => void;
}

/**
 * Makes the missing parts of every test token, in the plan order, and returns
 * the set with the records it made.
 *
 * @throws {ChainError} a chain call failed, or the metadata of a new token does
 * not read back with its symbol.
 */
export async function makeMissingTokens(set: SetRecord, deps: TokenStepDeps): Promise<SetRecord> {
  const tokens = [...set.tokens];
  let current = set;

  const save = (record: TokenRecord): void => {
    const index = tokens.findIndex((token) => token.symbol === record.symbol);
    if (index === -1) {
      tokens.push(record);
    } else {
      tokens[index] = record;
    }
    current = { ...current, tokens: [...tokens] };
    deps.save(record);
  };

  for (const symbol of TEST_TOKEN_SYMBOLS) {
    let record: TokenRecord | null = tokens.find((token) => token.symbol === symbol) ?? null;

    // 1. The mint (13.7.4: 6 decimals, the key as mint authority, no freeze authority).
    if (record === null) {
      const mint = await deps.chain.createMint(TEST_TOKEN_DECIMALS, deps.authority);
      record = { symbol, mint, metadataAccount: null };
      save(record);
    }
    const mint = record.mint;

    // 2. The Metaplex metadata account (13.7.4, 6.2). An account that already
    //    exists is reused, so a stop after the program made it loses nothing.
    if (record.metadataAccount === null) {
      let metadataAccount: string;
      const existing = await deps.chain.getMetadataAccount(mint);
      if (existing !== null) {
        metadataAccount = existing.address;
        assertSymbol(existing.address, symbol, existing.symbol);
      } else {
        metadataAccount = await deps.chain.createMetadata(mint, tokenName(symbol), symbol, '');
        const readBack = await deps.chain.getMetadataAccount(mint);
        assertSymbol(metadataAccount, symbol, readBack?.symbol ?? null);
      }
      record = { ...record, metadataAccount };
      save(record);
    }

    // 3. The supply (13.7.4, 13.7.5): the mint's supply decides what is made,
    //    never the amount in the key's token account. Pools and stock take
    //    tokens out of that account, so a later run must not mint them again.
    const mintInfo = await deps.chain.getMint(mint);
    if (mintInfo === null) {
      throw new ChainError(
        `The mint ${mint} of ${symbol} is not on devnet, although the result file has it. ` +
          'Make a new set with --new-set.',
        'getMint',
      );
    }
    const missingAmount = TEST_TOKEN_SUPPLY - mintInfo.supply;
    if (missingAmount > 0n) {
      await deps.chain.mintSupply(mint, deps.authority, missingAmount);
    }
  }

  return current;
}

/** Stops when a metadata account does not read back the symbol that was written (PD-13). */
function assertSymbol(metadataAccount: string, expected: string, actual: string | null): void {
  if (actual !== expected) {
    throw new ChainError(
      `The metadata account ${metadataAccount} of ${expected} reads back the symbol ` +
        `${actual === null ? 'not at all' : `"${actual}"`}, not "${expected}". ` +
        'No more tokens are made without their symbols (PD-13).',
      'getMetadataAccount',
    );
  }
}
