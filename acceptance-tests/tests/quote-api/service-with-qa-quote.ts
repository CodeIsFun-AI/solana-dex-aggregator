import { ChildProcess, spawn } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { CleanCheckout, run } from '../gradle-build/gradle-build'

/** A free local TCP port. */
async function freePort(): Promise<number> {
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

export interface QuoteServiceOptions {
  /** QA043_MODE of the test-only plugin: FULL (default), GAP, or TOGGLE. */
  mode?: 'FULL' | 'GAP' | 'TOGGLE'
  /** Extra Spring command-line arguments, for example --dexagg.routing.hop-limit=1. */
  extraArgs?: string[]
}

/** One running service process of a quote test group. */
export class QuoteServiceInstance {
  private process?: ChildProcess
  private log = ''
  baseUrl = ''

  constructor(
    private readonly jar: string,
    private readonly pluginDir: string,
    private readonly workDir: string,
  ) {}

  /** Starts the service and waits, with a time limit, until it has started. */
  async start(options: QuoteServiceOptions): Promise<void> {
    const port = await freePort()
    const settings = join(this.workDir, 'owner.yml')
    writeFileSync(
      settings,
      ['dexagg:', '  rpc:', '    providers:', '      - name: "free-a"', '        url: "https://free-a.example/qa"', '        kind: "FREE"', ''].join('\n'),
    )
    const env: Record<string, string> = {}
    for (const [key, value] of Object.entries(process.env)) {
      if (value !== undefined && !key.startsWith('DEXAGG_') && !key.startsWith('SPRING_')) env[key] = value
    }
    env.QA043_MODE = options.mode ?? 'FULL'
    this.process = spawn(
      'java',
      [
        `-Dloader.path=${this.pluginDir}`,
        '-cp',
        this.jar,
        'org.springframework.boot.loader.launch.PropertiesLauncher',
        '--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/qa-none',
        '--spring.flyway.enabled=false',
        `--server.port=${port}`,
        `--spring.config.additional-location=file:${settings}`,
        ...(options.extraArgs ?? []),
      ],
      { cwd: this.workDir, env },
    )
    this.process.stdout?.on('data', (chunk) => (this.log += chunk.toString()))
    this.process.stderr?.on('data', (chunk) => (this.log += chunk.toString()))
    this.baseUrl = `http://127.0.0.1:${port}`
    await this.waitFor(() => /Started \S+ in /.test(this.log), 120_000, 'the service did not start')
  }

  /** Everything the service wrote to its output so far. */
  output(): string {
    return this.log
  }

  /** Waits, with a time limit, until the condition holds. */
  async waitFor(condition: () => boolean, limitMs: number, what: string): Promise<void> {
    const end = Date.now() + limitMs
    while (!condition()) {
      if (this.process?.exitCode !== null && this.process?.exitCode !== undefined) {
        throw new Error(`${what}: the service stopped.\n${this.log.slice(-4000)}`)
      }
      if (Date.now() > end) throw new Error(`${what}\n${this.log.slice(-4000)}`)
      await new Promise((done) => setTimeout(done, 100))
    }
  }

  stop(): void {
    this.process?.kill('SIGKILL')
  }
}

/**
 * A clean clone of the commit under test with its service jar, and QA's test-only plugin added to the
 * class path through Spring Boot's PropertiesLauncher (loader.path). No product file of the clone changes.
 * One clone and one jar serve every service process of a spec. The database points to a closed port (never
 * the owner's database) and Flyway is off. The web UI is not needed for the quote endpoint, so the jar is
 * built with -PskipWeb.
 */
export class QuoteServiceHarness {
  private readonly checkout: CleanCheckout
  private readonly rootDir: string
  private readonly jar: string
  private readonly pluginDir: string
  private readonly instances: QuoteServiceInstance[] = []
  private count = 0

  constructor(pluginSource: string) {
    this.checkout = new CleanCheckout()
    const build = this.checkout.gradle(':app:bootJar', '-PskipWeb')
    if (build.code !== 0) throw new Error(`bootJar failed: ${build.output.slice(-4000)}`)
    const libs = join(this.checkout.dir, 'app', 'build', 'libs')
    const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
    if (!jarName) throw new Error('no service jar in app/build/libs')
    this.jar = join(libs, jarName)
    this.rootDir = mkdtempSync(join(tmpdir(), 'dexagg-qa-43-'))
    this.pluginDir = join(this.rootDir, 'plugin')
    this.compilePlugin(pluginSource)
  }

  private compilePlugin(source: string): void {
    const unpacked = join(this.rootDir, 'unpacked')
    const classes = join(this.rootDir, 'classes')
    for (const dir of [unpacked, classes, this.pluginDir]) mkdirSync(dir)
    const unpack = run('jar', ['xf', this.jar], unpacked)
    if (unpack.code !== 0) throw new Error(`jar xf failed: ${unpack.output}`)
    const classPath = `${join(unpacked, 'BOOT-INF', 'classes')}:${join(unpacked, 'BOOT-INF', 'lib', '*')}`
    const compile = run('javac', ['-parameters', '-d', classes, '-cp', classPath, source], this.rootDir)
    if (compile.code !== 0) throw new Error(`javac failed: ${compile.output}`)
    const pack = run('jar', ['cf', join(this.pluginDir, 'qa-043-plugin.jar'), '-C', classes, '.'], this.rootDir)
    if (pack.code !== 0) throw new Error(`jar cf failed: ${pack.output}`)
  }

  /** Starts one more service process on its own free port. */
  async start(options: QuoteServiceOptions = {}): Promise<QuoteServiceInstance> {
    const workDir = join(this.rootDir, `instance-${++this.count}`)
    mkdirSync(workDir)
    const instance = new QuoteServiceInstance(this.jar, this.pluginDir, workDir)
    this.instances.push(instance)
    await instance.start(options)
    return instance
  }

  stop(): void {
    for (const instance of this.instances) instance.stop()
    rmSync(this.rootDir, { recursive: true, force: true })
    this.checkout.remove()
  }
}
