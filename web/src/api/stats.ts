// The typed call for the provider statistics (architecture.md 8.4).
import { ApiError, apiGet } from './client'

/** The response time numbers of one provider, in whole milliseconds (architecture.md 8.4). */
export interface ResponseTimeMs {
  p80: number
  p90: number
  p95: number
  p99: number
}

/** The numbers of one RPC provider (architecture.md 8.4). */
export interface ProviderStats {
  name: string
  kind: 'FREE' | 'PAID'
  requests: number
  errors: number
  responseTimeMs: ResponseTimeMs
  /** One decimal place; `null` when not known (PD-16). */
  dataDelaySeconds: number | null
}

/** The 200 answer of `GET /api/v1/rpc-providers/stats` (architecture.md 8.4). */
export interface ProviderStatsAnswer {
  startedAt: string
  providers: ProviderStats[]
}

/**
 * The outcome of a statistics call:
 * a 200 stats body, an error body of architecture.md 8.1, or no 8.1 answer
 * (network failure, or an answer that is neither of the two).
 */
export type ProviderStatsResult =
  | { kind: 'stats'; stats: ProviderStatsAnswer }
  | { kind: 'error'; message: string }
  | { kind: 'failed' }

export const PROVIDER_STATS_PATH = '/api/v1/rpc-providers/stats'

/** Calls `GET /api/v1/rpc-providers/stats` and says which of the three outcomes it gave. */
export async function getProviderStats(): Promise<ProviderStatsResult> {
  let body: unknown
  try {
    body = await apiGet<unknown>(PROVIDER_STATS_PATH)
  } catch (error) {
    if (error instanceof ApiError) return { kind: 'error', message: error.message }
    return { kind: 'failed' }
  }
  return isStatsAnswer(body) ? { kind: 'stats', stats: body } : { kind: 'failed' }
}

function isStatsAnswer(value: unknown): value is ProviderStatsAnswer {
  return (
    isObject(value) &&
    typeof value.startedAt === 'string' &&
    Array.isArray(value.providers) &&
    value.providers.every(isProviderStats)
  )
}

function isProviderStats(value: unknown): value is ProviderStats {
  if (!isObject(value)) return false
  const times = value.responseTimeMs
  return (
    typeof value.name === 'string' &&
    (value.kind === 'FREE' || value.kind === 'PAID') &&
    isWholeNumber(value.requests) &&
    isWholeNumber(value.errors) &&
    isObject(times) &&
    isWholeNumber(times.p80) &&
    isWholeNumber(times.p90) &&
    isWholeNumber(times.p95) &&
    isWholeNumber(times.p99) &&
    (value.dataDelaySeconds === null ||
      (typeof value.dataDelaySeconds === 'number' && Number.isFinite(value.dataDelaySeconds)))
  )
}

function isWholeNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value)
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}
