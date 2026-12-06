/**
 * `npm run setup -- [options]` (architecture.md 13.7.1).
 */

import { RpcChain } from './chain.js';
import { runSetup } from './run.js';

runSetup(process.argv.slice(2), {
  env: process.env,
  stdout: (text) => {
    process.stdout.write(text);
  },
  stderr: (text) => {
    process.stderr.write(text);
  },
  now: () => Date.now(),
  makeChain: (rpcUrl, key, lockCheck) => new RpcChain(rpcUrl, { key, lockCheck }),
})
  .then((exitCode) => {
    process.exitCode = exitCode;
  })
  .catch((error: unknown) => {
    // A bug of the tool: show what happened, and stop with 1 (13.7.1).
    process.stderr.write(
      `The setup tool stopped with an unexpected error: ${error instanceof Error ? error.message : String(error)}\n`,
    );
    process.exitCode = 1;
  });