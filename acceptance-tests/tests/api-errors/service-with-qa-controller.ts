import { ChildProcess, spawn } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { CleanCheckout, run } from '../gradle-build/gradle-build'

const DEFAULT_CONTROLLER_SOURCE = join(__dirname, 'qa-controller', 'dexagg', 'app', 'qa028', 'Qa028Controller.java')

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

/**
 * The service jar of a clean checkout, started from the outside with `java`,
 * with QA's test-only controller added to the class path through Spring Boot's
 * PropertiesLauncher (`loader.path`). The product jar is not changed.
 * The database points to a closed port (never the owner's database) and Flyway is off.
 */
export class ServiceWithQaController {
  private readonly checkout: CleanCheckout
  private readonly workDir: string
  private readonly jar: string
  private process?: ChildProcess
  private log = ''
  baseUrl = ''

  private readonly controllerSource: string

  constructor(controllerSource: string = DEFAULT_CONTROLLER_SOURCE) {
    this.controllerSource = controllerSource
    this.checkout = new CleanCheckout()
    const build = this.checkout.gradle(':app:bootJar')
    if (build.code !== 0) throw new Error(`bootJar failed: ${build.output.slice(-4000)}`)
    const libs = join(this.checkout.dir, 'app', 'build', 'libs')
    const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
    if (!jarName) throw new Error('no service jar in app/build/libs')
    this.jar = join(libs, jarName)
    this.workDir = mkdtempSync(join(tmpdir(), 'dexagg-qa-28-'))
    this.compileController()
  }

  private compileController(): void {
    const unpacked = join(this.workDir, 'unpacked')
    const classes = join(this.workDir, 'classes')
    const plugin = join(this.workDir, 'plugin')
    for (const dir of [unpacked, classes, plugin]) mkdirSync(dir)
    const unpack = run('jar', ['xf', this.jar], unpacked)
    if (unpack.code !== 0) throw new Error(`jar xf failed: ${unpack.output}`)
    const classPath = `${join(unpacked, 'BOOT-INF', 'classes')}:${join(unpacked, 'BOOT-INF', 'lib', '*')}`
    const compile = run('javac', ['-parameters', '-d', classes, '-cp', classPath, this.controllerSource], this.workDir)
    if (compile.code !== 0) throw new Error(`javac failed: ${compile.output}`)
    const pack = run('jar', ['cf', join(plugin, 'qa-028-controller.jar'), '-C', classes, '.'], this.workDir)
    if (pack.code !== 0) throw new Error(`jar cf failed: ${pack.output}`)
  }

  /** Starts the service and waits, with a time limit, until it has started. */
  async start(): Promise<void> {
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
    this.process = spawn(
      'java',
      [
        `-Dloader.path=${join(this.workDir, 'plugin')}`,
        '-cp',
        this.jar,
        'org.springframework.boot.loader.launch.PropertiesLauncher',
        '--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/qa-none',
        '--spring.flyway.enabled=false',
        `--server.port=${port}`,
        `--spring.config.additional-location=file:${settings}`,
      ],
      { cwd: this.workDir, env },
    )
    this.process.stdout?.on('data', (chunk) => (this.log += chunk.toString()))
    this.process.stderr?.on('data', (chunk) => (this.log += chunk.toString()))
    this.baseUrl = `http://127.0.0.1:${port}`
    await this.waitFor(() => /Started \S+ in /.test(this.log), 90_000, 'the service did not start')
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
    rmSync(this.workDir, { recursive: true, force: true })
    this.checkout.remove()
  }
}
