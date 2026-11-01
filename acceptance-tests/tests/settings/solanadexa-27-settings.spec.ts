import { expect, test } from '@playwright/test'
import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync } from 'node:fs'
import { run } from '../gradle-build/gradle-build'
import { ownerYaml, Provider, ServiceJar, StartResult } from './service-jar'

// SOLANADEXA-27 — Settings binding and start checks (architecture.md 3.1, 3.2).
// The tests build the service jar once from a clean clone of the commit under
// test, then start it with `java -jar`, as the owner or production would. Owner
// values come from a settings file outside the jar or from environment
// variables, never from the profile `test` (technical-standards.md 7).

const SECRET = 'QA-SECRET-KEY-27'
const FREE_A: Provider = { name: 'free-a', url: `https://free-a.example/${SECRET}-A`, kind: 'FREE' }
const FREE_B: Provider = { name: 'free-b', url: `https://free-b.example/${SECRET}-B`, kind: 'FREE', wsUrl: `wss://free-b.example/${SECRET}-WSB` }
const PAID: Provider = { name: 'paid-backup', url: `https://paid.example/${SECRET}-P`, kind: 'PAID', wsUrl: `wss://paid.example/${SECRET}-WSP` }
const WARN_NO_WS = /WARN.*ws-url/

const DURATIONS: [group: string, key: string][] = [
  ['rpc', 'request-timeout'],
  ['rpc', 'scan-timeout'],
  ['rpc', 'probe-interval'],
  ['rpc', 'stream-silence-limit'],
  ['indexing', 'freshness-limit'],
  ['indexing', 'full-read-time'],
  ['indexing', 'discovery-interval'],
  ['indexing', 'registry-sweep-time'],
  ['indexing', 'price-interval'],
  ['indexing', 'publish-interval'],
]

function keyPattern(key: string): RegExp {
  // `dexagg.rpc.providers.url` also matches `dexagg.rpc.providers[1].url`.
  const escaped = key.replace(/\./g, '\\.').replace('providers\\.', 'providers(\\[\\d+\\])?\\.')
  return new RegExp(escaped)
}

function expectStopNamingKey(result: StartResult, key: string): void {
  expect(result.code, result.output.slice(-3000)).not.toBe(0)
  expect(result.started, 'the service did not start').toBe(false)
  expect(result.output, `the message names ${key}`).toMatch(keyPattern(key))
}

/** The key with the provider's place in the list, for example `dexagg.rpc.providers[0].kind`. */
function expectStopNamingIndexedKey(result: StartResult, key: string): void {
  expect(result.code, result.output.slice(-3000)).not.toBe(0)
  expect(result.started, 'the service did not start').toBe(false)
  expect(result.output, `the message names ${key}`).toContain(key)
}

