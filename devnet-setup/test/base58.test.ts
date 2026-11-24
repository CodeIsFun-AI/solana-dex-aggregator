import { describe, expect, it } from 'vitest';

import { decodeBase58, encodeBase58, isAddress } from '../src/base58.js';
import { ADDRESS, completeSet } from './harness.js';

describe('base58 addresses (architecture.md 6.1)', () => {
  it('shows 32 zero bytes as the system program address', () => {
    expect(encodeBase58(new Uint8Array(32))).toBe('11111111111111111111111111111111');
  });

  it('reads back every address of a test set', () => {
    for (const value of Object.values(ADDRESS)) {
      const bytes = decodeBase58(value);
      expect(bytes, value).not.toBeNull();
      expect(bytes?.length, value).toBe(32);
      expect(encodeBase58(bytes as Uint8Array)).toBe(value);
      expect(isAddress(value)).toBe(true);
    }
    for (const token of completeSet(1).tokens) {
      expect(isAddress(token.mint)).toBe(true);
      expect(isAddress(token.metadataAccount as string)).toBe(true);
    }
  });

  it('keeps leading zero bytes as leading ones', () => {
    const bytes = Uint8Array.from([0, 0, 1]);
    expect(encodeBase58(bytes)).toBe('112');
    expect(Array.from(decodeBase58('112') ?? [])).toEqual([0, 0, 1]);
  });

  it('refuses text that is not base58, or is not 32 bytes', () => {
    for (const text of ['', '0OIl', 'nope', 'abc', '1111']) {
      expect(isAddress(text), text).toBe(false);
    }
  });
});