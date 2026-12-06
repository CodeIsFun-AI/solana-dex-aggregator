/**
 * The one stop for a failed step of a run (architecture.md 13.7.6).
 *
 * Every step calls `stepStop` on a `ChainError`. When the chain refused the
 * transaction for too little SOL, it reads the key's balance again, lists what
 * is still missing, and gives the "Too little SOL" stop of 13.7.6. Any other
 * chain error gives the "chain call failed" stop that names the step.
 *
 * The token step uses it now. The pool and stock steps of SOLANADEXA-94 to 96
 * use the same function, so they add no stop of their own.
 */

import type { Chain } from './chain.js';
import { ChainError, Stop } from './errors.js';
import { notEnoughSolMessage, stepFailedMessage } from './messages.js';
import { costOf, listMissing, readResultFile } from './result-file.js';

/** What the shared stop needs to know about the run. */
export interface StepStopContext {
  readonly chain: Chain;
  /** The setup key's public address. */
  readonly address: string;
  /** The result file of the run, where what was made is already saved. */
  readonly resultPath: string;
  /** The set the run works on. */
  readonly setNumber: number;
  /** The wallet of `--wallet`, or null. It is part of what is still missing. */
  readonly wallet: string | null;
  /** The last balance the run knows, used when the second read fails. */
  readonly lastBalanceLamports: bigint;
}

/**
 * Turns a failed step into the right stop (13.7.6).
 *
 * @param step the step that failed, named in the "chain call failed" message
 * @param error the chain error the step threw
 * @returns the stop to throw, with the message to show and exit code 1
 */
export async function stepStop(step: string, error: ChainError, context: StepStopContext): Promise<Stop> {
  if (!error.insufficientSol) {
    return new Stop(stepFailedMessage(step, error.message));
  }

  let balanceLamports = context.lastBalanceLamports;
  let balanceIsOlder = false;
  try {
    balanceLamports = await context.chain.getBalance(context.address);
  } catch {
    // The key has too little SOL already; a failed read must not hide the stop
    // that tells the person what to do. The last known balance may be older.
    balanceIsOlder = true;
  }

  // What was made before the failed transaction is already saved, so the saved
  // set gives what is still missing, not the set as it was before the run.
  const saved = readResultFile(context.resultPath);
  const current = saved.sets.find((candidate) => candidate.number === context.setNumber);
  const neededLamports = current === undefined ? 0n : costOf(listMissing(current, context.wallet));
  return new Stop(notEnoughSolMessage(context.address, balanceLamports, neededLamports, balanceIsOlder));
}
