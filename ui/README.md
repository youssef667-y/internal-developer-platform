# Mini-PaaS UI

A small React app (Vite, TypeScript, TanStack Query, Tailwind) for the control plane. With it you can:

- list your team's services and register new ones;
- deploy a new image or size, or just scale;
- follow rollouts on a deployment timeline;
- roll back to any revision;
- edit environment variables, and set or remove secrets;
- read container logs;
- delete a service (admins only).

## Run it locally

Start the control plane first (`warmup/`, port 8080). It runs in dev mode by default, so no sign-in is needed:

```powershell
cd ui
npm install
npm run dev          # http://localhost:5173
```

The UI calls `/api/...` on its own origin, and the dev server forwards that to `http://localhost:8080`. Set `API_URL` to forward to a different port. In production the same layout comes from one CloudFront distribution (`/` to S3, `/api/*` to the control plane), so there is no CORS and no API URL baked into the build.

## Signing in with Cognito

When the control plane runs with `AUTH_MODE=cognito`, copy `.env.example` to `.env.local` and fill in the hosted UI URL and the app client id (Terraform outputs `cognito_hosted_ui_url` and `cognito_ui_client_id`). A deployed build reads the same settings at runtime from `/config.json`:

```json
{ "apiBase": "/api", "cognito": { "domain": "https://...amazoncognito.com", "clientId": "..." } }
```

Sign-in uses the authorization code flow with PKCE (`src/auth.ts`, no client secret). Tokens live in `sessionStorage`, so they survive a reload but not closing the tab. The UI sends the **access token** to the API. It reads the ID token only to show the user's email.

What a user sees and may do follows their role (`viewer`, `developer`, `admin`). The API enforces the same rules on its own: hiding a button is a convenience, not the security boundary.

## Checks

```powershell
npm run typecheck
npm run build        # type check, then a production build in dist/
```

CI runs `npm ci` and `npm run build`.
