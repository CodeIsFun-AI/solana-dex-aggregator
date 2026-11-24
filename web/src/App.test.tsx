import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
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
  beforeEach(() => {
    // The statistics page calls the API when it opens (architecture.md 9.4).
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response('{"startedAt":"2026-10-27T10:00:00Z","providers":[]}', {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
      ),
    )
  })

  afterEach(() => {
    window.history.replaceState(null, '', '/')
    vi.unstubAllGlobals()
  })

  it('shows the link bar with Quote, Compare, Statistics in this order', () => {
    openAt('/')
    const links = within(linkBar()).getAllByRole('link')
    expect(links.map((link) => link.textContent)).toEqual(['Quote', 'Compare', 'Statistics'])
    expect(links.map((link) => link.getAttribute('href'))).toEqual(['/', '/compare', '/stats'])
  })

  it('shows on /compare the link bar, the heading "Jupiter comparison", and the compare page', () => {
    openAt('/compare')
    expect(linkBar()).toBeInTheDocument()
    expect(screen.getAllByRole('heading').map((h) => h.textContent)).toEqual(['Jupiter comparison'])
    expect(screen.getByLabelText('Input token')).toBeInTheDocument()
    expect(screen.getByLabelText('Output token')).toBeInTheDocument()
    expect(screen.getByLabelText('Amount')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Compare' })).toBeDisabled()
  })

  it('shows on / the link bar, the heading "Quote", and the quote page', () => {
    openAt('/')
    expect(linkBar()).toBeInTheDocument()
    expect(screen.getAllByRole('heading').map((h) => h.textContent)).toEqual(['Quote'])
    expect(screen.getByLabelText('Input token')).toBeInTheDocument()
    expect(screen.getByLabelText('Output token')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Get quote' })).toBeDisabled()
  })

  it('shows on /stats the link bar, the heading "Provider statistics", and the statistics page', async () => {
    openAt('/stats')
    expect(linkBar()).toBeInTheDocument()
    expect(screen.getAllByRole('heading').map((h) => h.textContent)).toEqual([
      'Provider statistics',
    ])
    expect(await screen.findByText('Counted since: 2026-10-27T10:00:00Z')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Refresh' })).toBeInTheDocument()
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
