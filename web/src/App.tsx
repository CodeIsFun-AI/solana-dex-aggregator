// The web UI shell (architecture.md 9.1, PD-28): one link bar on every page, then the page.
import type { ComponentType } from 'react'
import { ComparePage } from './pages/ComparePage'
import { QuotePage } from './pages/QuotePage'
import { StatsPage } from './pages/StatsPage'
import { Link } from './routing/Link'
import { pageFor, usePathname } from './routing/router'

interface Page {
  heading: string
  /** The page content under the heading. A page not built yet has none. */
  content?: ComponentType
}

/** The pages and headings of architecture.md 9.1. */
const pages: Readonly<Record<string, Page>> = {
  '/': { heading: 'Quote', content: QuotePage },
  '/compare': { heading: 'Jupiter comparison', content: ComparePage },
  '/stats': { heading: 'Provider statistics', content: StatsPage },
}

const NOT_FOUND_PAGE: Page = { heading: 'Page not found' }

/** The whole web UI: the link bar and the page of the address now. */
export function App() {
  const page = pageFor(pages, usePathname(), NOT_FOUND_PAGE)
  const Content = page.content
  return (
    <>
      <nav>
        <Link to="/">Quote</Link> <Link to="/compare">Compare</Link>{' '}
        <Link to="/stats">Statistics</Link>
      </nav>
      <main>
        <h1>{page.heading}</h1>
        {Content !== undefined && <Content />}
      </main>
    </>
  )
}
