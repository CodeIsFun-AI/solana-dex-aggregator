/**
 * Base58, the way Solana shows an address: 32 bytes as base58 text
 * (architecture.md 6.1).
 */

const ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz';
const ALPHABET_INDEX = new Map<string, number>(
  Array.from(ALPHABET, (character, index) => [character, index]),
);

/** The base58 text of a byte list. */
export function encodeBase58(bytes: Uint8Array): string {
  let leadingZeros = 0;
  while (leadingZeros < bytes.length && bytes[leadingZeros] === 0) {
    leadingZeros += 1;
  }

  // Little-endian base58 digits of the number in `bytes`.
  const digits: number[] = [];
  for (let i = leadingZeros; i < bytes.length; i += 1) {
    let carry = bytes[i] as number;
    for (let j = 0; j < digits.length; j += 1) {
      carry += (digits[j] as number) * 256;
      digits[j] = carry % 58;
      carry = (carry - (digits[j] as number)) / 58;
    }
    while (carry > 0) {
      digits.push(carry % 58);
      carry = (carry - (carry % 58)) / 58;
    }
  }

  let text = '1'.repeat(leadingZeros);
  for (let i = digits.length - 1; i >= 0; i -= 1) {
    text += ALPHABET[digits[i] as number] as string;
  }
  return text;
}

/** The bytes of a base58 text, or null when the text is not base58. */
export function decodeBase58(text: string): Uint8Array | null {
  if (text.length === 0) {
    return null;
  }

  let leadingOnes = 0;
  while (leadingOnes < text.length && text[leadingOnes] === '1') {
    leadingOnes += 1;
  }

  // Little-endian bytes of the number in the text.
  const bytes: number[] = [];
  for (let i = leadingOnes; i < text.length; i += 1) {
    const value = ALPHABET_INDEX.get(text[i] as string);
    if (value === undefined) {
      return null;
    }
    let carry = value;
    for (let j = 0; j < bytes.length; j += 1) {
      carry += (bytes[j] as number) * 58;
      bytes[j] = carry & 0xff;
      carry >>= 8;
    }
    while (carry > 0) {
      bytes.push(carry & 0xff);
      carry >>= 8;
    }
  }

  const result = new Uint8Array(leadingOnes + bytes.length);
  for (let i = 0; i < bytes.length; i += 1) {
    result[leadingOnes + i] = bytes[bytes.length - 1 - i] as number;
  }
  return result;
}

/** True when the text is a base58 address of exactly 32 bytes. */
export function isAddress(text: string): boolean {
  const bytes = decodeBase58(text);
  return bytes !== null && bytes.length === 32;
}

/** True when the text is a base58 transaction signature of exactly 64 bytes. */
export function isSignature(text: string): boolean {
  const bytes = decodeBase58(text);
  return bytes !== null && bytes.length === 64;
}
