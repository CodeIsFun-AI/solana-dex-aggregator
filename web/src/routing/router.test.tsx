import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it } from 'vitest'
import { Link } from './Link'
import { pageFor, usePathname } from './router'

// Test-only pages. The product pages and their texts are not part of these tests.
const routes = { '/': 'page-a', '/b': 'page-b' } as const

function TestApp() {
  const page = pageFor<string>(routes, usePathname(), 'page-none')
  return (
    <>
      <nav>
        <Link to="/">to-a</Link>
        <Link to="/b">to-b</Link>
      </nav>
      <p data-testid="page">{page}</p>
    </>
  )
}

describe('router', () => {
  afterEach(() => {
    window.history.replaceState(null, '', '/')
  })

  it('shows the page of the address it is opened with', () => {
    window.history.replaceState(null, '', '/b')
    render(<TestApp />)
    expect(screen.getByTestId('page')).toHaveTextContent('page-b')
  })

  it('changes the page and the address when a link is clicked', async () => {
    render(<TestApp />)
    expect(screen.getByTestId('page')).toHaveTextContent('page-a')

    await userEvent.click(screen.getByRole('link', { name: 'to-b' }))

    expect(screen.getByTestId('page')).toHaveTextContent('page-b')
    expect(window.location.pathname).toBe('/b')
  })

  it('follows the browser back button', async () => {
    render(<TestApp />)
    await userEvent.click(screen.getByRole('link', { name: 'to-b' }))

    act(() => {
      window.history.replaceState(null, '', '/')
      window.dispatchEvent(new PopStateEvent('popstate'))
    })

    expect(screen.getByTestId('page')).toHaveTextContent('page-a')
  })

  it('gives the links the page address, so they also work with no script', () => {
    render(<TestApp />)
    expect(screen.getByRole('link', { name: 'to-b' })).toHaveAttribute('href', '/b')
  })
})

describe('pageFor', () => {
  it.each([
    ['/', 'page-a'],
    ['/b', 'page-b'],
    ['/b/', 'page-none'],
    ['/some/unknown/page', 'page-none'],
    ['/B', 'page-none'],
    ['/toString', 'page-none'],
  ])('gives %s the page %s', (path, page) => {
    expect(pageFor<string>(routes, path, 'page-none')).toBe(page)
  })
})
