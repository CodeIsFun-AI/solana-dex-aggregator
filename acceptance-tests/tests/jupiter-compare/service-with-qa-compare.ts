import { ChildProcess, spawn } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, rmSync } from 'node:fs'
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

/** Environment without the product's own settings variables. */
function cleanEnv(): Record<string, string> {
  const env: Record<string, string> = {}
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined && !key.startsWith('DEXAGG_') && !key.startsWith('SPRING_')) env[key] = value
  }
  return env
}

export interface CompareServiceOptions {
  /** QA075_MODE of the test-only plugin: FULL (default) or TOGGLE (the one-snapshot case). */
  mode?: 'FULL' | 'TOGGLE'
  /** `dexagg.jupiter.base-url`: QA's fake Jupiter. */
  jupiterUrl: string
  /** More Spring command-line arguments, for example --dexagg.jupiter.api-key=... */
  extraArgs?: string[]
}

/** One running service process of a comparison test group. */
export class CompareServiceInstance {
  private process?: ChildProcess
  private log = ''
  baseUrl = ''

  constructor(
    private readonly jar: string,
    private readonly pluginDir: string,
    private readonly workDir: string,
  ) {}

  /** Starts the service and waits, with a time limit, until it has started. */
  async start(options: CompareServiceOptions): Promise<void> {
    const port = await freePort()
    const args = [
      ...this.startArgs(),
      ...ISOLATION_ARGS,
      `--server.port=${port}`,
      `--dexagg.jupiter.base-url=${options.jupiterUrl}`,
      ...(options.extraArgs ?? []),
    ]
    this.process = spawn('java', args, {
      cwd: this.workDir,
      env: { ...cleanEnv(), QA075_MODE: options.mode ?? 'FULL' },
    })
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

  private startArgs(): string[] {
    return [
      `-Dloader.path=${this.pluginDir}`,
      '-Dloader.main=dexagg.app.qa075.Qa075App',
      '-cp',
      this.jar,
      'org.springframework.boot.loader.launch.PropertiesLauncher',
    ]
  }
}

/** Arguments that keep a start away from any real system: a closed database port (never the owner's). */
const ISOLATION_ARGS = [
  '--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/qa-none',
  '--spring.flyway.enabled=false',
  '--dexagg.rpc.providers[0].name=free-a',
  '--dexagg.rpc.providers[0].url=https://free-a.example/qa',
  '--dexagg.rpc.providers[0].kind=FREE',
]

/**
 * A clean clone of the commit under test with its service jar, and QA's test-only plugin added to the class
 * path through Spring Boot's PropertiesLauncher (technical-standards.md 10). The plugin starts the Spring
 * context without the indexer and publishes QA's market snapshot; no product file of the clone changes. One
 * clone and one jar serve every service process of a spec. The database points to a closed port (never the
 * owner's database) and Flyway is off. The web UI is not needed for the API, so the jar is built with -PskipWeb.
 */
export class CompareServiceHarness {
  private readonly checkout: CleanCheckout
  private readonly rootDir: string
  private readonly jar: string
  private readonly pluginDir: string
  private readonly instances: CompareServiceInstance[] = []
  private count = 0

  constructor() {
    this.checkout = new CleanCheckout()
    const build = this.checkout.gradle(':app:bootJar', '-PskipWeb')
    if (build.code !== 0) throw new Error(`bootJar failed: ${build.output.slice(-4000)}`)
    const libs = join(this.checkout.dir, 'app', 'build', 'libs')
    const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
    if (!jarName) throw new Error('no service jar in app/build/libs')
    this.jar = join(libs, jarName)
    this.rootDir = mkdtempSync(join(tmpdir(), 'dexagg-qa-75-'))
    this.pluginDir = join(this.rootDir, 'plugin')
    this.compilePlugin()
  }

  private compilePlugin(): void {
    const sources = ['Qa075App.java', 'Qa075Setup.java'].map((name) =>
      join(__dirname, 'qa-plugin', 'dexagg', 'app', 'qa075', name),
    )
    const unpacked = join(this.rootDir, 'unpacked')
    const classes = join(this.rootDir, 'classes')
    for (const dir of [unpacked, classes, this.pluginDir]) mkdirSync(dir, { recursive: true })
    const unpack = run('jar', ['xf', this.jar], unpacked)
    if (unpack.code !== 0) throw new Error(`jar xf failed: ${unpack.output}`)
    const classPath = `${join(unpacked, 'BOOT-INF', 'classes')}:${join(unpacked, 'BOOT-INF', 'lib', '*')}`
    const compile = run('javac', ['-parameters', '-d', classes, '-cp', classPath, ...sources], this.rootDir)
    if (compile.code !== 0) throw new Error(`javac failed: ${compile.output}`)
    const pack = run('jar', ['cf', join(this.pluginDir, 'qa-075-plugin.jar'), '-C', classes, '.'], this.rootDir)
    if (pack.code !== 0) throw new Error(`jar cf failed: ${pack.output}`)
  }

  /** Starts one more service process on its own free port. */
  async start(options: CompareServiceOptions): Promise<CompareServiceInstance> {
    const workDir = join(this.rootDir, `instance-${++this.count}`)
    mkdirSync(workDir)
    const instance = new CompareServiceInstance(this.jar, this.pluginDir, workDir)
    this.instances.push(instance)
    await instance.start(options)
    return instance
  }

  /** Starts the service with these arguments and expects the start to stop; gives its output and exit code. */
  async startExpectingStop(args: string[]): Promise<{ code: number; output: string }> {
    const workDir = join(this.rootDir, `stop-${++this.count}`)
    mkdirSync(workDir)
    const child = spawn(
      'java',
      [
        `-Dloader.path=${this.pluginDir}`,
        '-Dloader.main=dexagg.app.qa075.Qa075App',
        '-cp',
        this.jar,
        'org.springframework.boot.loader.launch.PropertiesLauncher',
        ...ISOLATION_ARGS,
        ...args,
      ],
      {
        cwd: workDir,
        env: cleanEnv(),
      },
    )
    let log = ''
    child.stdout?.on('data', (chunk) => (log += chunk.toString()))
    child.stderr?.on('data', (chunk) => (log += chunk.toString()))
    const code = await new Promise<number>((done, fail) => {
      const timer = setTimeout(() => {
        child.kill('SIGKILL')
        fail(new Error(`the service neither started nor stopped within 90 s.\n${log.slice(-4000)}`))
      }, 90_000)
      child.once('exit', (exitCode) => {
        clearTimeout(timer)
        done(exitCode ?? -1)
      })
    })
    return { code, output: log }
  }

  stop(): void {
    for (const instance of this.instances) instance.stop()
    rmSync(this.rootDir, { recursive: true, force: true })
    this.checkout.remove()
  }
}
