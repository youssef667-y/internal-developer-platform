/**
 * Where the API is and how to sign in. Defaults come from Vite env variables (an untracked
 * .env.local in development); a deployment can override them at runtime with /config.json, so
 * one build works in every environment.
 */
export interface CognitoConfig {
  /** Hosted UI base URL, e.g. https://mini-paas-dev-1a2b3c4d.auth.eu-north-1.amazoncognito.com */
  domain: string
  clientId: string
}

export interface AppConfig {
  apiBase: string
  cognito: CognitoConfig | null
  /** Grafana's base URL, for the per-service dashboards; null hides the Metrics button. */
  grafanaUrl: string | null
}

function fromEnv(): AppConfig {
  const domain = import.meta.env.VITE_COGNITO_DOMAIN as string | undefined
  const clientId = import.meta.env.VITE_COGNITO_CLIENT_ID as string | undefined
  const grafanaUrl = import.meta.env.VITE_GRAFANA_URL as string | undefined
  return {
    apiBase: (import.meta.env.VITE_API_BASE as string | undefined) ?? '/api',
    cognito: domain && clientId ? { domain: domain.replace(/\/$/, ''), clientId } : null,
    grafanaUrl: grafanaUrl ? grafanaUrl.replace(/\/$/, '') : null,
  }
}

export async function loadConfig(): Promise<AppConfig> {
  const config = fromEnv()
  try {
    const response = await fetch('/config.json', { cache: 'no-store' })
    // The dev server answers unknown paths with index.html, so check that this really is JSON.
    if (response.ok && response.headers.get('content-type')?.includes('json')) {
      const runtime = (await response.json()) as Partial<AppConfig>
      return { ...config, ...runtime }
    }
  } catch {
    // No runtime configuration: keep the defaults.
  }
  return config
}