/** 3.2 "Plain message": no exception class name, no inner Java error text, no stack trace. */
function expectPlainMessage(result: StartResult): void {
  const at = result.output.indexOf('APPLICATION FAILED TO START')
  const message = at >= 0 ? result.output.slice(at) : result.output
  expect(message, 'no exception class name in the message').not.toMatch(/Exception|Error:/)
  expect(message, 'no inner Java error text in the message').not.toMatch(/\bjava\.|kotlin\.|dexagg\.app\.settings\.|<init>/)
  expect(result.output, 'no stack trace').not.toMatch(/^\s+at [\w.$]+\(/m)
}

function expectStarted(result: StartResult): void {
  expect(result.started, result.output.slice(-3000)).toBe(true)
  expect(result.failedToStart).toBe(false)
}

function expectNoSecret(result: StartResult): void {
  expect(result.output.includes(SECRET), 'no provider url or ws-url in the output').toBe(false)
}

let service: ServiceJar

test.beforeAll(() => {
  service = new ServiceJar()
})

test.afterAll(() => service?.remove())

test.describe('SOLANADEXA-27 settings from the outside', () => {
  test('Q-027-1 a start without the owner settings stops with "provider list is empty" (What to Build, 3.2)', () => {
    const result = service.start()
    expectStopNamingKey(result, 'dexagg.rpc.providers')
    expect(result.output).toMatch(/provider list is empty/i)
  })

  test('Q-027-2 SOLANADEXA-10 AC 1: a provider added in the settings file is used after a restart, same jar', () => {
    const jarHash = createHash('sha256').update(readFileSync(service.jar)).digest('hex')
    const file = service.settingsFile(ownerYaml([FREE_A]))
    const before = service.start({ file })
    expectStarted(before)
    expect(before.output, 'no provider has a ws-url: WARN').toMatch(WARN_NO_WS)

    writeFileSync(file, ownerYaml([FREE_A, PAID]))
    const after = service.start({ file })
    expectStarted(after)
    expect(after.output, 'the added provider has a ws-url: no WARN').not.toMatch(WARN_NO_WS)
    expectNoSecret(before)
    expectNoSecret(after)
    expect(createHash('sha256').update(readFileSync(service.jar)).digest('hex'), 'no new build').toBe(jarHash)
  })

  test('Q-027-3 SOLANADEXA-10 AC 1: a provider removed from the settings file is gone after a restart', () => {
    const file = service.settingsFile(ownerYaml([FREE_A, FREE_B]))
    const before = service.start({ file })
    expectStarted(before)
    expect(before.output).not.toMatch(WARN_NO_WS)

    writeFileSync(file, ownerYaml([FREE_A]))
    const after = service.start({ file })
    expectStarted(after)
    expect(after.output, 'the only provider with a ws-url was removed: WARN').toMatch(WARN_NO_WS)

    writeFileSync(file, ownerYaml([]))
    expectStopNamingKey(service.start({ file }), 'dexagg.rpc.providers')
  })

  test('Q-027-4 SOLANADEXA-10 AC 1: a provider changed in the settings file is used after a restart', () => {
    const file = service.settingsFile(ownerYaml([FREE_A, FREE_B]))
    expectStarted(service.start({ file }))

    writeFileSync(file, ownerYaml([FREE_A, { ...FREE_B, wsUrl: undefined }]))
    const noWs = service.start({ file })
    expectStarted(noWs)
    expect(noWs.output, 'changed provider has no ws-url now: WARN').toMatch(WARN_NO_WS)

    writeFileSync(file, ownerYaml([FREE_A, { ...FREE_B, name: 'free-a' }]))
    const renamed = service.start({ file })
    expectStopNamingKey(renamed, 'dexagg.rpc.providers')
    expectNoSecret(renamed)
  })

  test('Q-027-5 SOLANADEXA-11 AC 3, SOLANADEXA-13 AC 3: liquidity, freshness, full read and hop limits are read from the settings file', () => {
    const limits = (liquidity: string, freshness: string, fullRead: string, hops: string) =>
      ownerYaml([FREE_A], {
        indexing: { 'liquidity-limit-usd': liquidity, 'freshness-limit': freshness, 'full-read-time': fullRead },
        routing: { 'hop-limit': hops },
      })
    const file = service.settingsFile(limits('25000.50', '5s', '30m', '1'))
    expectStarted(service.start({ file }))

    const cases: [string, string][] = [
      [limits('-1', '5s', '30m', '1'), 'dexagg.indexing.liquidity-limit-usd'],
      [limits('25000.50', '0s', '30m', '1'), 'dexagg.indexing.freshness-limit'],
      [limits('25000.50', '5s', '0s', '1'), 'dexagg.indexing.full-read-time'],
      [limits('25000.50', '5s', '30m', '0'), 'dexagg.routing.hop-limit'],
    ]
    for (const [yaml, key] of cases) {
      writeFileSync(file, yaml)
      expectStopNamingKey(service.start({ file }), key)
    }
    writeFileSync(file, limits('0', '1ms', '1ms', '5'))
    expectStarted(service.start({ file }))
  })

  test.describe('Q-027-6 each provider check of 3.2 stops the start and names the key', () => {
    const cases: [id: string, title: string, providers: Provider[], key: string][] = [
      ['a', 'two providers with the same name', [FREE_A, { ...FREE_B, name: FREE_A.name }], 'dexagg.rpc.providers'],
      ['b', 'url with scheme ftp', [{ ...FREE_A, url: `ftp://free-a.example/${SECRET}` }], 'dexagg.rpc.providers.url'],
      ['c', 'url that is not an address', [{ ...FREE_A, url: `not an address ${SECRET}` }], 'dexagg.rpc.providers.url'],
      ['d', 'url with a ws scheme', [{ ...FREE_A, url: `wss://free-a.example/${SECRET}` }], 'dexagg.rpc.providers.url'],
      ['e', 'empty url', [{ ...FREE_A, url: '' }], 'dexagg.rpc.providers.url'],
      ['f', 'ws-url with scheme https', [{ ...FREE_B, wsUrl: `https://free-b.example/${SECRET}` }], 'dexagg.rpc.providers.ws-url'],
      ['g', 'ws-url that is not an address', [{ ...FREE_B, wsUrl: `%%% ${SECRET}` }], 'dexagg.rpc.providers.ws-url'],
      ['h', 'max-accounts 0', [{ ...FREE_A, maxAccounts: '0' }], 'dexagg.rpc.providers.max-accounts'],
      ['i', 'max-accounts 101', [{ ...FREE_A, maxAccounts: '101' }], 'dexagg.rpc.providers.max-accounts'],
      ['j', 'max-accounts -1', [{ ...FREE_A, maxAccounts: '-1' }], 'dexagg.rpc.providers.max-accounts'],
      ['k', 'kind GOLD', [{ ...FREE_A, kind: 'GOLD' }], 'dexagg.rpc.providers.kind'],
      ['l', 'kind empty', [{ ...FREE_A, kind: '' }], 'dexagg.rpc.providers.kind'],
    ]
    for (const [id, title, providers, key] of cases) {
      test(`Q-027-6${id} ${title} -> ${key}`, () => {
        const result = service.start({ file: service.settingsFile(ownerYaml(providers)) })
        expectStopNamingKey(result, key)
        expectNoSecret(result)
        expect(result.output, 'no inner details such as a Java exception in the message').not.toContain('NullPointerException')
      })
    }

    test('Q-027-6m no kind field -> dexagg.rpc.providers.kind', () => {
      const yaml = ownerYaml([FREE_A]).replace(/^ +kind: .*\n/m, '')
      const result = service.start({ file: service.settingsFile(yaml) })
      expectStopNamingKey(result, 'dexagg.rpc.providers.kind')
      expect(result.output, 'no inner details such as a Java exception in the message').not.toContain('NullPointerException')
      expectNoSecret(result)
    })

    test('Q-027-6n no name field -> dexagg.rpc.providers[0].name, plain message', () => {
      const yaml = ownerYaml([FREE_A]).replace(/- name: .*\n +url:/, '- url:')
      const result = service.start({ file: service.settingsFile(yaml) })
      expectStopNamingIndexedKey(result, 'dexagg.rpc.providers[0].name')
      expectPlainMessage(result)
      expectNoSecret(result)
    })

    // Round 2: the rules of 3.2 "Which key the message names" and "Plain message".
    const indexed: [id: string, title: string, yaml: () => string, key: string][] = [
      ['o', 'kind empty, second provider', () => ownerYaml([FREE_B, { ...FREE_A, kind: '' }]), 'dexagg.rpc.providers[1].kind'],
      ['p', 'no kind field, plain message', () => ownerYaml([FREE_A]).replace(/^ +kind: .*\n/m, ''), 'dexagg.rpc.providers[0].kind'],
      ['q', 'empty name', () => ownerYaml([{ ...FREE_A, name: '' }]), 'dexagg.rpc.providers[0].name'],
      ['r', 'no name field, second provider', () => ownerYaml([FREE_B, FREE_A]).replace(/- name: "free-a"\n +url:/, '- url:'), 'dexagg.rpc.providers[1].name'],
      ['s', 'no url field', () => ownerYaml([FREE_A]).replace(/^ +url: .*\n/m, ''), 'dexagg.rpc.providers[0].url'],
      ['t', 'empty url, plain message', () => ownerYaml([{ ...FREE_A, url: '' }]), 'dexagg.rpc.providers[0].url'],
      ['u', 'kind GOLD, plain message', () => ownerYaml([{ ...FREE_A, kind: 'GOLD' }]), 'dexagg.rpc.providers[0].kind'],
      ['v', 'kind FREEE (one letter more)', () => ownerYaml([{ ...FREE_A, kind: 'FREEE' }]), 'dexagg.rpc.providers[0].kind'],
    ]
    for (const [id, title, yaml, key] of indexed) {
      test(`Q-027-6${id} ${title} -> ${key}`, () => {
        const result = service.start({ file: service.settingsFile(yaml()) })
        expectStopNamingIndexedKey(result, key)
        expectPlainMessage(result)
        expectNoSecret(result)
      })
    }
  })

  test.describe('Q-027-7 each limit check of 3.2 stops the start and names the key', () => {
    const cases: [title: string, group: string, key: string, value: string][] = [
      ['liquidity-limit-usd -0.01', 'indexing', 'liquidity-limit-usd', '-0.01'],
      ['read-concurrency 0', 'indexing', 'read-concurrency', '0'],
      ['read-concurrency -1', 'indexing', 'read-concurrency', '-1'],
      ['hop-limit 0', 'routing', 'hop-limit', '0'],
      ['hop-limit -1', 'routing', 'hop-limit', '-1'],
    ]
    for (const [group, key] of DURATIONS) {
      cases.push([`${key} 0s`, group, key, '0s'], [`${key} -1s`, group, key, '-1s'])
    }
    cases.forEach(([title, group, key, value], index) => {
      test(`Q-027-7.${index + 1} ${title} -> dexagg.${group}.${key}`, () => {
        const result = service.start({ file: service.settingsFile(ownerYaml([FREE_A], { [group]: { [key]: value } })) })
        expectStopNamingKey(result, `dexagg.${group}.${key}`)
        expectNoSecret(result)
      })
    })
  })

  test.describe('Q-027-8 an anchor mint that is not a valid Solana address stops the start and names the key', () => {
    const usdc = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v'
    const cases: [title: string, mint: string][] = [
      ['a sign that is not base58 (0)', `0${usdc.slice(1)}`],
      ['a sign that is not base58 (l)', `l${usdc.slice(1)}`],
      ['31 bytes', '1'.repeat(31)],
      ['33 bytes', '1'.repeat(33)],
      ['empty text', ''],
      ['too long text', usdc + usdc],
    ]
    for (const [title, mint] of cases) {
      test(`Q-027-8 ${title}`, () => {
        const result = service.start({ file: service.settingsFile(ownerYaml([FREE_A], { pricing: { 'usd-anchor-mints': [usdc, mint] } })) })
        expectStopNamingKey(result, 'dexagg.pricing.usd-anchor-mints')
      })
    }
  })

  test('Q-027-9 values at the edge of each limit are allowed (3.2)', () => {
    const file = service.settingsFile(
      ownerYaml(
        [
          { ...FREE_A, url: `http://free-a.example/${SECRET}`, maxAccounts: '1' },
          { ...FREE_B, wsUrl: `ws://free-b.example/${SECRET}`, maxAccounts: '100' },
          { ...PAID, kind: 'PAID' },
        ],
        {
          indexing: {
            'liquidity-limit-usd': '0',
            'read-concurrency': '1',
            ...Object.fromEntries(DURATIONS.filter(([g]) => g === 'indexing').map(([, k]) => [k, '1ms'])),
          },
          routing: { 'hop-limit': '1' },
          pricing: { 'usd-anchor-mints': ['1'.repeat(32), 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB'] },
        },
      ).replace('  rpc:\n', `  rpc:\n${DURATIONS.filter(([g]) => g === 'rpc').map(([, k]) => `    ${k}: 1ms\n`).join('')}`),
    )
    const result = service.start({ file })
    expectStarted(result)
    expectNoSecret(result)
  })

  test('Q-027-10 a bad provider url or ws-url is never in the failure message or the log (Technical AC 2)', () => {
    const bad: Provider[][] = [
      [{ ...FREE_A, url: `ftp://user:${SECRET}@free-a.example/x` }],
      [{ ...FREE_A, url: `https://free a.example/${SECRET}` }],
      [{ ...FREE_A, url: `https://[${SECRET}` }],
      [{ ...FREE_B, wsUrl: `http://free-b.example/${SECRET}` }],
      [{ ...FREE_B, wsUrl: `wss://[${SECRET}` }],
      [FREE_A, { ...FREE_B, name: FREE_A.name }],
      [{ ...FREE_A, kind: 'GOLD' }],
      [{ ...FREE_A, maxAccounts: '0' }],
    ]
    for (const providers of bad) {
      const result = service.start({ file: service.settingsFile(ownerYaml(providers)) })
      expect(result.started, result.output.slice(-2000)).toBe(false)
      expectNoSecret(result)
    }
    // A good start does not log the provider addresses either (technical-standards.md 6).
    const good = service.start({ file: service.settingsFile(ownerYaml([FREE_A, FREE_B, PAID])) })
    expectStarted(good)
    expectNoSecret(good)
  })

  test('Q-027-11 an environment variable overrides a value of application.yaml (Technical AC 3)', () => {
    const file = service.settingsFile(ownerYaml([FREE_A]))
    expectStarted(service.start({ file }))
    expectStopNamingKey(service.start({ file, env: { DEXAGG_ROUTING_HOP_LIMIT: '0' } }), 'dexagg.routing.hop-limit')
    expectStopNamingKey(service.start({ file, env: { DEXAGG_INDEXING_FRESHNESS_LIMIT: '0s' } }), 'dexagg.indexing.freshness-limit')
    expectStarted(service.start({ file, env: { DEXAGG_ROUTING_HOP_LIMIT: '1' } }))
  })

  test('Q-027-15 kind in any letter case starts: free, Free, FREE, paid, Paid (3.2 "kind")', () => {
    for (const [free, paid] of [['free', 'paid'], ['Free', 'Paid'], ['FREE', 'PAID'], ['fReE', 'pAiD']]) {
      const result = service.start({ file: service.settingsFile(ownerYaml([{ ...FREE_A, kind: free }, { ...PAID, kind: paid }])) })
      expectStarted(result)
      expectNoSecret(result)
    }
  })

  test('Q-027-16 a provider host with _ stops the start as "not an http or https address"; an IP host starts (3.2)', () => {
    const url = service.start({ file: service.settingsFile(ownerYaml([{ ...FREE_A, url: `https://my_node.example/${SECRET}` }])) })
    expectStopNamingIndexedKey(url, 'dexagg.rpc.providers[0].url')
    expect(url.output).toMatch(/not an http or https address/i)
    expectPlainMessage(url)
    expectNoSecret(url)

    const ws = service.start({ file: service.settingsFile(ownerYaml([{ ...FREE_B, wsUrl: `wss://my_node.example/${SECRET}` }])) })
    expectStopNamingIndexedKey(ws, 'dexagg.rpc.providers[0].ws-url')
    expectPlainMessage(ws)
    expectNoSecret(ws)

    const ip = service.start({
      file: service.settingsFile(ownerYaml([{ ...FREE_A, url: `https://127.0.0.1:8899/${SECRET}`, wsUrl: `wss://10.0.0.1/${SECRET}` }])),
    })
    expectStarted(ip)
    expectNoSecret(ip)
  })

  test('Q-027-12 the provider list can be set by environment variables only (production, ADR-007)', () => {
    const env = {
      DEXAGG_RPC_PROVIDERS_0_NAME: 'env-free',
      DEXAGG_RPC_PROVIDERS_0_URL: `https://env.example/${SECRET}`,
      DEXAGG_RPC_PROVIDERS_0_KIND: 'FREE',
    }
    const ok = service.start({ env })
    expectStarted(ok)
    expectNoSecret(ok)
    const bad = service.start({ env: { ...env, DEXAGG_RPC_PROVIDERS_0_URL: `ftp://env.example/${SECRET}` } })
    expectStopNamingKey(bad, 'dexagg.rpc.providers.url')
    expectNoSecret(bad)
  })
})

test.describe('SOLANADEXA-27 settings files', () => {
  const read = (path: string) => readFileSync(`${service.checkout.dir}/${path}`, 'utf8')
  const KEYS_31 = [
    'providers', 'request-timeout', 'scan-timeout', 'probe-interval', 'stream-silence-limit',
    'liquidity-limit-usd', 'freshness-limit', 'full-read-time', 'discovery-interval', 'registry-sweep-time',
    'price-interval', 'publish-interval', 'read-concurrency', 'hop-limit', 'usd-anchor-mints',
  ]

  test('Q-027-13 application.yaml holds the 3.1 defaults, an empty provider list, and no secret', () => {
    const yaml = read('app/src/main/resources/application.yaml')
    for (const key of KEYS_31) expect(yaml, `application.yaml has ${key}`).toContain(`${key}:`)
    expect(yaml).toMatch(/providers:\s*\[\s*\]/)
    expect(yaml).not.toMatch(/(https?|wss?):\/\/(?!localhost)/)
    expect(yaml).toContain('EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v')
    expect(yaml).toContain('Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB')
    const defaults: [string, string][] = [
      ['request-timeout', '3s'], ['scan-timeout', '5m'], ['probe-interval', '5s'], ['stream-silence-limit', '2s'],
      ['liquidity-limit-usd', '10000'], ['freshness-limit', '10s'], ['full-read-time', '20m'],
      ['discovery-interval', '6h'], ['registry-sweep-time', '24h'], ['price-interval', '60s'],
      ['publish-interval', '1s'], ['read-concurrency', '6'], ['hop-limit', '3'],
    ]
    for (const [key, value] of defaults) expect(yaml, `default of ${key}`).toMatch(new RegExp(`${key}:\\s*"?${value}"?\\s*(#.*)?$`, 'm'))
  })

  test('Q-027-14 application-test.example.yml has every key and placeholder addresses only; application-test.yml is git-ignored', () => {
    const example = read('app/src/main/resources/application-test.example.yml')
    for (const key of [...KEYS_31, 'name:', 'url:', 'kind:', 'ws-url:', 'max-accounts:']) expect(example, `example has ${key}`).toContain(key.endsWith(':') ? key : `${key}:`)
    const addresses = example.match(/(https?|wss?):\/\/\S+/g) ?? []
    expect(addresses.length).toBeGreaterThan(0)
    for (const address of addresses) expect(address, 'placeholder, not a real key').toMatch(/example|<your-key>|localhost/)
    expect(example).toMatch(/FREE/)
    expect(example).toMatch(/PAID/)
    const ignored = run('git', ['check-ignore', 'app/src/main/resources/application-test.yml'], service.checkout.dir)
    expect(ignored.code, 'application-test.yml is git-ignored').toBe(0)
    const tracked = run('git', ['ls-files', 'app/src/main/resources/application-test.yml'], service.checkout.dir)
    expect(tracked.output.trim()).toBe('')
  })
})
