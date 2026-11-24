import { ChildProcess, spawn } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, rmSync } from 'node:fs'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { CleanCheckout, run } from '../gradle-build/gradle-build'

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

/** The given port when it is free, otherwise a free local TCP port. */
async function portOrFree(preferred: number): Promise<number> {
  return new Promise((resolvePort, reject) => {
    const server = createServer()
    server.once('error', () => {
      server.close(() => freePort().then(resolvePort, reject))
    })
    server.listen(preferred, '127.0.0.1', () => {
      server.close(() => resolvePort(preferred))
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
 * The service jar of a clean clone of the commit under test, started from the outside with the backend's web
 * server but without the indexer (technical-standards.md 10, "Web page tests with the API answered in the
 * browser"). QA's test-only main class is compiled against the jar and added through Spring Boot's
 * PropertiesLauncher; no product file of the clone changes and the clone is thrown away. The database points to a
 * closed port (never the owner's database) and Flyway is off: the page's API calls are answered in the browser
 * network layer, so nothing reads the database or an RPC provider.
 *
 * Every web page spec uses this one helper. A new page spec does not copy the start code.
 */
export class WebUiService {
  readonly checkout: CleanCheckout
  readonly jar: string
  private readonly rootDir: string
  private readonly pluginDir: string
  private readonly preferredPort?: number
  private service?: RunningProcess
  baseUrl = ''

  /** `preferredPort` is used when it is free; otherwise a free port is used. */
  constructor(options: { preferredPort?: number } = {}) {
    this.preferredPort = options.preferredPort
    this.checkout = new CleanCheckout()
    const build = this.checkout.gradle(':app:bootJar')
    if (build.code !== 0) throw new Error(`bootJar failed: ${build.output.slice(-4000)}`)
    const libs = join(this.checkout.dir, 'app', 'build', 'libs')
    const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
    if (!jarName) throw new Error('no service jar in app/build/libs')
    this.jar = join(libs, jarName)
    this.rootDir = mkdtempSync(join(tmpdir(), 'dexagg-qa-web-'))
    this.pluginDir = join(this.rootDir, 'plugin')
    this.compilePlugin()
  }

  private compilePlugin(): void {
    const source = join(__dirname, 'qa-plugin', 'dexagg', 'app', 'qa', 'WebUiTestApp.java')
    const unpacked = join(this.rootDir, 'unpacked')
    const classes = join(this.rootDir, 'classes')
    for (const dir of [unpacked, classes, this.pluginDir]) mkdirSync(dir, { recursive: true })
    const unpack = run('jar', ['xf', this.jar], unpacked)
    if (unpack.code !== 0) throw new Error(`jar xf failed: ${unpack.output}`)
    const classPath = `${join(unpacked, 'BOOT-INF', 'classes')}:${join(unpacked, 'BOOT-INF', 'lib', '*')}`
    const compile = run('javac', ['-parameters', '-d', classes, '-cp', classPath, source], this.rootDir)
    if (compile.code !== 0) throw new Error(`javac failed: ${compile.output}`)
    const pack = run('jar', ['cf', join(this.pluginDir, 'qa-web-plugin.jar'), '-C', classes, '.'], this.rootDir)
    if (pack.code !== 0) throw new Error(`jar cf failed: ${pack.output}`)
  }

  async start(): Promise<void> {
    const port = this.preferredPort === undefined ? await freePort() : await portOrFree(this.preferredPort)
    this.service = new RunningProcess(
      'java',
      [
        `-Dloader.path=${this.pluginDir}`,
        '-Dloader.main=dexagg.app.qa.WebUiTestApp',
        '-cp',
        this.jar,
        'org.springframework.boot.loader.launch.PropertiesLauncher',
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
    this.service = undefined
    rmSync(this.rootDir, { recursive: true, force: true })
    this.checkout.remove()
  }
}
