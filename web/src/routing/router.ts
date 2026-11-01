// The own small router (technical-standards.md 12): it reads `window.location.pathname`,
// listens to `popstate`, and changes the page with `history.pushState`.
import { useSyncExternalStore } from 'react'

const changeListeners = new Set<() => void>()

function subscribe(listener: () => void): () => void {
  changeListeners.add(listener)
  window.addEventListener('popstate', listener)
  return () => {
    changeListeners.delete(listener)
    window.removeEventListener('popstate', listener)
  }
}

function currentPathname(): string {
  return window.location.pathname
}

/** The page address now. The component renders again when it changes. */
export function usePathname(): string {
  return useSyncExternalStore(subscribe, currentPathname)
}

/** Goes to another page address, with no page load. */
export function navigate(path: string): void {
  if (path === window.location.pathname) return
  window.history.pushState(null, '', path)
  for (const listener of changeListeners) listener()
}

/** The page of a path: the entry of `routes` with exactly that path, or `notFound`. */
export function pageFor<P>(routes: Readonly<Record<string, P>>, pathname: string, notFound: P): P {
  return Object.hasOwn(routes, pathname) ? routes[pathname] : notFound
}
