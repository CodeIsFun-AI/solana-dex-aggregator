import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it } from 'vitest'
import indexHtml from '../index.html?raw'
import { App } from './App'

function openAt(path: string) {
  window.history.replaceState(null, '', path)
  render(<App />)
}

function linkBar() {
  return screen.getByRole('navigation')
}

describe('App shell (architecture.md 9.1, PD-28)', () => {
  afterEach(() => {
    window.history.replaceState(null, '', '/')
  })

  it('shows the link bar with Quote, Compare, Statistics in this order', () => {
    openAt('/')
    const links = within(linkBar()).getAllByRole('link')
    expect(links.map((link) => link.textContent)).toEqual(['Quote', 'Compare', 'Statistics'])
    expect(links.map((link) => link.getAttribute('href'))).toEqual(['/', '/compare', '/stats'])
  })

  it.each([
    ['/', 'Quote'],
    ['/compare', 'Jupiter comparison'],
    ['/stats', 'Provider statistics'],
  ])('shows on %s the link bar and only the heading "%s"', (path, heading) => {
    openAt(path)
    expect(linkBar()).toBeInTheDocument()
    expect(screen.getAllByRole('heading').map((h) => h.textContent)).toEqual([heading])
    expect(screen.getByRole('main')).toHaveTextContent(new RegExp(`^${heading}$`))
  })

  it.each([
    ['Compare', '/compare', 'Jupiter comparison'],
    ['Statistics', '/stats', 'Provider statistics'],
    ['Quote', '/', 'Quote'],
  ])('clicking %s shows its page with no page load', async (name, path, heading) => {
    openAt('/no/such/page')
    const bar = linkBar()

    await userEvent.click(within(bar).getByRole('link', { name }))

    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(heading)
    expect(window.location.pathname).toBe(path)
    // The same link bar element is still there: React changed the page, the browser did not load one.
    expect(linkBar()).toBe(bar)
  })

  it.each(['/no/such/page', '/stats/', '/Quote', '/index.html'])(
    'shows on the unknown address %s the link bar and only "Page not found", with the address unchanged',
    (path) => {
      openAt(path)
      expect(within(linkBar()).getAllByRole('link')).toHaveLength(3)
      expect(screen.getAllByRole('heading').map((h) => h.textContent)).toEqual(['Page not found'])
      expect(screen.getByRole('main')).toHaveTextContent(/^Page not found$/)
      expect(window.location.pathname).toBe(path)
    },
  )

  it('has the tab title "Solana DEX Aggregator" in index.html, the one page of every address', () => {
    const page = new DOMParser().parseFromString(indexHtml, 'text/html')
    expect(page.title).toBe('Solana DEX Aggregator')
  })
})
