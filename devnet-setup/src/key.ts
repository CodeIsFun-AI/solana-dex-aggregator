/**
 * The key of the setup tool (architecture.md 13.7.2).
 *
 * A new Ed25519 keypair, only for devnet. The key file holds the 64 bytes as a
 * JSON list of numbers, the format of the Solana tools. The secret part is
 * never printed, logged, or sent: only the public address leaves this module.
 */

import { createPrivateKey, createPublicKey, generateKeyPairSync, sign, verify } from 'node:crypto';
import { chmodSync, closeSync, fsyncSync, openSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { encodeBase58 } from './base58.js';
import { Stop } from './errors.js';

/** The key file is readable only by the person who runs the tool. */
const KEY_FILE_MODE = 0o600;

/** 32 bytes of seed, then 32 bytes of public key, as the Solana tools keep it. */
const SECRET_KEY_BYTES = 64;
const HALF = 32;

/** A keypair of the tool. */
export interface SetupKey {
  /** The public address, base58 text of the 32 public key bytes. */
  readonly address: string;
  /** The 64 bytes: seed first, public key after. Never show this. */
  readonly secretKey: Uint8Array;
}

/** Makes a new Ed25519 keypair. */
export function makeKey(): SetupKey {
  const { privateKey } = generateKeyPairSync('ed25519');
  const jwk = privateKey.export({ format: 'jwk' }) as { d?: string; x?: string };
  if (typeof jwk.d !== 'string' || typeof jwk.x !== 'string') {
    throw new Error('The platform did not give an Ed25519 key in the expected form.');
  }
  const seed = Buffer.from(jwk.d, 'base64url');
  const publicKey = Buffer.from(jwk.x, 'base64url');
  if (seed.length !== HALF || publicKey.length !== HALF) {
    throw new Error('The platform made an Ed25519 key of a wrong size.');
  }

  const secretKey = new Uint8Array(SECRET_KEY_BYTES);
  secretKey.set(seed, 0);
  secretKey.set(publicKey, HALF);
  return { address: encodeBase58(publicKey), secretKey };
}

/** The text of the key file: the 64 bytes as a JSON list of numbers. */
export function keyFileText(key: SetupKey): string {
  return `${JSON.stringify(Array.from(key.secretKey))}\n`;
}

/**
 * Reads the key file.
 *
 * @throws {Stop} the file is not the 64-byte list of a valid keypair.
 */
export function parseKeyFile(text: string, filePath: string): SetupKey {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    throw brokenKeyFile(filePath);
  }
  if (!Array.isArray(value) || value.length !== SECRET_KEY_BYTES) {
    throw brokenKeyFile(filePath);
  }
  const bytes = new Uint8Array(SECRET_KEY_BYTES);
  for (let i = 0; i < SECRET_KEY_BYTES; i += 1) {
    const byte = value[i];
    if (typeof byte !== 'number' || !Number.isInteger(byte) || byte < 0 || byte > 255) {
      throw brokenKeyFile(filePath);
    }
    bytes[i] = byte;
  }

  const seed = bytes.subarray(0, HALF);
  const publicKey = Buffer.from(bytes.subarray(HALF));
  if (!isKeyPair(seed, publicKey)) {
    throw brokenKeyFile(filePath);
  }
  return { address: encodeBase58(publicKey), secretKey: bytes };
}

/**
 * True when the public key half belongs to the seed half. A signature is made
 * with the seed and checked with the public key, so a broken file is found.
 */
function isKeyPair(seed: Uint8Array, publicKey: Buffer): boolean {
  try {
    const privateKey = createPrivateKey({
      key: {
        kty: 'OKP',
        crv: 'Ed25519',
        d: Buffer.from(seed).toString('base64url'),
        x: publicKey.toString('base64url'),
      },
      format: 'jwk',
    });
    const publicKeyObject = createPublicKey({
      key: { kty: 'OKP', crv: 'Ed25519', x: publicKey.toString('base64url') },
      format: 'jwk',
    });
    const message = Buffer.from('dexagg devnet setup key check');
    return verify(null, message, publicKeyObject, sign(null, message, privateKey));
  } catch {
    return false;
  }
}

/**
 * Writes the key file: a new file with mode 600, then renamed into place, so a
 * crash never leaves half a key.
 */
export function writeKeyFile(folder: string, key: SetupKey): string {
  const filePath = path.join(folder, 'devnet-key.json');
  const tempPath = `${filePath}.tmp`;
  const fd = openSync(tempPath, 'w', KEY_FILE_MODE);
  try {
    writeFileSync(fd, keyFileText(key));
    fsyncSync(fd);
  } finally {
    closeSync(fd);
  }
  chmodSync(tempPath, KEY_FILE_MODE);
  try {
    renameSync(tempPath, filePath);
  } catch (error) {
    rmSync(tempPath, { force: true });
    throw error;
  }
  return filePath;
}

/** Reads the key file of the folder. */
export function readKeyFile(filePath: string): SetupKey {
  let text: string;
  try {
    text = readFileSync(filePath, 'utf8');
  } catch {
    throw new Stop(`The key file ${filePath} cannot be read. Check the folder and try again.`);
  }
  return parseKeyFile(text, filePath);
}

function brokenKeyFile(filePath: string): Stop {
  return new Stop(
    `The key file ${filePath} is not a valid key of the setup tool.\n` +
      'It must hold the 64 bytes of an Ed25519 keypair as a JSON list of numbers.\n' +
      'Move it away and run the tool again to make a new key.',
  );
}