import { describe, expect, it } from 'vitest';

import { OptionError } from '../src/errors.js';
import { DEFAULT_RPC, parseOptions } from '../src/options.js';

const WALLET = 'So11111111111111111111111111111111111111112';

describe('command line options (architecture.md 13.7.1)', () => {
  it('uses set 1, no wallet, and the public devnet address when nothing is given', () => {
    expect(parseOptions([])).toEqual({ wallet: null, set: null, newSet: false, rpc: DEFAULT_RPC });
  });

  it('reads --wallet with a base58 address of 32 bytes', () => {
    expect(parseOptions(['--wallet', WALLET]).wallet).toBe(WALLET);
  });

  it('refuses a --wallet value that is not base58 of 32 bytes', () => {
    for (const bad of ['nope', '1234', '0OIl', 'So1111111111111111111111111111111111111111']) {
      expect(() => parseOptions(['--wallet', bad]), bad).toThrow(OptionError);
      expect(() => parseOptions(['--wallet', bad]), bad).toThrow(/"--wallet"/);
    }
  });

  it('reads --set with a whole number of 1 or more', () => {
    expect(parseOptions(['--set', '3']).set).toBe(3);
    for (const bad of ['0', '-1', 'abc', '1.5']) {
      expect(() => parseOptions(['--set', bad]), bad).toThrow(/"--set"/);
    }
  });

  it('reads --new-set, and refuses it together with --set', () => {
    expect(parseOptions(['--new-set']).newSet).toBe(true);
    expect(() => parseOptions(['--new-set', '--set', '2'])).toThrow(/"--set" and "--new-set"/);
  });

  it('reads an http or https --rpc, and refuses another kind of address', () => {
    expect(parseOptions(['--rpc', 'http://localhost:8899']).rpc).toBe('http://localhost:8899');
    expect(parseOptions(['--rpc', 'https://devnet.example.org/rpc']).rpc).toBe('https://devnet.example.org/rpc');
    for (const bad of ['ws://api.devnet.solana.com', 'ftp://example.org', 'api.devnet.solana.com', 'https://']) {
      expect(() => parseOptions(['--rpc', bad]), bad).toThrow(/"--rpc"/);
    }
  });

  it('refuses an unknown option, an option without a value, and a stray argument', () => {
    expect(() => parseOptions(['--network', 'devnet'])).toThrow(/Unknown option "--network"/);
    expect(() => parseOptions(['--wallet'])).toThrow(/Option "--wallet" needs a value/);
    expect(() => parseOptions(['--set', '--new-set'])).toThrow(/Option "--set" needs a value/);
    expect(() => parseOptions(['devnet'])).toThrow(/Unexpected argument "devnet"/);
  });

  it('refuses an option that is given twice', () => {
    expect(() => parseOptions(['--wallet', WALLET, '--wallet', WALLET])).toThrow(/more than once/);
  });

  it('names the option in every message', () => {
    const cases: [string[], RegExp][] = [
      [['--wallet', 'nope'], /--wallet/],
      [['--set', '0'], /--set/],
      [['--rpc', 'ws://x'], /--rpc/],
      [['--other'], /--other/],
    ];
    for (const [argv, expected] of cases) {
      expect(() => parseOptions(argv)).toThrow(expected);
    }
  });
});