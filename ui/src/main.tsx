import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { App } from './App'
import { completeSignIn } from './auth'
import { loadConfig } from './config'
import './index.css'

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { staleTime: 2_000, refetchOnWindowFocus: true, retry: 1 },
  },
})

async function start() {
  const config = await loadConfig()
  let signInError: string | null = null
  if (config.cognito) {
    try {
      await completeSignIn(config.cognito)
    } catch (error) {
      signInError = error instanceof Error ? error.message : String(error)
    }
  }
  createRoot(document.getElementById('root')!).render(
    <StrictMode>
      <QueryClientProvider client={queryClient}>
        <App config={config} signInError={signInError} />
      </QueryClientProvider>
    </StrictMode>,
  )
}

void start()
