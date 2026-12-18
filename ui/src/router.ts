import { useEffect, useState } from 'react'

/** Hash routes, so the static host needs no rewrite rules: #/services, #/services/{id}/{tab}. */
export const TABS = [
  'overview',
  'deployments',
  'revisions',
  'environment',
  'secrets',
  'logs',
  'activity',
  'settings',
] as const
export type Tab = (typeof TABS)[number]

export type Route = { page: 'services' } | { page: 'new' } | { page: 'service'; id: string; tab: Tab }

function parse(hash: string): Route {
  const [section, id, tab] = hash.replace(/^#\/?/, '').split('/')
  if (section === 'services' && id === 'new') {
    return { page: 'new' }
  }
  if (section === 'services' && id) {
    const known = TABS.find((candidate) => candidate === tab)
    return { page: 'service', id: decodeURIComponent(id), tab: known ?? 'overview' }
  }
  return { page: 'services' }
}

export function useRoute(): Route {
  const [route, setRoute] = useState(() => parse(window.location.hash))
  useEffect(() => {
    const onChange = () => setRoute(parse(window.location.hash))
    window.addEventListener('hashchange', onChange)
    return () => window.removeEventListener('hashchange', onChange)
  }, [])
  return route
}

export const links = {
  services: () => '#/services',
  newService: () => '#/services/new',
  service: (id: string, tab: Tab = 'overview') => `#/services/${encodeURIComponent(id)}/${tab}`,
}

export function navigate(to: string): void {
  window.location.hash = to
}
