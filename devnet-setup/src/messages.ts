/**
 * The messages of the setup tool (architecture.md 13.7.6).
 *
 * The contract fixes what each message holds, not its exact words.
 */

import { formatSol } from './plan.js';
import type { BrokenAccount, MissingPart, SetRecord } from './result-file.js';
import { anchorSymbol } from './result-file.js';

const FAUCET = 'https://faucet.solana.com';

/** First run: the key is made, and the run stops (13.7.2, 13.7.6). */
export function firstRunMessage(address: string, keyFilePath: string): string {
  return [
    'A devnet key was made for the setup tool.',
    '',
    `Public address: ${address}`,
    '',
    'This key is only for devnet. Never use it on mainnet.',
    'Next steps:',
    `1. Get 10 devnet SOL for this address at ${FAUCET} (two requests of 5 SOL).`,
    '2. Run the tool again with the wallet that gets the test tokens:',
    '   npm run setup -- --wallet <your devnet wallet address>',
    '',
    `The key is saved in ${keyFilePath}. Keep it: later runs use it.`,
    'Nothing else was done, because the key has no devnet SOL yet.',
  ].join('\n');
}

/** The key folder is inside the repository, so the key would be in git (13.7.2). */
export function folderInsideRepositoryMessage(folder: string, repositoryRoot: string): string {
  return [
    `The setup folder ${folder} is inside the repository ${repositoryRoot}.`,
    'The key must stay outside the repository and must never go into git.',
    'Unset DEXAGG_DEVNET_HOME, or point it to a folder outside the repository.',
  ].join('\n');
}

/** Another run holds the lock (13.7.6). */
export function lockHeldMessage(lockPath: string, lockTime: number | null): string {
  const renewedAt = lockTime === null ? 'a time that cannot be read' : new Date(lockTime).toISOString();
  return [
    `Another setup run is working now. Its lock file is ${lockPath}.`,
    `The lock time is ${renewedAt}.`,
    'A working run renews its lock every 30 seconds.',
    'A lock is taken over when it was not renewed for 5 minutes.',
    'Wait until that run ends, then try again.',
  ].join('\n');
}

/** The run lost its lock while it worked (13.7.2, 13.7.6). */
export function lockLostMessage(lockPath: string): string {
  return [
    `This setup run lost its lock: another run took the lock over, or the lock file ${lockPath} is gone.`,
    'This run stopped. What it saved before this point is kept.',
    'It makes no more saves and sends no more transactions.',
    'Wait until the other run ends, then run the tool again.',
  ].join('\n');
}

/** Too little devnet SOL for what is missing (13.7.6). */
export function notEnoughSolMessage(
  address: string,
  balanceLamports: bigint,
  neededLamports: bigint,
  balanceIsOlder = false,
): string {
  const lines = [
    `The setup key ${address} has ${formatSol(balanceLamports)} SOL on devnet.`,
    `What is missing needs ${formatSol(neededLamports)} SOL.`,
    '',
    `Get devnet SOL for this address at ${FAUCET}, then run the tool again.`,
    'What the tool has made so far is kept.',
  ];
  if (balanceIsOlder) {
    lines.push('The balance could not be read again, so it may be older than the time of this stop.');
  }
  return lines.join('\n');
}

/** A saved account of the set is gone or has another owner (13.7.6). */
export function brokenSetMessage(broken: BrokenAccount): string {
  const { setNumber, account, actualOwner } = broken;
  const why =
    actualOwner === null
      ? `the account ${account.address} is not on devnet any more`
      : `the account ${account.address} is now owned by ${actualOwner}, not by ${account.program}`;
  return [
    `Set ${setNumber} is broken: ${why} (${account.name}).`,
    'This can happen after a devnet reset. Make a new set with --new-set.',
  ].join('\n');
}

/** A chain call failed after every try (13.7.6). */
export function stepFailedMessage(step: string, reason: string): string {
  return [
    `The step "${step}" failed on devnet: ${reason}`,
    'What the tool made before this step is kept. Run the tool again: it goes on from there.',
  ].join('\n');
}

/** A run that found missing parts: what is missing, its cost, and the balance. */
export function progressMessage(
  set: SetRecord,
  missing: readonly MissingPart[],
  balanceLamports: bigint,
  neededLamports: bigint,
  address: string,
  resultFilePath: string,
): string {
  const lines = [
    `Set ${set.number}: ${set.tokens.length} of 6 tokens and ${set.pools.length} of 5 pools are made.`,
    'Missing:',
    ...missing.map((part) => `  ${part.label}: ${formatSol(part.costLamports)} SOL`),
    '',
    `Needed for the missing parts: ${formatSol(neededLamports)} SOL.`,
    `Balance of ${address}: ${formatSol(balanceLamports)} SOL.`,
    `Result file: ${resultFilePath}`,
  ];
  return lines.join('\n');
}

/** The end of a run on a complete set (13.7.6). */
export function summaryMessage(set: SetRecord, resultFilePath: string): string {
  const anchor = anchorSymbol(set);
  const anchorMint = set.anchor?.mint ?? (set.tokens.find((token) => token.symbol === anchor)?.mint ?? 'not recorded');

  const lines = [
    `Set ${set.number} is complete.`,
    '',
    `Anchor token: ${anchor} (${anchorMint})`,
    'Tokens:',
    ...set.tokens.map((token) => `  ${token.symbol} ${token.mint}`),
    'Pools:',
    ...set.pools.map(
      (pool) => `  ${pool.number} ${pool.dex} ${pool.symbolA}-${pool.symbolB} ${pool.address}`,
    ),
    'Stock sent:',
    ...(set.stock.length === 0
      ? ['  none']
      : set.stock.map((stock) => `  ${stock.wallet} at ${stock.at}, signature ${stock.signature}`)),
    '',
    `Result file: ${resultFilePath}`,
    `Next step: put the anchor mint ${anchorMint} into dexagg.pricing.usd-anchor-mints of application-devnet.yml,`,
    'then restart the service with the profile devnet.',
  ];
  return lines.join('\n');
}