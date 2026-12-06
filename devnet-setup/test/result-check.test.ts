/**
 * The check of every record of `sets.json` when it is read (architecture.md
 * 13.7.5 "Reading the file", Review finding R1-2 of SOLANADEXA-92).
 */

import { writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { encodeBase58 } from '../src/base58.js';
import { Stop } from '../src/errors.js';
import { newSet, readResultFile, writeResultFile, type ResultFile } from '../src/result-file.js';
import { ADDRESS, FIXED_NOW, completeSet, removeFolder, resultFileOf, tempFolder, tokenRecord } from './harness.js';

const folders: string[] = [];

function newFolder(): string {
  const folder = tempFolder();
  folders.push(folder);
  return folder;
}

afterEach(() => {
  for (const folder of folders.splice(0)) {
    removeFolder(folder);
  }
});

/** A base58 text of 64 bytes: a transaction signature. */
const SIGNATURE = encodeBase58(new Uint8Array(64).fill(7));

function stockRecord(): { wallet: string; at: string; signature: string } {
  return { wallet: ADDRESS.token1, at: new Date(FIXED_NOW).toISOString(), signature: SIGNATURE };
}

/** A plain copy of a value, so a test can change one place. */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
function copy<T>(value: T): any {
  return structuredClone(value);
}

/** A valid file: one complete set of the harness, with a stock record. */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
function validFile(): any {
  const set: any = copy(completeSet(1));
  set.stock = [stockRecord()];
  return { version: 1, sets: [set] };
}

/** Writes the value as the result file and returns its path. */
function writeFile(folder: string, value: unknown): string {
  const filePath = path.join(folder, 'sets.json');
  writeFileSync(filePath, `${JSON.stringify(value, null, 2)}\n`);
  return filePath;
}

/** The message of the "Result file not valid" stop the file causes. */
function refusalOf(file: unknown): string {
  const folder = newFolder();
  const filePath = writeFile(folder, file);
  try {
    readResultFile(filePath);
  } catch (error) {
    expect(error).toBeInstanceOf(Stop);
    return (error as Stop).message;
  }
  throw new Error('The read accepted a file that breaks a rule of 13.7.5.');
}

/** One wrong place: the change, the set or record, and the field. */
interface WrongCase {
  readonly name: string;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  readonly change: (file: any) => void;
  /** The set or record the message must name. */
  readonly where: string;
  /** The field the message must name, when the wrong place is a field. */
  readonly field?: string;
}

const WRONG_CASES: readonly WrongCase[] = [
  { name: 'the file version is 2', change: (file) => { file.version = 2; }, where: 'The file', field: 'version' },
  { name: 'sets is not a list', change: (file) => { file.sets = {}; }, where: 'The file', field: 'sets' },
  { name: 'the file has a field that is not in the table', change: (file) => { file.extra = 1; }, where: 'The file', field: 'extra' },

  { name: 'the set number is 0', change: (file) => { file.sets[0].number = 0; }, where: 'set record 1', field: 'number' },
  { name: 'the set number is 1.5', change: (file) => { file.sets[0].number = 1.5; }, where: 'set record 1', field: 'number' },
  { name: 'the set number is 9007199254740992', change: (file) => { file.sets[0].number = 9007199254740992; }, where: 'set 9007199254740992', field: 'number' },
  { name: 'the set number is 1e300 (the Reviewer probe)', change: (file) => { file.sets[0].number = 1e300; }, where: 'set 1e+300', field: 'number' },
  { name: 'the set number is a text', change: (file) => { file.sets[0].number = '1'; }, where: 'set record 1', field: 'number' },
  { name: 'the set number is missing', change: (file) => { delete file.sets[0].number; }, where: 'set record 1', field: 'number' },
  {
    name: 'madeAt has no milliseconds',
    change: (file) => { file.sets[0].madeAt = '2026-11-25T10:00:00Z'; },
    where: 'set 1',
    field: 'madeAt',
  },
  { name: 'madeAt is not a time', change: (file) => { file.sets[0].madeAt = 'yesterday'; }, where: 'set 1', field: 'madeAt' },
  { name: 'madeAt is missing', change: (file) => { delete file.sets[0].madeAt; }, where: 'set 1', field: 'madeAt' },
  { name: 'the anchor is a text', change: (file) => { file.sets[0].anchor = 'none'; }, where: 'set 1, anchor record' },
  { name: 'the anchor has a field that is not in the table', change: (file) => { file.sets[0].anchor.extra = 1; }, where: 'set 1, anchor record', field: 'extra' },
  { name: 'the anchor symbol is TST1', change: (file) => { file.sets[0].anchor.symbol = 'TST1'; }, where: 'set 1, anchor record', field: 'symbol' },
  { name: 'the anchor mint is not an address', change: (file) => { file.sets[0].anchor.mint = 'nope'; }, where: 'set 1, anchor record', field: 'mint' },
  { name: 'the anchor is missing', change: (file) => { delete file.sets[0].anchor; }, where: 'set 1', field: 'anchor' },
  { name: 'tokens is not a list', change: (file) => { file.sets[0].tokens = {}; }, where: 'set 1', field: 'tokens' },
  { name: 'pools is not a list', change: (file) => { file.sets[0].pools = {}; }, where: 'set 1', field: 'pools' },
  { name: 'stock is not a list', change: (file) => { file.sets[0].stock = {}; }, where: 'set 1', field: 'stock' },
  { name: 'the set has a field that is not in the table', change: (file) => { file.sets[0].extra = 1; }, where: 'set 1', field: 'extra' },

  { name: 'the token symbol is TST7', change: (file) => { file.sets[0].tokens[0].symbol = 'TST7'; }, where: 'set 1, token record TST7', field: 'symbol' },
  { name: 'the token symbol is missing', change: (file) => { delete file.sets[0].tokens[0].symbol; }, where: 'set 1, token record 1', field: 'symbol' },
  { name: 'the token mint is not an address', change: (file) => { file.sets[0].tokens[0].mint = 'nope'; }, where: 'set 1, token record TST1', field: 'mint' },
  { name: 'the token mint is missing', change: (file) => { delete file.sets[0].tokens[0].mint; }, where: 'set 1, token record TST1', field: 'mint' },
  { name: 'the metadata account is not an address', change: (file) => { file.sets[0].tokens[0].metadataAccount = 'nope'; }, where: 'set 1, token record TST1', field: 'metadataAccount' },
  { name: 'the metadata account is missing', change: (file) => { delete file.sets[0].tokens[0].metadataAccount; }, where: 'set 1, token record TST1', field: 'metadataAccount' },
  { name: 'the token has a field that is not in the table', change: (file) => { file.sets[0].tokens[0].extra = 1; }, where: 'set 1, token record TST1', field: 'extra' },

  { name: 'the pool number is 6', change: (file) => { file.sets[0].pools[0].number = 6; }, where: 'set 1, pool record 6', field: 'number' },
  { name: 'the pool number is missing', change: (file) => { delete file.sets[0].pools[0].number; }, where: 'set 1, pool record 1', field: 'number' },
  { name: 'the pool dex is Raydium AMM v5', change: (file) => { file.sets[0].pools[0].dex = 'Raydium AMM v5'; }, where: 'set 1, pool record 1', field: 'dex' },
  { name: 'the pool dex is missing', change: (file) => { delete file.sets[0].pools[0].dex; }, where: 'set 1, pool record 1', field: 'dex' },
  { name: 'a pool token is not one of the pool tokens', change: (file) => { file.sets[0].pools[0].symbolA = 'TST5'; }, where: 'set 1, pool record 1', field: 'symbolA' },
  { name: 'both pool symbols are the same', change: (file) => { file.sets[0].pools[0].symbolB = 'TST1'; }, where: 'set 1, pool record 1', field: 'symbolB' },
  { name: 'the pool address is not an address', change: (file) => { file.sets[0].pools[0].address = 'nope'; }, where: 'set 1, pool record 1', field: 'address' },
  { name: 'the pool accounts is not a list', change: (file) => { file.sets[0].pools[0].accounts = {}; }, where: 'set 1, pool record 1', field: 'accounts' },
  { name: 'the pool accounts is missing', change: (file) => { delete file.sets[0].pools[0].accounts; }, where: 'set 1, pool record 1', field: 'accounts' },
  { name: 'the pool has a field that is not in the table', change: (file) => { file.sets[0].pools[0].extra = 1; }, where: 'set 1, pool record 1', field: 'extra' },

  { name: 'the account name is not in the list of its pool', change: (file) => { file.sets[0].pools[0].accounts[0].name = 'position'; }, where: 'set 1, pool record 1, account record position', field: 'name' },
  { name: 'the account address is not an address', change: (file) => { file.sets[0].pools[0].accounts[0].address = 'nope'; }, where: 'set 1, pool record 1, account record market', field: 'address' },
  { name: 'the account program is not an address', change: (file) => { file.sets[0].pools[0].accounts[0].program = 'nope'; }, where: 'set 1, pool record 1, account record market', field: 'program' },
  { name: 'the account has a field that is not in the table', change: (file) => { file.sets[0].pools[0].accounts[0].extra = 1; }, where: 'set 1, pool record 1, account record market', field: 'extra' },

  { name: 'the stock wallet is not an address', change: (file) => { file.sets[0].stock[0].wallet = 'nope'; }, where: 'set 1, stock record 1', field: 'wallet' },
  { name: 'the stock time is not the tool time', change: (file) => { file.sets[0].stock[0].at = 'yesterday'; }, where: 'set 1, stock record 1', field: 'at' },
  { name: 'the signature is an address of 32 bytes', change: (file) => { file.sets[0].stock[0].signature = ADDRESS.token1; }, where: 'set 1, stock record 1', field: 'signature' },
  { name: 'the stock has a field that is not in the table', change: (file) => { file.sets[0].stock[0].extra = 1; }, where: 'set 1, stock record 1', field: 'extra' },
];

describe('the check of each row of the 13.7.5 table', () => {
  for (const wrong of WRONG_CASES) {
    it(`refuses ${wrong.name}`, () => {
      const file = validFile();
      wrong.change(file);

      const message = refusalOf(file);

      expect(message).toContain('Result file not valid');
      expect(message).toContain(wrong.where);
      if (wrong.field !== undefined) {
        expect(message).toContain(`"${wrong.field}"`);
      }
      // The message says the file was not changed, and how to go back (13.7.6).
      expect(message).toContain('did not change the file');
      expect(message).toContain('put back a good copy');
      expect(message).toContain('new set 1');
    });
  }

  it('refuses a file that is not a JSON object', () => {
    expect(refusalOf([])).toContain('must be a JSON object');
  });

  it('refuses the Reviewer probe: the token record { "symbol": "X" }', () => {
    const file = validFile();
    file.sets[0].tokens = [{ symbol: 'X' }];

    const message = refusalOf(file);
    expect(message).toContain('set 1, token record X');
    expect(message).toContain('"mint"');
  });
});

describe('the unique keys and the links of 13.7.5', () => {
  it('refuses two sets with the same number', () => {
    const file = validFile();
    file.sets.push(copy(file.sets[0]));

    expect(refusalOf(file)).toContain('must not be the number of another set');
  });

  it('refuses two token records with the same symbol in a set', () => {
    const file = validFile();
    file.sets[0].tokens.push(copy(file.sets[0].tokens[0]));

    const message = refusalOf(file);
    expect(message).toContain('set 1, token record TST1');
    expect(message).toContain('"symbol"');
    expect(message).toContain('another token record of the same set');
  });

  it('refuses two pool records with the same number in a set', () => {
    const file = validFile();
    file.sets[0].pools.push(copy(file.sets[0].pools[0]));

    const message = refusalOf(file);
    expect(message).toContain('set 1, pool record 1');
    expect(message).toContain('another pool record of the same set');
  });

  it('refuses two accounts with the same name in a pool', () => {
    const file = validFile();
    file.sets[0].pools[0].accounts.push(copy(file.sets[0].pools[0].accounts[0]));

    const message = refusalOf(file);
    expect(message).toContain('account record market');
    expect(message).toContain('"name"');
    expect(message).toContain('another account of the same pool');
  });

  it('refuses an anchor whose mint is not the mint of the TST3 token record', () => {
    const file = validFile();
    file.sets[0].anchor.mint = ADDRESS.token1;

    const message = refusalOf(file);
    expect(message).toContain('set 1, anchor record');
    expect(message).toContain('"mint"');
    expect(message).toContain('mint of the TST3 token record');
  });

  it('refuses a set with an anchor and no TST3 token record', () => {
    const file = validFile();
    file.sets[0].tokens = file.sets[0].tokens.filter((token: { symbol: string }) => token.symbol !== 'TST3');

    expect(refusalOf(file)).toContain('no TST3 token record');
  });

  it('refuses a pool whose token has no token record in the set', () => {
    const file = validFile();
    file.sets[0].tokens = file.sets[0].tokens.filter((token: { symbol: string }) => token.symbol !== 'TST2');

    const message = refusalOf(file);
    expect(message).toContain('set 1, pool record 1');
    expect(message).toContain('"symbolB"');
    expect(message).toContain('must have a TST2 token record');
  });
});

describe('every file the tool writes passes the check', () => {
  const emptySet = newSet(1, FIXED_NOW);

  const files: { name: string; result: ResultFile }[] = [
    { name: 'an empty set, as SOLANADEXA-92 writes it', result: resultFileOf([emptySet]) },
    {
      name: 'a set with some tokens, one without its metadata account',
      result: resultFileOf([
        {
          ...emptySet,
          tokens: [tokenRecord(0), { ...tokenRecord(1), metadataAccount: null }],
        },
      ]),
    },
    {
      name: 'a set with a pool that has no position yet',
      result: resultFileOf([
        {
          ...completeSet(1),
          pools: completeSet(1).pools.map((pool) => (pool.number === 3 ? { ...pool, accounts: [] } : pool)),
        },
      ]),
    },
    { name: 'the complete set of the test harness', result: resultFileOf([completeSet(1)]) },
    {
      name: 'a set with stock records',
      result: resultFileOf([{ ...completeSet(1), stock: [stockRecord(), { ...stockRecord(), wallet: ADDRESS.token2 }] }]),
    },
    { name: 'a file with several sets', result: resultFileOf([completeSet(1), newSet(2, FIXED_NOW)]) },
    {
      name: 'a file with set 1 and the largest set number',
      result: resultFileOf([completeSet(1), completeSet(Number.MAX_SAFE_INTEGER)]),
    },
  ];

  for (const file of files) {
    it(`reads back ${file.name}`, () => {
      const folder = newFolder();
      const filePath = path.join(folder, 'sets.json');

      writeResultFile(filePath, file.result);

      expect(readResultFile(filePath)).toEqual(file.result);
    });
  }
});
