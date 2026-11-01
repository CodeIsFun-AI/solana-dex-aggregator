import { spawnSync } from 'node:child_process'
import { appendFileSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'

/** Root of the repository that holds these acceptance tests. */
export const REPO_ROOT = resolve(__dirname, '..', '..', '..')

export interface RunResult {
  code: number
  output: string
}

/** Runs a command and returns its exit code and its joined stdout and stderr. */
export function run(command: string, args: string[], cwd: string): RunResult {
  const result = spawnSync(command, args, {
    cwd,
    encoding: 'utf8',
    maxBuffer: 512 * 1024 * 1024,
    env: process.env,
  })
  if (result.error) throw result.error
  return { code: result.status ?? -1, output: `${result.stdout}\n${result.stderr}` }
}

/**
 * A clean checkout: a fresh `git clone` of the commit under test (HEAD of
 * the repository, or the commit in ACCEPTANCE_COMMIT) into a temporary folder.
 * Only committed files are in it.
 */
export class CleanCheckout {
  readonly dir: string

  constructor() {
    const commit = process.env.ACCEPTANCE_COMMIT ?? run('git', ['rev-parse', 'HEAD'], REPO_ROOT).output.trim().split('\n')[0]
    this.dir = mkdtempSync(join(tmpdir(), 'dexagg-qa-'))
    const clone = run('git', ['clone', '--quiet', '--no-checkout', REPO_ROOT, this.dir], tmpdir())
    if (clone.code !== 0) throw new Error(`git clone failed: ${clone.output}`)
    const checkout = run('git', ['checkout', '--quiet', commit], this.dir)
    if (checkout.code !== 0) throw new Error(`git checkout failed: ${checkout.output}`)
  }

  gradle(...args: string[]): RunResult {
    return run('./gradlew', ['--console=plain', ...args], this.dir)
  }

  /** Adds a dependencies block to the build file of a module, as a project member would. */
  addDependencies(modulePath: string, ...lines: string[]): void {
    const block = `\ndependencies {\n${lines.map((line) => `    ${line}\n`).join('')}}\n`
    appendFileSync(join(this.dir, modulePath, 'build.gradle.kts'), block)
  }

  writeFile(relativePath: string, content: string): void {
    const path = join(this.dir, relativePath)
    mkdirSync(dirname(path), { recursive: true })
    writeFileSync(path, content)
  }

  readFile(relativePath: string): string {
    return readFileSync(join(this.dir, relativePath), 'utf8')
  }

  listFiles(relativePath: string): string[] {
    return readdirSync(join(this.dir, relativePath))
  }

  remove(): void {
    rmSync(this.dir, { recursive: true, force: true })
  }
}

/** Lines of the build output that name both modules. */
export function linesNaming(output: string, first: string, second: string): string[] {
  return output.split('\n').filter((line) => line.includes(first) && line.includes(second))
}

/** The last lines of the output, for failure messages. */
export function tail(output: string, lines = 60): string {
  return output.split('\n').slice(-lines).join('\n')
}
