import { ChildProcess, spawn } from 'node:child_process'
import { readdirSync } from 'node:fs'
import { createServer } from 'node:net'
import { join } from 'node:path'
import { CleanCheckout } from '../gradle-build/gradle-build'

/** A free local TCP port. */
export async function freePort(): Promise<number> {
  return new Promise((resolvePort, reject) => {
    const server = createServer()
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => {
      const address = server.address()
      const port = typeof address === 'object' && address ? address.port : 0
      server.close(() => resolvePort(port))
    })
  })
}

/** Environment without the product's own settings variables. */
function cleanEnv(): Record<string, string> {
  const env: Record<string, string> = {}
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined && !key.startsWith('DEXAGG_') && !key.startsWith('SPRING_')) env[key] = value
  }
  return env
}

/** A process started from the outside, with its output kept. */
export class RunningProcess {
  private readonly child: ChildProcess
  private log = ''

  constructor(command: string, args: string[], cwd: string) {
    this.child = spawn(command, args, { cwd, env: cleanEnv(), detached: true })
    this.child.stdout?.on('data', (chunk) => (this.log += chunk.toString()))
    this.child.stderr?.on('data', (chunk) => (this.log += chunk.toString()))
  }

  output(): string {
    return this.log
  }

  /** Waits, with a time limit, until the condition holds. */
  async waitFor(condition: () => boolean, limitMs: number, what: string): Promise<void> {
    const end = Date.now() + limitMs
    while (!condition()) {
      if (this.child.exitCode !== null) throw new Error(`${what}: the process stopped.\n${this.log.slice(-4000)}`)
      if (Date.now() > end) throw new Error(`${what}\n${this.log.slice(-4000)}`)
      await new Promise((done) => setTimeout(done, 100))
    }
  }

  stop(): void {
    if (this.child.pid !== undefined && this.child.exitCode === null) {
      try {
        process.kill(-this.child.pid, 'SIGKILL')
      } catch {
        this.child.kill('SIGKILL')
      }
    }
  }
}

/**
 * The service jar of a clean checkout of the commit under test, built with
 * `./gradlew :app:bootJar` and started from the outside with `java -jar` on a
 * free port (technical-standards.md 10). The database points to a closed port
 * (never the owner's database) and Flyway is off.
 */
export class WebUiService {
  readonly checkout: CleanCheckout
  readonly jar: string
  private service?: RunningProcess
  baseUrl = ''

  constructor() {
    this.checkout = new CleanCheckout()
    const build = this.checkout.gradle(':app:bootJar')
    if (build.code !== 0) throw new Error(`bootJar failed: ${build.output.slice(-4000)}`)
    const libs = join(this.checkout.dir, 'app', 'build', 'libs')
    const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
    if (!jarName) throw new Error('no service jar in app/build/libs')
    this.jar = join(libs, jarName)
  }

  async start(): Promise<void> {
    const port = await freePort()
    this.service = new RunningProcess(
      'java',
      [
        '-jar',
        this.jar,
        '--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/qa-none',
        '--spring.flyway.enabled=false',
        '--dexagg.rpc.providers[0].name=free-a',
        '--dexagg.rpc.providers[0].url=https://free-a.example/qa',
        '--dexagg.rpc.providers[0].kind=FREE',
        `--server.port=${port}`,
      ],
      this.checkout.dir,
    )
    this.baseUrl = `http://127.0.0.1:${port}`
    await this.service.waitFor(() => /Started \S+ in /.test(this.service!.output()), 120_000, 'the service did not start')
  }

  /** The output of the running service, for diagnostics when a test fails. */
  output(): string {
    return this.service?.output() ?? ''
  }

  stop(): void {
    this.service?.stop()
    this.checkout.remove()
  }
}
