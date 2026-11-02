// The provider statistics page (architecture.md 9.4, PD-29, F-07).
import { useEffect, useState } from 'react'
import { getProviderStats, type ProviderStatsAnswer, type ProviderStatsResult } from '../api/stats'

/** The fixed text when the call gives no answer in the form of architecture.md 8.1 (technical-standards.md 12). */
const STATS_NOT_LOADED_TEXT = 'Statistics could not be loaded.'

const NOT_KNOWN_TEXT = 'not known'

/** The column headers of architecture.md 9.4, in this order. */
const STATS_COLUMN_HEADERS = [
  'Name',
  'Kind',
  'Requests',
  'Errors',
  'p80 (ms)',
  'p90 (ms)',
  'p95 (ms)',
  'p99 (ms)',
  'Data delay (seconds)',
] as const

/** The data delay as the API writes it: exactly one decimal place; `null` is `not known`. */
function formatDataDelay(seconds: number | null): string {
  return seconds === null ? NOT_KNOWN_TEXT : seconds.toFixed(1)
}

/** Loads the statistics when opened and on "Refresh", and shows them as architecture.md 9.4 says. */
export function StatsPage() {
  // Nothing is shown before the first answer; the earlier display stays while a call runs.
  const [shown, setShown] = useState<ProviderStatsResult | null>(null)
  const [loading, setLoading] = useState(true)
  const [callNumber, setCallNumber] = useState(0)

  useEffect(() => {
    let active = true
    void getProviderStats().then((result) => {
      if (!active) return
      setShown(result)
      setLoading(false)
    })
    return () => {
      active = false
    }
  }, [callNumber])

  function refresh() {
    setLoading(true)
    setCallNumber((n) => n + 1)
  }

  return (
    <>
      <button type="button" onClick={refresh} disabled={loading}>
        Refresh
      </button>
      {shown?.kind === 'stats' && <StatsTable stats={shown.stats} />}
      {shown?.kind === 'error' && <p>{shown.message}</p>}
      {shown?.kind === 'failed' && <p>{STATS_NOT_LOADED_TEXT}</p>}
    </>
  )
}

function StatsTable({ stats }: { stats: ProviderStatsAnswer }) {
  return (
    <>
      <p>Counted since: {stats.startedAt}</p>
      <table>
        <thead>
          <tr>
            {STATS_COLUMN_HEADERS.map((header) => (
              <th key={header} scope="col">
                {header}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {stats.providers.map((provider) => (
            <tr key={provider.name}>
              <td>{provider.name}</td>
              <td>{provider.kind}</td>
              <td>{String(provider.requests)}</td>
              <td>{String(provider.errors)}</td>
              <td>{String(provider.responseTimeMs.p80)}</td>
              <td>{String(provider.responseTimeMs.p90)}</td>
              <td>{String(provider.responseTimeMs.p95)}</td>
              <td>{String(provider.responseTimeMs.p99)}</td>
              <td>{formatDataDelay(provider.dataDelaySeconds)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  )
}
