// The web UI shell (architecture.md 9.1, PD-28): one link bar on every page, then the page.
import { Link } from './routing/Link'
import { pageFor, usePathname } from './routing/router'

/** The page headings of architecture.md 9.1. A page not built yet shows only its heading. */
const pages: Readonly<Record<string, string>> = {
  '/': 'Quote',
  '/compare': 'Jupiter comparison',
  '/stats': 'Provider statistics',
}

const NOT_FOUND_HEADING = 'Page not found'

/** The whole web UI: the link bar and the page of the address now. */
export function App() {
  const heading = pageFor(pages, usePathname(), NOT_FOUND_HEADING)
  return (
    <>
      <nav>
        <Link to="/">Quote</Link> <Link to="/compare">Compare</Link>{' '}
        <Link to="/stats">Statistics</Link>
      </nav>
      <main>
        <h1>{heading}</h1>
      </main>
    </>
  )
}
