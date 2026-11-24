import { existsSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { encodeBase58, isAddress } from '../src/base58.js';
import { repositoryRoot } from '../src/paths.js';
import { FakeChain, folderEnv, removeFolder, runTool, tempFolder } from './harness.js';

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

describe('first run: the key (SOLANADEXA-17 AC 5)', () => {
  it('makes a devnet-only key, prints its public address and the next steps, and stops', async () => {
    const folder = newFolder();
    const chain = new FakeChain();

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.err).toBe('');
    expect(run.out).toContain('only for devnet');
    expect(run.out).toContain('https://faucet.solana.com');
    expect(run.out).toContain('--wallet');
    // No chain call: the key has no SOL yet (13.7.2).
    expect(chain.calls).toEqual([]);

    const keyPath = path.join(folder, 'devnet-key.json');
    expect(existsSync(keyPath)).toBe(true);
    const bytes = JSON.parse(readFileSync(keyPath, 'utf8')) as number[];
    expect(bytes).toHaveLength(64);
    for (const byte of bytes) {
      expect(Number.isInteger(byte) && byte >= 0 && byte <= 255).toBe(true);
    }

    // The public address of the key is what the run printed.
    const publicKey = Uint8Array.from(bytes.slice(32));
    const address = encodeBase58(publicKey);
    expect(isAddress(address)).toBe(true);
    expect(run.out).toContain(address);

    // The key folder is outside the repository; the first run makes no result file.
    expect(existsSync(path.join(folder, 'sets.json'))).toBe(false);
    expect(readdirSync(folder).sort()).toEqual(['devnet-key.json']);
  });

  it('gives the folder mode 700 and the key file mode 600 (13.7.2)', async () => {
    const folder = newFolder();
    await runTool(folderEnv(folder), [], new FakeChain());

    expect(statSync(folder).mode & 0o777).toBe(0o700);
    expect(statSync(path.join(folder, 'devnet-key.json')).mode & 0o777).toBe(0o600);
  });

  it('never prints the secret part of the key, on stdout or stderr', async () => {
    const folder = newFolder();
    const run = await runTool(folderEnv(folder), [], new FakeChain());

    const bytes = JSON.parse(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')) as number[];
    const secret = Uint8Array.from(bytes);
    const seed = Uint8Array.from(bytes.slice(0, 32));

    const forbidden = [
      JSON.stringify(bytes),
      bytes.join(','),
      bytes.join(' '),
      Buffer.from(secret).toString('base64'),
      Buffer.from(seed).toString('base64'),
      encodeBase58(secret),
      encodeBase58(seed),
    ];
    for (const text of forbidden) {
      expect(run.all).not.toContain(text);
    }
  });

  it('keeps the same key and address on every later run', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    const first = await runTool(folderEnv(folder), [], chain);
    const keyBefore = readFileSync(path.join(folder, 'devnet-key.json'), 'utf8');

    const second = await runTool(folderEnv(folder), [], chain);
    const keyAfter = readFileSync(path.join(folder, 'devnet-key.json'), 'utf8');

    expect(second.code).toBe(1); // no SOL yet: see the balance check
    expect(keyAfter).toBe(keyBefore);

    const address = encodeBase58(Uint8Array.from(JSON.parse(keyBefore) as number[]).slice(32));
    expect(second.err).toContain(address);
    expect(first.out).toContain(address);
  });

  it('refuses a key folder inside the repository (13.7.2)', async () => {
    const inside = path.join(repositoryRoot(), 'devnet-setup', 'key-folder-that-must-not-be-made');
    const chain = new FakeChain();

    const run = await runTool(folderEnv(inside), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('inside the repository');
    expect(existsSync(inside)).toBe(false);
    expect(chain.calls).toEqual([]);
  });

  it('takes DEXAGG_DEVNET_HOME as the key folder', async () => {
    const outer = newFolder();
    const folder = path.join(outer, 'home');
    const run = await runTool(folderEnv(folder), [], new FakeChain());

    expect(run.code).toBe(0);
    expect(existsSync(path.join(folder, 'devnet-key.json'))).toBe(true);
  });

  it('stops with a clear message when the key file is broken', async () => {
    const folder = newFolder();
    writeFileSync(path.join(folder, 'devnet-key.json'), '[]\n', { mode: 0o600 });

    const run = await runTool(folderEnv(folder), [], new FakeChain());

    expect(run.code).toBe(1);
    expect(run.err).toContain('devnet-key.json');
    expect(run.err).toContain('not a valid key');
  });

  it('stops when the two halves of the key do not belong together', async () => {
    const folder = newFolder();
    const other = newFolder();
    await runTool(folderEnv(folder), [], new FakeChain());
    await runTool(folderEnv(other), [], new FakeChain());
    const first = JSON.parse(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')) as number[];
    const second = JSON.parse(readFileSync(path.join(other, 'devnet-key.json'), 'utf8')) as number[];
    const mixed = [...first.slice(0, 32), ...second.slice(32)];
    writeFileSync(path.join(folder, 'devnet-key.json'), JSON.stringify(mixed), { mode: 0o600 });

    const run = await runTool(folderEnv(folder), [], new FakeChain());

    expect(run.code).toBe(1);
    expect(run.err).toContain('not a valid key');
  });
});