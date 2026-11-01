import { expect, test } from '@playwright/test'
import { createConnection } from 'node:net'
import { CleanCheckout, linesNaming, tail } from './gradle-build'

// SOLANADEXA-26 — Gradle multi-module build and Spring Boot start.
// Every test works on a fresh clone of the commit under test, from the outside:
// it runs the Gradle wrapper as a team member would, and reads the build output.

const MODULES = ['core', 'solana-rpc', 'solana-dex', 'app', 'test-support:fake-rpc']

function portIsOpen(host: string, port: number): Promise<boolean> {
  return new Promise((resolvePromise) => {
    const socket = createConnection({ host, port })
    socket.setTimeout(2000)
    socket.once('connect', () => {
      socket.destroy()
      resolvePromise(true)
    })
    socket.once('error', () => resolvePromise(false))
    socket.once('timeout', () => {
      socket.destroy()
      resolvePromise(false)
    })
  })
}

test.describe('SOLANADEXA-26 clean build', () => {
  test.describe.configure({ mode: 'serial' })

  let checkout: CleanCheckout
  let buildCode = -1
  let buildOutput = ''

  test.beforeAll(() => {
    checkout = new CleanCheckout()
    const result = checkout.gradle('build')
    buildCode = result.code
    buildOutput = result.output
  })

  test.afterAll(() => checkout?.remove())

  test('Q-026-1 ./gradlew build passes on a clean checkout (Technical AC 1)', () => {
    expect(buildCode, tail(buildOutput)).toBe(0)
    expect(buildOutput).toContain('BUILD SUCCESSFUL')
    for (const module of MODULES) {
      expect(buildOutput, `module ${module} is built`).toContain(`> Task :${module}:build`)
    }
    const version = checkout.gradle('--version')
    expect(version.output).toMatch(/Gradle 9\.\d+/)
  })

  test('Q-026-10 integration test starts Spring on Testcontainers postgres:18, schema and Flyway history in dexagg (Technical AC 3)', () => {
    expect(buildCode, tail(buildOutput)).toBe(0)
    const resultDir = 'app/build/test-results/test'
    const reports = checkout.listFiles(resultDir).filter((name) => /IntegrationTest.*\.xml$/.test(name))
    expect(reports.length, 'app has an integration test report').toBeGreaterThan(0)
    const xml = reports.map((name) => checkout.readFile(`${resultDir}/${name}`)).join('\n')
    expect(buildOutput, 'the app tests really ran in this build').toMatch(/> Task :app:test\s*\n/)
    expect(xml).toMatch(/failures="0"/)
    expect(xml).toMatch(/errors="0"/)
    expect(xml).toMatch(/skipped="0"/)
    expect(xml).not.toMatch(/failures="[1-9]/)
    expect(xml).not.toMatch(/errors="[1-9]/)
    expect(xml).not.toMatch(/skipped="[1-9]/)
    expect(xml, 'the test names the schema dexagg').toMatch(/testcase name="[^"]*schema dexagg[^"]*"/i)
    expect(xml, 'the test names the Flyway history table').toMatch(/testcase name="[^"]*(Flyway|history)[^"]*"/i)
    expect(xml, 'the database is a postgres:18 container').toContain('postgres:18')
    expect(xml, 'Flyway ran in the schema dexagg').toMatch(/Migrating schema "dexagg" to version "1/)
    expect(xml).toMatch(/Successfully applied 1 migration to schema "dexagg"/)
  })

  test('Q-026-11 no test uses the owner database or the Spring profile test (Technical AC 4)', async () => {
    expect(buildCode, tail(buildOutput)).toBe(0)
    // The owner's database is on localhost:5432. Here nothing listens there,
    // so a passing build cannot have used it.
    expect(await portIsOpen('127.0.0.1', 5432)).toBe(false)
    const resultDir = 'app/build/test-results/test'
    const xml = checkout
      .listFiles(resultDir)
      .filter((name) => name.endsWith('.xml'))
      .map((name) => checkout.readFile(`${resultDir}/${name}`))
      .join('\n')
    expect(xml).not.toMatch(/profiles? (is|are) active: .*"test"/)
    expect(xml).not.toContain('localhost:5432/postgres')
  })
})

test.describe('SOLANADEXA-26 module border check', () => {
  let checkout: CleanCheckout

  test.beforeEach(() => {
    checkout = new CleanCheckout()
  })

  test.afterEach(() => checkout?.remove())

  const forbidden: { id: string; module: string; uses: string }[] = [
    { id: 'Q-026-2', module: 'core', uses: 'solana-dex' },
    { id: 'Q-026-3', module: 'solana-rpc', uses: 'core' },
    { id: 'Q-026-4', module: 'solana-dex', uses: 'solana-rpc' },
    { id: 'Q-026-5', module: 'test-support/fake-rpc', uses: 'core' },
    { id: 'Q-026-6', module: 'core', uses: 'test-support:fake-rpc' },
  ]

  for (const edge of forbidden) {
    test(`${edge.id} ${edge.module} using ${edge.uses} fails the build, naming both modules (Technical AC 2)`, () => {
      checkout.addDependencies(edge.module, `implementation(project(":${edge.uses}"))`)
      const result = checkout.gradle('build')
      expect(result.code, tail(result.output)).not.toBe(0)
      expect(result.output).toContain('BUILD FAILED')
      const moduleName = edge.module.replace('/', ':')
      const named = linesNaming(result.output, `:${moduleName}'`, `:${edge.uses}'`)
      expect(named.length, `a line names ':${moduleName}' and ':${edge.uses}'\n${tail(result.output)}`).toBeGreaterThan(0)
    })
  }

  test('Q-026-7 allowed module dependencies and fake-rpc in tests do not fail the build (architecture.md 2.2)', () => {
    checkout.addDependencies('solana-dex', 'implementation(project(":core"))')
    checkout.addDependencies(
      'app',
      'implementation(project(":core"))',
      'implementation(project(":solana-rpc"))',
      'implementation(project(":solana-dex"))',
    )
    checkout.addDependencies('core', 'testImplementation(project(":test-support:fake-rpc"))')
    checkout.addDependencies('solana-rpc', 'testImplementation(project(":test-support:fake-rpc"))')
    const result = checkout.gradle('build', '-x', 'test')
    expect(result.code, tail(result.output)).toBe(0)
    expect(result.output).toContain('> Task :core:checkModuleDependencies')
  })

  test('Q-026-8 core with an outside library fails the build; an outside test library does not (Technical AC 2, What to Build)', () => {
    const library = 'com.fasterxml.jackson.core:jackson-databind:2.20.0'
    checkout.addDependencies('core', `testImplementation("${library}")`)
    const testOnly = checkout.gradle('build', '-x', 'test')
    expect(testOnly.code, tail(testOnly.output)).toBe(0)

    checkout.addDependencies('core', `implementation("${library}")`)
    const result = checkout.gradle('build', '-x', 'test')
    expect(result.code, tail(result.output)).not.toBe(0)
    const named = linesNaming(result.output, 'core', 'jackson-databind')
    expect(named.length, tail(result.output)).toBeGreaterThan(0)
  })

  test('Q-026-9 a ktlint rule break fails the build in every Kotlin module (What to Build: Spotless)', () => {
    const packages: Record<string, string> = {
      core: 'dexagg.core',
      'solana-rpc': 'dexagg.solana.rpc',
      'solana-dex': 'dexagg.solana.dex',
      app: 'dexagg.app',
      'test-support/fake-rpc': 'dexagg.testsupport.fakerpc',
    }
    for (const [module, pkg] of Object.entries(packages)) {
      checkout.writeFile(
        `${module}/src/main/kotlin/${pkg.replace(/\./g, '/')}/QaBadFormat.kt`,
        `package ${pkg}\n\nfun   qaBadFormat( ) {   }\n`,
      )
    }
    const result = checkout.gradle('build', '-x', 'test', '--continue')
    expect(result.code, tail(result.output)).not.toBe(0)
    for (const module of Object.keys(packages)) {
      const task = `:${module.replace('/', ':')}:spotlessKotlinCheck`
      expect(result.output, `${task} fails`).toMatch(new RegExp(`Execution failed for task '${task}'`))
    }
  })

  test('Q-026-12 one JUnit Jupiter version (6.x) and kotlin.test and MockK in the tests of every module (What to Build, ADR-015)', () => {
    const versions = new Set<string>()
    for (const module of MODULES) {
      const result = checkout.gradle(`:${module}:dependencies`, '--configuration', 'testRuntimeClasspath')
      expect(result.code, tail(result.output)).toBe(0)
      // A line is "group:name:asked" or "group:name:asked -> resolved"; the resolved version counts.
      const jupiter = [...result.output.matchAll(/org\.junit\.jupiter:junit-jupiter-api:(\S+)(?: -> (\S+))?/g)]
      expect(jupiter.length, `${module} has JUnit Jupiter`).toBeGreaterThan(0)
      jupiter.forEach((match) => versions.add(match[2] ?? match[1]))
      expect(result.output, `${module} has kotlin-test`).toMatch(/org\.jetbrains\.kotlin:kotlin-test/)
      expect(result.output, `${module} has MockK`).toMatch(/io\.mockk:mockk/)
    }
    expect([...versions]).toHaveLength(1)
    expect([...versions][0]).toMatch(/^6\./)
  })

  test('Q-026-13 core compiles only with the Kotlin standard library (What to Build, architecture.md 2.2)', () => {
    const result = checkout.gradle(':core:dependencies', '--configuration', 'runtimeClasspath')
    expect(result.code, tail(result.output)).toBe(0)
    const libraries = [...result.output.matchAll(/^[+\\| -]*([\w.-]+:[\w.-]+):/gm)].map((match) => match[1])
    expect(libraries.length).toBeGreaterThan(0)
    for (const library of libraries) {
      expect(library).toMatch(/^org\.jetbrains(\.kotlin)?:(kotlin-stdlib.*|annotations)$/)
    }
  })
})
