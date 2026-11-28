/**
 * The errors of the setup tool.
 *
 * A `Stop` is a planned stop: the run cannot go on, and its message is shown to
 * the person who ran the tool (architecture.md 13.7.6). A `ChainError` is a
 * failed chain call after every try (13.7.3); the run turns it into a `Stop`
 * with the name of the step that failed.
 */

/** A planned stop of the run, with the message to show. */
export class Stop extends Error {
  readonly exitCode: number;

  constructor(message: string, exitCode = 1) {
    super(message);
    this.name = 'Stop';
    this.exitCode = exitCode;
  }
}

/** A chain call that failed after every try (13.7.3). */
export class ChainError extends Error {
  /** The JSON-RPC method that failed, for example `getBalance`. */
  readonly method: string;

  /** True when the chain refused the transaction for too little SOL (13.7.6). */
  readonly insufficientSol: boolean;

  constructor(message: string, method: string, insufficientSol = false) {
    super(message);
    this.name = 'ChainError';
    this.method = method;
    this.insufficientSol = insufficientSol;
  }
}

/** A wrong command line option or value (13.7.1). */
export class OptionError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'OptionError';
  }
}