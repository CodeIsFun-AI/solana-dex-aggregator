import { APIResponse, expect, test } from '@playwright/test'
import { ServiceWithQaController } from './service-with-qa-controller'

// SOLANADEXA-28 — HTTP error format and unexpected error handling (architecture.md 8.1).
// The service jar is built from a clean clone of the commit under test and started
// from the outside. No real endpoint exists yet, so QA adds its own test-only
// controller (qa-controller/) to the class path at start. It answers with the
// product's error codes, throws on purpose, and returns a JSON sample.
// All checks go over real HTTP.

const CODES: [code: string, status: number, message: string][] = [
  ['AMOUNT_NOT_VALID', 400, 'Amount not valid.'],
  ['SAME_TOKEN', 400, 'Input and output token are the same.'],
  ['TOKEN_NOT_FOUND', 404, 'Token not found.'],
  ['NO_ROUTE_FOUND', 422, 'No route found between these tokens.'],
  ['NOT_ENOUGH_LIQUIDITY', 422, 'Not enough liquidity for this amount. A smaller amount may work.'],
  ['DATA_TOO_OLD', 503, 'Pool data is too old. Try again in a few seconds.'],
  ['INTERNAL_ERROR', 500, 'Internal error.'],
]

const INTERNAL_BODY = { error: { code: 'INTERNAL_ERROR', message: 'Internal error.' } }

let service: ServiceWithQaController

test.beforeAll(async () => {
  service = new ServiceWithQaController()
  await service.start()
})

test.afterAll(() => service?.stop())

async function get(request: import('@playwright/test').APIRequestContext, path: string): Promise<APIResponse> {
  return request.get(`${service.baseUrl}${path}`)
}

/** No stack trace, no exception text, and no class name in the body sent to the client. */
function expectNothingInner(text: string): void {
  expect(text).not.toContain('QA-28-SECRET')
  expect(text).not.toMatch(/Exception|Throwable|java\.|kotlin\.|dexagg\.|\bat [\w.$]+\(/)
  expect(text).not.toMatch(/"(trace|exception|stackTrace)"/)
}

test.describe('SOLANADEXA-28 error format from the outside', () => {
  CODES.forEach(([code, status, message], index) => {
    test(`Q-028-${index + 1} technical AC 1, SOLANADEXA-13 AC 6: ${code} gives HTTP ${status} and {"error": {"code", "message"}}`, async ({ request }) => {
      const response = await get(request, `/api/v1/qa-028/error/${code}`)
      expect(response.status()).toBe(status)
      expect(response.headers()['content-type']).toMatch(/^application\/json/)
      const text = await response.text()
      expect(JSON.parse(text)).toStrictEqual({ error: { code, message } })
      expectNothingInner(text)
    })
  })

  test('Q-028-8 SOLANADEXA-13 AC 6: each error code has its own message', async ({ request }) => {
    const messages: string[] = []
    for (const [code] of CODES) {
      const body = await (await get(request, `/api/v1/qa-028/error/${code}`)).json()
      messages.push(body.error.message)
    }
    expect(new Set(messages).size).toBe(CODES.length)
  })

  test('Q-028-9 technical AC 2, 8.1: an unchecked exception gives 500 INTERNAL_ERROR, with no stack trace or exception text', async ({ request }) => {
    const response = await get(request, '/api/v1/qa-028/throw-unchecked')
    expect(response.status()).toBe(500)
    expect(response.headers()['content-type']).toMatch(/^application\/json/)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(INTERNAL_BODY)
    expectNothingInner(text)
  })

  test('Q-028-10 technical AC 2, 8.1: a checked exception gives 500 INTERNAL_ERROR, with no stack trace or exception text', async ({ request }) => {
    const response = await get(request, '/api/v1/qa-028/throw-checked')
    expect(response.status()).toBe(500)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(INTERNAL_BODY)
    expectNothingInner(text)
  })

  test('Q-028-11 8.1: an unexpected exception is logged at ERROR, with the stack trace in the log', async ({ request }) => {
    expect((await get(request, '/api/v1/qa-028/throw-unchecked')).status()).toBe(500)
    await service.waitFor(() => service.output().includes('QA-28-SECRET-CAUSE'), 10_000, 'no log of the exception')
    const log = service.output()
    expect(log).toMatch(/ERROR .*throw-unchecked/)
    expect(log).toContain('java.lang.IllegalStateException: QA-28-SECRET-UNCHECKED')
    expect(log).toMatch(/\n\s+at dexagg\.app\.qa028\.Qa028Controller\.throwUnchecked\(/)
    expect(log).toContain('Caused by: java.io.IOException: QA-28-SECRET-CAUSE')
    expect(log).toMatch(/ERROR .*throw-checked/)
  })

  test('Q-028-12 8.1: after unexpected exceptions the service keeps answering', async ({ request }) => {
    for (let i = 0; i < 3; i++) expect((await get(request, '/api/v1/qa-028/throw-unchecked')).status()).toBe(500)
    const response = await get(request, '/api/v1/qa-028/error/TOKEN_NOT_FOUND')
    expect(response.status()).toBe(404)
    expect(await response.json()).toStrictEqual({ error: { code: 'TOKEN_NOT_FOUND', message: 'Token not found.' } })
  })

  test('Q-028-13 What to Build, standards 13: camelCase names, a null field stays null, times in ISO-8601 UTC', async ({ request }) => {
    const response = await get(request, '/api/v1/qa-028/json')
    expect(response.status()).toBe(200)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual({
      dataAgeMs: 1234,
      missingValue: null,
      seenAt: '2026-11-01T10:15:30.123Z',
      changedAt: '2026-11-01T10:15:30Z',
    })
    expect(text).toContain('"missingValue":null')
  })
})
