import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState, type FormEvent } from 'react'
import { useApp } from '../context'
import { links, navigate } from '../router'
import type { Application } from '../types'
import { ApplicationStateBadge, Button, Card, Empty, ErrorNote, Input, Spinner, Time } from './ui'

export function isSettlingApplication(application: Application | undefined): boolean {
  return !!application && (application.state === 'PROGRESSING' || application.state === 'DELETING')
}

/** Applications group services and the databases they need; each is Ready only when all its parts are. */
export function ApplicationList() {
  const { api, canDevelop } = useApp()
  const queryClient = useQueryClient()
  const [name, setName] = useState('')
  const applications = useQuery({
    queryKey: ['applications'],
    queryFn: api.applications,
    refetchInterval: (query) => (query.state.data?.content.some(isSettlingApplication) ? 3_000 : 15_000),
  })
  const create = useMutation({
    mutationFn: () => api.createApplication(name),
    onSuccess: (application) => {
      void queryClient.invalidateQueries({ queryKey: ['applications'] })
      navigate(links.application(application.id))
    },
  })

  function submit(event: FormEvent) {
    event.preventDefault()
    create.mutate()
  }

  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-2xl font-semibold tracking-tight">Applications</h1>
        <p className="mt-1 text-sm text-slate-500">
          An application groups services and the managed PostgreSQL databases they need.
        </p>
      </div>
      {canDevelop && (
        <Card title="New application">
          <form className="flex items-start gap-2" onSubmit={submit}>
            <div className="flex-1">
              <Input
                required
                value={name}
                pattern="[a-z]([a-z0-9\-]*[a-z0-9])?"
                maxLength={40}
                placeholder="shop"
                aria-label="Application name"
                onChange={(e) => setName(e.target.value)}
              />
              <span className="mt-1 block text-xs text-slate-500">Lowercase letters, digits and hyphens.</span>
            </div>
            <Button type="submit" variant="primary" disabled={create.isPending}>
              {create.isPending ? 'Creating…' : 'Create'}
            </Button>
          </form>
          <div className="mt-3">
            <ErrorNote error={create.error} />
          </div>
        </Card>
      )}
      <Card title="Your team's applications">
        {applications.isPending ? (
          <Spinner />
        ) : applications.error ? (
          <ErrorNote error={applications.error} />
        ) : applications.data.content.length === 0 ? (
          <Empty>No applications yet.</Empty>
        ) : (
          <table className="w-full text-left text-sm">
            <thead className="text-xs text-slate-500">
              <tr>
                <th className="pb-2 font-medium">Name</th>
                <th className="pb-2 font-medium">State</th>
                <th className="pb-2 font-medium">Components</th>
                <th className="pb-2 font-medium">Updated</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100">
              {applications.data.content.map((application) => (
                <tr key={application.id} className="hover:bg-slate-50">
                  <td className="py-2.5">
                    <a href={links.application(application.id)} className="font-medium text-indigo-700 hover:underline">
                      {application.name}
                    </a>
                  </td>
                  <td>
                    <ApplicationStateBadge state={application.state} />
                  </td>
                  <td className="text-slate-600">{summary(application)}</td>
                  <td className="text-slate-500">
                    <Time value={application.updatedAt} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
    </div>
  )
}

function summary(application: Application): string {
  const services = application.components.filter((component) => component.kind === 'service').length
  const databases = application.components.filter((component) => component.kind === 'addon').length
  if (services + databases === 0) {
    return 'empty'
  }
  const ready = application.components.filter((component) => component.ready).length
  return `${plural(services, 'service')}, ${plural(databases, 'database')} · ${ready}/${services + databases} ready`
}

function plural(count: number, noun: string): string {
  return `${count} ${noun}${count === 1 ? '' : 's'}`
}
