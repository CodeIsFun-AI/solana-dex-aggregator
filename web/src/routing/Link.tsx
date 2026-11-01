import type { MouseEvent, ReactNode } from 'react'
import { navigate } from './router'

interface LinkProps {
  to: string
  children: ReactNode
}

/** A link to a page of the web UI. A plain left click changes the page with no page load. */
export function Link({ to, children }: LinkProps) {
  function onClick(event: MouseEvent<HTMLAnchorElement>) {
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return
    }
    event.preventDefault()
    navigate(to)
  }

  return (
    <a href={to} onClick={onClick}>
      {children}
    </a>
  )
}
