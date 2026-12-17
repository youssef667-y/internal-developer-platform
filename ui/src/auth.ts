import type { CognitoConfig } from './config'

/**
 * Sign-in with the Cognito hosted UI: OAuth 2.0 authorization code flow with PKCE, for a public
 * client (no client secret in the browser). Tokens are kept in sessionStorage: they survive a
 * reload but not closing the tab, and are never sent anywhere but the API and Cognito.
 */

const TOKENS_KEY = 'mini-paas.tokens'
const PKCE_KEY = 'mini-paas.pkce'
const EXPIRY_MARGIN_MS = 60_000

interface Tokens {
  accessToken: string
  idToken?: string
  refreshToken?: string
  expiresAt: number
}

interface TokenResponse {
  access_token: string
  id_token?: string
  refresh_token?: string
  expires_in: number
}

function redirectUri(): string {
  return `${window.location.origin}/`
}

function randomString(bytes: number): string {
  return base64Url(crypto.getRandomValues(new Uint8Array(bytes)).buffer)
}

function base64Url(buffer: ArrayBuffer): string {
  let binary = ''
  for (const byte of new Uint8Array(buffer)) {
    binary += String.fromCharCode(byte)
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

function readTokens(): Tokens | null {
  const raw = sessionStorage.getItem(TOKENS_KEY)
  return raw ? (JSON.parse(raw) as Tokens) : null
}

function saveTokens(response: TokenResponse, previous?: Tokens | null): void {
  const tokens: Tokens = {
    accessToken: response.access_token,
    idToken: response.id_token ?? previous?.idToken,
    // Cognito does not return a new refresh token when refreshing; keep the old one.
    refreshToken: response.refresh_token ?? previous?.refreshToken,
    expiresAt: Date.now() + response.expires_in * 1000,
  }
  sessionStorage.setItem(TOKENS_KEY, JSON.stringify(tokens))
}

async function tokenRequest(config: CognitoConfig, body: Record<string, string>): Promise<TokenResponse> {
  const response = await fetch(`${config.domain}/oauth2/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ client_id: config.clientId, ...body }),
  })
  if (!response.ok) {
    throw new Error(`Sign-in failed (${response.status})`)
  }
  return (await response.json()) as TokenResponse
}

export async function signIn(config: CognitoConfig): Promise<void> {
  const verifier = randomString(48)
  const state = randomString(24)
  sessionStorage.setItem(PKCE_KEY, JSON.stringify({ verifier, state }))
  const challenge = base64Url(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier)))
  const url = new URL(`${config.domain}/oauth2/authorize`)
  url.search = new URLSearchParams({
    response_type: 'code',
    client_id: config.clientId,
    redirect_uri: redirectUri(),
    scope: 'openid email profile',
    state,
    code_challenge: challenge,
    code_challenge_method: 'S256',
  }).toString()
  window.location.assign(url.toString())
}

/**
 * Finishes a sign-in when Cognito has redirected back with ?code=...&state=..., then removes them
 * from the address bar. Does nothing on other page loads.
 */
export async function completeSignIn(config: CognitoConfig): Promise<void> {
  const params = new URLSearchParams(window.location.search)
  const code = params.get('code')
  const state = params.get('state')
  if (!code && !params.get('error')) {
    return
  }
  const pending = sessionStorage.getItem(PKCE_KEY)
  sessionStorage.removeItem(PKCE_KEY)
  window.history.replaceState(null, '', `${window.location.pathname}${window.location.hash}`)
  if (params.get('error')) {
    throw new Error(params.get('error_description') ?? params.get('error') ?? 'Sign-in failed')
  }
  const { verifier, state: expected } = pending
    ? (JSON.parse(pending) as { verifier: string; state: string })
    : { verifier: '', state: '' }
  if (!code || !verifier || state !== expected) {
    throw new Error('Sign-in response did not match this browser session; please sign in again')
  }
  saveTokens(
    await tokenRequest(config, {
      grant_type: 'authorization_code',
      code,
      redirect_uri: redirectUri(),
      code_verifier: verifier,
    }),
  )
}

/**
 * A valid access token, refreshed when it is about to expire; null when signed out.
 */
export async function accessToken(config: CognitoConfig): Promise<string | null> {
  const tokens = readTokens()
  if (!tokens) {
    return null
  }
  if (tokens.expiresAt - EXPIRY_MARGIN_MS > Date.now()) {
    return tokens.accessToken
  }
  if (!tokens.refreshToken) {
    sessionStorage.removeItem(TOKENS_KEY)
    return null
  }
  try {
    saveTokens(await tokenRequest(config, { grant_type: 'refresh_token', refresh_token: tokens.refreshToken }), tokens)
    return readTokens()?.accessToken ?? null
  } catch {
    sessionStorage.removeItem(TOKENS_KEY)
    return null
  }
}

export function forgetTokens(): void {
  sessionStorage.removeItem(TOKENS_KEY)
}

export function signOut(config: CognitoConfig): void {
  forgetTokens()
  const url = new URL(`${config.domain}/logout`)
  url.search = new URLSearchParams({ client_id: config.clientId, logout_uri: redirectUri() }).toString()
  window.location.assign(url.toString())
}

/**
 * The signed-in user's email, from the ID token, for display only: the API never trusts it.
 */
export function displayEmail(): string | null {
  const idToken = readTokens()?.idToken
  const payload = idToken?.split('.')[1]
  if (!payload) {
    return null
  }
  try {
    const json = atob(payload.replace(/-/g, '+').replace(/_/g, '/'))
    return (JSON.parse(json) as { email?: string }).email ?? null
  } catch {
    return null
  }
}
