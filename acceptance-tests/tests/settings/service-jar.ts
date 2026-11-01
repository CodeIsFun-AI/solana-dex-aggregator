import { spawnSync } from 'node:child_process'
import { mkdtempSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { CleanCheckout } from '../gradle-build/gradle-build'

/**
 * Settings that keep a start away from any real system: the database points to
 * a closed port (never the owner's database), Flyway is off, and no web server
 * runs, so a start that passes the settings checks ends by itself.
 */
export const ISOLATION_ARGS = [
  '--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/qa-none',
  '--spring.flyway.enabled=false',
  '--spring.main.web-application-type=none',
]

export interface StartResult {
  code: number
  output: string
  started: boolean
  failedToStart: boolean
}

/** The service jar of a clean checkout, started from the outside with `java -jar`. */
export class ServiceJar {
  readonly checkout: CleanCheckout
  readonly jar: string
  private readonly settingsDir: string
  private fileCount = 0

  constructor() {
    this.checkout = new CleanCheckout()
    const build = this.checkout.gradle(':app:bootJar')
    if (build.code !== 0) throw new Error(`bootJar failed: ${build.output.slice(-4000)}`)
    const libs = join(this.checkout.dir, 'app', 'build', 'libs')
    const jarName = readdirSync(libs).find((name) => name.endsWith('.jar') && !name.endsWith('-plain.jar'))
    if (!jarName) throw new Error('no service jar in app/build/libs')
    this.jar = join(libs, jarName)
    this.settingsDir = mkdtempSync(join(tmpdir(), 'dexagg-qa-settings-'))
  }

  /** Writes an owner settings file outside the jar and returns its path. */
  settingsFile(yaml: string): string {
    this.fileCount += 1
    const path = join(this.settingsDir, `owner-${this.fileCount}.yml`)
    writeFileSync(path, yaml)
    return path
  }

  /** Starts the jar with an owner settings file (optional), more arguments, and more environment variables. */
  start(options: { file?: string; args?: string[]; env?: Record<string, string> } = {}): StartResult {
    const args = ['-jar', this.jar, ...ISOLATION_ARGS]
    if (options.file) args.push(`--spring.config.additional-location=file:${options.file}`)
    args.push(...(options.args ?? []))
    const env: Record<string, string> = {}
    for (const [key, value] of Object.entries(process.env)) {
      if (value !== undefined && !key.startsWith('DEXAGG_') && !key.startsWith('SPRING_')) env[key] = value
    }
    Object.assign(env, options.env ?? {})
    const result = spawnSync('java', args, {
      cwd: this.settingsDir,
      encoding: 'utf8',
      env,
      timeout: 90_000,
      maxBuffer: 64 * 1024 * 1024,
    })
    if (result.error && (result.error as NodeJS.ErrnoException).code !== 'ETIMEDOUT') throw result.error
    const output = `${result.stdout ?? ''}\n${result.stderr ?? ''}`
    return {
      code: result.status ?? -1,
      output,
      started: /Started \S+ in /.test(output),
      failedToStart: output.includes('APPLICATION FAILED TO START'),
    }
  }

  remove(): void {
    rmSync(this.settingsDir, { recursive: true, force: true })
    this.checkout.remove()
  }
}

export interface Provider {
  name: string
  url: string
  kind: string
  wsUrl?: string
  maxAccounts?: string
}

/** One YAML document with the given providers and more `dexagg` blocks. */
export function ownerYaml(providers: Provider[], extra: Record<string, Record<string, string | string[]>> = {}): string {
  const lines = ['dexagg:', '  rpc:']
  if (providers.length === 0) lines.push('    providers: []')
  else {
    lines.push('    providers:')
    for (const p of providers) {
      lines.push(`      - name: "${p.name}"`, `        url: "${p.url}"`, `        kind: "${p.kind}"`)
      if (p.wsUrl !== undefined) lines.push(`        ws-url: "${p.wsUrl}"`)
      if (p.maxAccounts !== undefined) lines.push(`        max-accounts: ${p.maxAccounts}`)
    }
  }
  const groups = Object.entries(extra).sort(([a], [b]) => (a === 'rpc' ? -1 : b === 'rpc' ? 1 : 0))
  for (const [group, values] of groups) {
    const header = group === 'rpc' ? null : `  ${group}:`
    if (header) lines.push(header)
    for (const [key, value] of Object.entries(values)) {
      if (Array.isArray(value)) {
        lines.push(`    ${key}:`)
        for (const item of value) lines.push(`      - "${item}"`)
      } else lines.push(`    ${key}: ${value}`)
    }
  }
  return `${lines.join('\n')}\n`
}
