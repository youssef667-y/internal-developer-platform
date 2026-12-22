import { useEffect, useState } from 'react'

/**
 * Hash routes, so the static host needs no rewrite rules: #/services, #/services/{id}/{tab},
 * #/applications, #/applications/{id}, #/applications/{id}/new-service, #/sites/{id}.
 */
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

export type Route =
  | { page: 'services' }
  | { page: 'new'; applicationId?: string }
  | { page: 'service'; id: string; tab: Tab }
  | { page: 'applications' }
  | { page: 'application'; id: string }
  | { page: 'site'; id: string }

function parse(hash: string): Route {
  const [section, id, tab] = hash.replace(/^#\/?/, '').split('/')
  if (section === 'applications' && id && tab === 'new-service') {
    return { page: 'new', applicationId: decodeURIComponent(id) }
  }
  if (section === 'applications' && id) {
    return { page: 'application', id: decodeURIComponent(id) }
  }
  if (section === 'applications') {
    return { page: 'applications' }
  }
  if (section === 'sites' && id) {
    return { page: 'site', id: decodeURIComponent(id) }
  }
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
  applications: () => '#/applications',
  application: (id: string) => `#/applications/${encodeURIComponent(id)}`,
  newApplicationService: (id: string) => `#/applications/${encodeURIComponent(id)}/new-service`,
  site: (id: string) => `#/sites/${encodeURIComponent(id)}`,
}

export function navigate(to: string): void {
  window.location.hash = to
}
