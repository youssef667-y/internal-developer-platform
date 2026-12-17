import { useMutation } from '@tanstack/react-query'
import { ApiError } from '../api'
import { useApp } from '../context'
import { Button } from './ui'

/**
 * Opens the service's Grafana dashboard. First asks the control plane to put the user's Grafana
 * account into their team, which is what makes the tenant's folder visible to them.
 */
export function MetricsButton({ serviceId }: { serviceId: string }) {
  const { api, config } = useApp()
  const grafana = config.grafanaUrl
  const open = useMutation({
    mutationFn: () => api.dashboardsAccess(),
    onSuccess: () => window.open(`${grafana}/d/s-${serviceId}`, '_blank', 'noopener'),
  })
  if (!grafana) {
    return null
  }
  const needsSignIn = open.error instanceof ApiError && open.error.code === 'GRAFANA_USER_NOT_FOUND'
  return (
    <span className="inline-flex items-center gap-2">
      <Button onClick={() => open.mutate()} disabled={open.isPending}>
        Metrics ↗
      </Button>
      {needsSignIn && (
        <span className="text-xs text-amber-700">
          <a className="underline" href={`${grafana}/login`} target="_blank" rel="noreferrer">
            Sign in to Grafana
          </a>{' '}
          once, then try again.
        </span>
      )}
      {open.error && !needsSignIn && <span className="text-xs text-rose-700">{open.error.message}</span>}
    </span>
  )
}
