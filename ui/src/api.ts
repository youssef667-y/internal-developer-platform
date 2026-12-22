import { accessToken, forgetTokens } from './auth'
import type { AppConfig } from './config'
import type {
  Addon,
  Application,
  AuditEvent,
  CreateServiceInput,
  DeployInput,
  Deployment,
  Env,
  Logs,
  Me,
  Page,
  Revision,
  Secrets,
  Service,
  Site,
} from './types'

/** An error answer of the API: {"code": "...", "message": "..."}. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message)
  }
}

export interface Api {
  me(): Promise<Me>
  services(): Promise<Page<Service>>
  service(id: string): Promise<Service>
  create(input: CreateServiceInput): Promise<Service>
  deploy(id: string, input: DeployInput): Promise<Deployment | undefined>
  rollback(id: string, revisionId?: string): Promise<Deployment>
  remove(id: string): Promise<Service>
  deployments(id: string): Promise<Page<Deployment>>
  revisions(id: string): Promise<Page<Revision>>
  env(id: string): Promise<Env>
  replaceEnv(id: string, env: Record<string, string>): Promise<Deployment>
  secrets(id: string): Promise<Secrets>
  putSecret(id: string, name: string, value: string): Promise<Deployment>
  deleteSecret(id: string, name: string): Promise<Deployment>
  logs(id: string, query: { start: string; end: string; filter?: string; nextToken?: string }): Promise<Logs>
  dashboardsAccess(): Promise<{ team: string }>
  audit(id: string): Promise<Page<AuditEvent>>
  applications(): Promise<Page<Application>>
  application(id: string): Promise<Application>
  createApplication(name: string): Promise<Application>
  deleteApplication(id: string, confirm: string): Promise<Application>
  createAddon(applicationId: string, name: string): Promise<Addon>
  addon(id: string): Promise<Addon>
  deleteAddon(id: string, confirm: string): Promise<Addon>
  createSite(applicationId: string, name: string, api: string | null, archive: File): Promise<Site>
  site(id: string): Promise<Site>
  deploySite(id: string, archive: File): Promise<Site>
  rollbackSite(id: string, revision: number): Promise<Site>
  deleteSite(id: string, confirm: string): Promise<Site>
}

export function createApi(config: AppConfig, onSignedOut: () => void): Api {
  async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
    const headers: Record<string, string> = { Accept: 'application/json' }
    if (config.cognito) {
      const token = await accessToken(config.cognito)
      if (token) {
        headers.Authorization = `Bearer ${token}`
      }
    }
    const form = body instanceof FormData
    if (body !== undefined && !form) {
      headers['Content-Type'] = 'application/json'
    }
    const response = await fetch(`${config.apiBase}${path}`, {
      method,
      headers,
      // The browser sets the multipart boundary itself.
      body: body === undefined ? undefined : form ? body : JSON.stringify(body),
    })
    const text = await response.text()
    if (!response.ok) {
      let code = `HTTP_${response.status}`
      let message = response.statusText || 'Request failed'
      try {
        const error = JSON.parse(text) as { code?: string; message?: string }
        code = error.code ?? code
        message = error.message ?? message
      } catch {
        // Not JSON, e.g. a proxy error page.
      }
      if (response.status === 401 && config.cognito) {
        forgetTokens()
        onSignedOut()
      }
      throw new ApiError(response.status, code, message)
    }
    return (text ? JSON.parse(text) : undefined) as T
  }

  const services = (id: string) => `/services/${encodeURIComponent(id)}`
  const applications = (id: string) => `/applications/${encodeURIComponent(id)}`
  return {
    me: () => request('GET', '/me'),
    services: () => request('GET', '/services?size=100&sort=name'),
    service: (id) => request('GET', services(id)),
    create: (input) => request('POST', '/services', input),
    deploy: (id, input) => request('POST', `${services(id)}/deploy`, input),
    rollback: (id, revisionId) => request('POST', `${services(id)}/rollback`, revisionId ? { revisionId } : undefined),
    remove: (id) => request('DELETE', services(id)),
    deployments: (id) => request('GET', `${services(id)}/deployments?size=50&sort=createdAt,desc`),
    audit: (id) => request('GET', `${services(id)}/audit?size=100`),
    revisions: (id) => request('GET', `${services(id)}/revisions?size=50`),
    env: (id) => request('GET', `${services(id)}/env`),
    replaceEnv: (id, env) => request('PUT', `${services(id)}/env`, { env }),
    secrets: (id) => request('GET', `${services(id)}/secrets`),
    putSecret: (id, name, value) =>
      request('PUT', `${services(id)}/secrets/${encodeURIComponent(name)}`, { value }),
    deleteSecret: (id, name) => request('DELETE', `${services(id)}/secrets/${encodeURIComponent(name)}`),
    logs: (id, query) => {
      const params = new URLSearchParams({ start: query.start, end: query.end, limit: '500' })
      if (query.filter) params.set('filter', query.filter)
      if (query.nextToken) params.set('nextToken', query.nextToken)
      return request('GET', `${services(id)}/logs?${params.toString()}`)
    },
    dashboardsAccess: () => request('POST', '/me/dashboards-access'),
    applications: () => request('GET', '/applications?size=100&sort=name'),
    application: (id) => request('GET', applications(id)),
    createApplication: (name) => request('POST', '/applications', { name }),
    deleteApplication: (id, confirm) =>
      request('DELETE', `${applications(id)}?confirm=${encodeURIComponent(confirm)}`),
    createAddon: (applicationId, name) =>
      request('POST', `${applications(applicationId)}/addons`, { name, type: 'postgres', plan: 'small' }),
    addon: (id) => request('GET', `/addons/${encodeURIComponent(id)}`),
    deleteAddon: (id, confirm) =>
      request('DELETE', `/addons/${encodeURIComponent(id)}?confirm=${encodeURIComponent(confirm)}`),
    createSite: (applicationId, name, api, archive) => {
      const form = new FormData()
      form.set('name', name)
      if (api) form.set('api', api)
      form.set('archive', archive)
      return request('POST', `${applications(applicationId)}/sites`, form)
    },
    site: (id) => request('GET', `/sites/${encodeURIComponent(id)}`),
    deploySite: (id, archive) => {
      const form = new FormData()
      form.set('archive', archive)
      return request('POST', `/sites/${encodeURIComponent(id)}/revisions`, form)
    },
    rollbackSite: (id, revision) => request('POST', `/sites/${encodeURIComponent(id)}/rollback`, { revision }),
    deleteSite: (id, confirm) =>
      request('DELETE', `/sites/${encodeURIComponent(id)}?confirm=${encodeURIComponent(confirm)}`),
  }
}
