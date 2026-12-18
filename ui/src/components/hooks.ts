import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useApp } from '../context'
import type { Service } from '../types'

export function isSettling(service: Service | undefined): boolean {
  return (
    !!service &&
    (service.status === 'PENDING' ||
      service.status === 'DEPLOYING' ||
      service.status === 'DELETING' ||
      service.generation !== service.observedGeneration)
  )
}

/** The service, polled quickly while a rollout is under way and slowly otherwise. */
export function useService(id: string) {
  const { api } = useApp()
  return useQuery({
    queryKey: ['service', id],
    queryFn: () => api.service(id),
    refetchInterval: (query) => (isSettling(query.state.data) ? 2_000 : 10_000),
  })
}

export function useDeployments(id: string, settling: boolean) {
  const { api } = useApp()
  return useQuery({
    queryKey: ['deployments', id],
    queryFn: () => api.deployments(id),
    refetchInterval: settling ? 2_000 : 15_000,
  })
}

export function useAudit(id: string, settling: boolean) {
  const { api } = useApp()
  return useQuery({
    queryKey: ['audit', id],
    queryFn: () => api.audit(id),
    refetchInterval: settling ? 3_000 : 20_000,
  })
}

export function useRevisions(id: string) {
  const { api } = useApp()
  return useQuery({ queryKey: ['revisions', id], queryFn: () => api.revisions(id) })
}

/** Refreshes everything shown about a service after a change. */
export function useRefreshService(id: string) {
  const queryClient = useQueryClient()
  return () =>
    Promise.all(
      ['service', 'deployments', 'revisions', 'env', 'secrets', 'audit'].map((key) =>
        queryClient.invalidateQueries({ queryKey: [key, id] }),
      ),
    ).then(() => queryClient.invalidateQueries({ queryKey: ['services'] }))
}
