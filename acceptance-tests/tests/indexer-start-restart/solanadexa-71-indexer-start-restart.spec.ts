import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-71: indexer start, restart, and app wiring (architecture.md 7.8, 7.3, 7.5,
// 7.6, 7.7, 7.10, 5.4, 8.4; ADR-024; PD-10). The indexer has no HTTP API of its own, and the `acceptance` profile
// does not exist yet, so QA keeps two Kotlin test classes: an indexer-level one (start order, stream routing, saved
// spot prices, restart, saved-data failures) and an app-level one that starts the whole Spring Boot service with
// Testcontainers PostgreSQL and fake RPC providers and checks the REST API from outside. The spec copies both files
// into a clean clone of the commit under test and runs them there with Gradle; the clone is thrown away.

test.describe.configure({ mode: 'serial' })

const INDEXER_CLASS = 'dexagg.solana.indexer.qa071.Qa071IndexerTest'
const APP_CLASS = 'dexagg.app.qa071.Qa071AppTest'

const INDEXER_SCENARIOS: Array<[string, string]> = [
  ['Q-071-5', 'SOLANADEXA-11 AC 3 a restart with a new full read time reads the indexed pool again'],
  ['Q-071-11', 'with the store failing at step 5 the mark waits and a later flush writes it last'],
  ['Q-071-12', 'stop with a failing store ends without waiting and the saver logs the failed write at ERROR'],
  ['Q-071-13', 'a stream change of an indexed pool is one change read and no check, another pool one check, unknown added'],
  ['Q-071-14', 'the read time of a stream change is the stream received time when it is earlier'],
  ['Q-071-15', 'a pool that joins the indexed set gets a catch-up and a pool that leaves gets no more change reads'],
  ['Q-071-16', 'on the very first start the first scan pools get no liquidity check while a later pool gets one'],
  ['Q-071-17', 'R1-2 of SOLANADEXA-105 an anchor vault amount of a stream change reaches the registry'],
  ['Q-071-18', 'a restart prices token X from saved data and the catch-up amount replaces the saved amount'],
  ['Q-071-19', 'a restart keeps a saved indexed pool whose value comes only from wrapped SOL'],
  ['Q-071-21', 'a stream change of a price source saves its new spot price even though no amount changed'],
  ['Q-071-22', 'a refresh of an indexed pool saves a changed spot price even though no amount changed'],
  ['Q-071-23', 'the first start waits for a failed DEX scan and its pools get no liquidity check'],
  ['Q-071-24', 'stop during the wait of the first start ends it at once and notes no mark'],
  ['Q-071-25', 'the first snapshot after the first indexing holds every indexed pool and no missing-token WARN'],
  ['Q-071-26', 'a restart publishes the saved pools at once with saved symbols, a missing-token pool only after its catch-up'],
]

const APP_SCENARIOS: Array<[string, string]> = [
  ['Q-071-1', 'SOLANADEXA-11 AC 11 and PD-10 the search finds nothing until the first indexing ends'],
  ['Q-071-2', 'SOLANADEXA-12 AC 8 and SOLANADEXA-10 AC 6 and PD-10 a restart finds the tokens at once, quotes old'],
  ['Q-071-3', 'SOLANADEXA-11 AC 3 a restart applies a new liquidity limit'],
  ['Q-071-4', 'SOLANADEXA-11 AC 3 a restart applies a new freshness limit'],
  ['Q-071-6', 'SOLANADEXA-10 AC 3 one free provider is down and quotes keep working with fresh data'],
  ['Q-071-7', 'SOLANADEXA-10 AC 4 all free providers are down and quotes work through the paid one'],
  ['Q-071-9', 'SOLANADEXA-16 AC 1 to 3 the statistics count the indexer\'s own calls and show the data delay'],
  ['Q-071-20', 'ADR-024 JdbcIndexStore saves and loads a spot price exactly, a 78 digit numerator, and none'],
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

let checkout: CleanCheckout | undefined
let indexerOutput = ''
let appOutput = ''
const results = new Map<string, CaseResult>()

function decode(text: string): string {
  return text
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code)))
    .replace(/&amp;/g, '&')
}

/** Reads the JUnit XML of one class from a `test-results` folder into [results]. */
function collect(resultsDir: string, className: string): void {
  let files: string[] = []
  try {
    files = readdirSync(resultsDir)
  } catch {
    return
  }
  const file = files.find((name) => name.includes(className))
  if (!file) return
  const xml = readFileSync(join(resultsDir, file), 'utf8')
  for (const match of xml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(name.split(' ')[0], { status, detail: decode(body).slice(0, 4000) })
  }
}

test.describe('indexer start, restart, and app wiring', () => {
  test.beforeAll(() => {
    test.setTimeout(60 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa071/Qa071IndexerTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa071IndexerTest.kt'), 'utf8'),
    )
    checkout.writeFile(
      'app/src/test/kotlin/dexagg/app/qa071/Qa071AppTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa071AppTest.kt'), 'utf8'),
    )
    indexerOutput = checkout.gradle(':solana-indexer:test', '--tests', INDEXER_CLASS, '--continue').output
    collect(join(checkout.dir, 'solana-indexer', 'build', 'test-results', 'test'), INDEXER_CLASS)
    appOutput = checkout.gradle(':app:test', '--tests', APP_CLASS, '-PskipWeb', '--continue').output
    collect(join(checkout.dir, 'app', 'build', 'test-results', 'test'), APP_CLASS)
  })

  test.afterAll(() => checkout?.remove())

  for (const [id, title] of [...INDEXER_SCENARIOS, ...APP_SCENARIOS]) {
    test(`${id} ${title}`, () => {
      const result = results.get(id)
      expect(result, `no result for ${id}; Gradle output:\n${tail(indexerOutput)}\n${tail(appOutput)}`).toBeDefined()
      expect(result?.status, result?.detail).toBe('passed')
    })
  }
})
