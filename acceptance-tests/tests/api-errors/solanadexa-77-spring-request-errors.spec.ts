import { expect, test } from '@playwright/test'
import { join } from 'node:path'
import { ServiceWithQaController } from './service-with-qa-controller'

// SOLANADEXA-77 — Spring request errors in the 8.1 error form.
// Service jar from a clean clone, started from outside, with QA's test-only controller
// (qa-controller/dexagg/app/qa077) on the class path. All checks go over real HTTP.

let service: ServiceWithQaController

test.beforeAll(async () => {
  service = new ServiceWithQaController(join(__dirname, 'qa-controller', 'dexagg', 'app', 'qa077', 'Qa077Controller.java'))
  await service.start()
})

test.afterAll(() => service?.stop())

const body = (code: string, message: string) => ({ error: { code, message } })
const NOT_VALID = body('REQUEST_NOT_VALID', 'Request not valid.')

function expectNothingInner(text: string): void {
  expect(text).not.toContain('QA-77-SECRET')
  expect(text).not.toMatch(/Exception|Throwable|java\.|kotlin\.|dexagg\.|springframework|\bat [\w.$]+\(/)
  expect(text).not.toMatch(/"(trace|exception|stackTrace|timestamp|path)"/)
}

/** Waits a little, then checks that no ERROR line mentions the path. */
async function expectNoErrorLine(marker: string): Promise<void> {
  await new Promise((done) => setTimeout(done, 500))
  const lines = service.output().split('\n').filter((l) => /\bERROR\b/.test(l) && l.includes(marker))
  expect(lines).toEqual([])
}

test.describe('SOLANADEXA-77 Spring request errors from the outside', () => {
  test('Q-077-1 technical AC 1, F-13 AC 6: unknown path under /api gives 404 NOT_FOUND, no Unexpected error line', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/does-not-exist`)
    expect(response.status()).toBe(404)
    expect(response.headers()['content-type']).toMatch(/^application\/json/)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(body('NOT_FOUND', 'Not found.'))
    expectNothingInner(text)
    await new Promise((done) => setTimeout(done, 500))
    expect(service.output()).not.toContain('Unexpected error')
    await expectNoErrorLine('does-not-exist')
  })

  test('Q-077-2 technical AC 1: unknown path "/api" itself and a deep path give 404 NOT_FOUND', async ({ request }) => {
    for (const path of ['/api/nothing/at/all/here', '/api/v1/']) {
      const response = await request.get(`${service.baseUrl}${path}`)
      expect(response.status(), path).toBe(404)
      expect(await response.json(), path).toStrictEqual(body('NOT_FOUND', 'Not found.'))
    }
  })

  test('Q-077-3 technical AC 2: wrong method on a GET endpoint gives 405 METHOD_NOT_ALLOWED with an Allow header', async ({ request }) => {
    for (const method of ['post', 'put', 'delete'] as const) {
      const response = await request[method](`${service.baseUrl}/api/v1/qa-077/get-only`)
      expect(response.status(), method).toBe(405)
      expect(response.headers()['allow'], method).toMatch(/GET/)
      const text = await response.text()
      expect(JSON.parse(text), method).toStrictEqual(body('METHOD_NOT_ALLOWED', 'Method not allowed.'))
      expectNothingInner(text)
    }
    await expectNoErrorLine('get-only')
  })

  test('Q-077-4 technical AC 3: number parameter "abc" gives 400 REQUEST_NOT_VALID, no ERROR line, no query text in the log', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/qa-077/number?n=abc-QA77QUERY`)
    expect(response.status()).toBe(400)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(NOT_VALID)
    expectNothingInner(text)
    expect(text).not.toContain('QA77QUERY')
    await expectNoErrorLine('qa-077/number')
    expect(service.output()).not.toContain('QA77QUERY')
  })

  test('Q-077-5 technical AC 3: a valid number still works', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/qa-077/number?n=5`)
    expect(response.status()).toBe(200)
    expect(await response.text()).toBe('n=5')
  })

  test('Q-077-6 technical AC 4: missing required parameter gives 400 REQUEST_NOT_VALID', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/qa-077/required`)
    expect(response.status()).toBe(400)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(NOT_VALID)
    expectNothingInner(text)
    await expectNoErrorLine('qa-077/required')
  })

  test('Q-077-7 technical AC 5: POST body that is not JSON gives 400 REQUEST_NOT_VALID', async ({ request }) => {
    for (const data of ['this is not json QA-77-SECRET', '{"a": ', '']) {
      const response = await request.post(`${service.baseUrl}/api/v1/qa-077/body`, {
        headers: { 'content-type': 'application/json' },
        data,
      })
      expect(response.status(), data).toBe(400)
      const text = await response.text()
      expect(JSON.parse(text), data).toStrictEqual(NOT_VALID)
      expectNothingInner(text)
    }
    await expectNoErrorLine('qa-077/body')
  })

  test('Q-077-8 8.1: another Spring 4xx (415 wrong content type) keeps its status with REQUEST_NOT_VALID', async ({ request }) => {
    const response = await request.post(`${service.baseUrl}/api/v1/qa-077/body`, {
      headers: { 'content-type': 'text/plain' },
      data: 'hello',
    })
    expect(response.status()).toBe(415)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(NOT_VALID)
    expectNothingInner(text)
  })

  test('Q-077-9 technical AC 6: a plain exception still gives 500 INTERNAL_ERROR and an ERROR line', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/qa-077/plain`)
    expect(response.status()).toBe(500)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(body('INTERNAL_ERROR', 'Internal error.'))
    expectNothingInner(text)
    await service.waitFor(() => /ERROR .*qa-077\/plain/.test(service.output()), 10_000, 'no ERROR line')
  })

  test('Q-077-10 technical AC 7: AsyncRequestNotUsableException gives no ERROR line, and the service goes on', async ({ request }) => {
    await request.get(`${service.baseUrl}/api/v1/qa-077/disconnect-async`).catch(() => undefined)
    await expectNoErrorLine('qa-077/disconnect-async')
    expect(service.output()).not.toContain('QA-77-SECRET-ASYNC' + '\n\tat')
    const next = await request.get(`${service.baseUrl}/api/v1/does-not-exist`)
    expect(next.status()).toBe(404)
  })

  test('Q-077-11 technical AC 7: IOException "Broken pipe" gives no ERROR line, and the service goes on', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/qa-077/disconnect-pipe`).catch(() => undefined)
    if (response) expectNothingInner(await response.text())
    await expectNoErrorLine('qa-077/disconnect-pipe')
    expect((await request.get(`${service.baseUrl}/api/v1/qa-077/number?n=1`)).status()).toBe(200)
  })

  test('Q-077-12 8.1: a provider failure that only has a reset in its causes still gives 500 INTERNAL_ERROR and an ERROR line', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/api/v1/qa-077/provider-reset`)
    expect(response.status()).toBe(500)
    const text = await response.text()
    expect(JSON.parse(text)).toStrictEqual(body('INTERNAL_ERROR', 'Internal error.'))
    expectNothingInner(text)
    await service.waitFor(() => /ERROR .*qa-077\/provider-reset/.test(service.output()), 10_000, 'no ERROR line')
  })

  test('Q-077-13 technical AC 9 / 9.1: a path outside /api is not given the 8.1 NOT_FOUND body', async ({ request }) => {
    const response = await request.get(`${service.baseUrl}/some-page`, { headers: { accept: 'text/html' } })
    const text = await response.text()
    expect(text).not.toContain('"NOT_FOUND"')
    expect(response.status()).toBe(200)
    expect(text.toLowerCase()).toContain('<html')
  })
})
