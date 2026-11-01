// The one shared function for calls to the REST API (architecture.md 8, technical-standards.md 12).

/** The error codes of architecture.md 8.1. */
export type ApiErrorCode =
  | 'AMOUNT_NOT_VALID'
  | 'SAME_TOKEN'
  | 'TOKEN_NOT_FOUND'
  | 'NO_ROUTE_FOUND'
  | 'NOT_ENOUGH_LIQUIDITY'
  | 'DATA_TOO_OLD'
  | 'INTERNAL_ERROR'
  | 'NOT_FOUND'
  | 'METHOD_NOT_ALLOWED'
  | 'REQUEST_NOT_VALID'

/** An error answer of the API in the form of architecture.md 8.1. */
export class ApiError extends Error {
  readonly code: string
  readonly status: number

  constructor(status: number, code: string, message: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
  }
}

/** An answer that is not a success and has no error body in the form of architecture.md 8.1. */
export class ApiResponseNotReadableError extends Error {
  readonly status: number

  constructor(status: number) {
    super(`API answer with HTTP status ${status} has no readable error body`)
    this.name = 'ApiResponseNotReadableError'
    this.status = status
  }
}

export type QueryParams = Record<string, string | undefined>

/**
 * Calls `GET {path}` with the given query parameters and returns the JSON body.
 * An error answer becomes an `ApiError` with the `code` and `message` of its body.
 */
export async function apiGet<T>(path: string, params: QueryParams = {}): Promise<T> {
  const query = new URLSearchParams()
  for (const [name, value] of Object.entries(params)) {
    if (value !== undefined) query.append(name, value)
  }
  const text = query.toString()
  const response = await fetch(text === '' ? path : `${path}?${text}`, {
    headers: { Accept: 'application/json' },
  })
  if (response.ok) return (await response.json()) as T
  throw await errorOf(response)
}

async function errorOf(response: Response): Promise<Error> {
  let body: unknown
  try {
    body = await response.json()
  } catch {
    return new ApiResponseNotReadableError(response.status)
  }
  const error = isObject(body) ? body.error : undefined
  if (isObject(error) && typeof error.code === 'string' && typeof error.message === 'string') {
    return new ApiError(response.status, error.code, error.message)
  }
  return new ApiResponseNotReadableError(response.status)
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}
