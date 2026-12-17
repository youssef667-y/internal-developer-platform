import { useMutation, useQuery } from '@tanstack/react-query'
import { useEffect, useState } from 'react'
import { useApp } from '../context'
import { nameProblem } from '../env'
import { useRefreshService } from './hooks'
import { Button, Card, ErrorNote, Input, Notice, Spinner } from './ui'

interface Row {
  key: number
  name: string
  value: string
}

let nextKey = 0

function toRows(env: Record<string, string>): Row[] {
  return Object.entries(env)
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([name, value]) => ({ key: nextKey++, name, value }))
}

/** Edits the plain environment variables; saving replaces them all and rolls out a new revision. */
export function EnvEditor({ serviceId }: { serviceId: string }) {
  const { api, canDevelop } = useApp()
  const refresh = useRefreshService(serviceId)
  const env = useQuery({ queryKey: ['env', serviceId], queryFn: () => api.env(serviceId) })
  const [rows, setRows] = useState<Row[] | null>(null)

  useEffect(() => {
    if (env.data && rows === null) {
      setRows(toRows(env.data.env))
    }
  }, [env.data, rows])

  const save = useMutation({
    mutationFn: (values: Record<string, string>) => api.replaceEnv(serviceId, values),
    onSuccess: async () => {
      await refresh()
      setRows(null)
    },
  })

  if (env.isPending || rows === null) {
    return env.error ? <ErrorNote error={env.error} /> : <Spinner />
  }

  const names = rows.map((row) => row.name.trim())
  const problems = rows
    .filter((row) => row.name.trim() !== '' || row.value !== '')
    .map((row) => nameProblem(row.name.trim()))
    .filter((problem): problem is string => problem !== null)
  const duplicates = names.filter((name, index) => name && names.indexOf(name) !== index)
  const values = Object.fromEntries(
    rows.filter((row) => row.name.trim() !== '').map((row) => [row.name.trim(), row.value]),
  )
  const original = env.data?.env ?? {}
  const dirty =
    Object.keys(values).length !== Object.keys(original).length ||
    Object.entries(values).some(([name, value]) => original[name] !== value)
  const valid = problems.length === 0 && duplicates.length === 0

  const update = (key: number, patch: Partial<Row>) =>
    setRows(rows.map((row) => (row.key === key ? { ...row, ...patch } : row)))

  return (
    <Card
      title={`Environment variables (revision #${env.data?.revisionNumber ?? '?'})`}
      actions={
        canDevelop && (
          <>
            <Button variant="ghost" disabled={!dirty || save.isPending} onClick={() => setRows(toRows(original))}>
              Discard
            </Button>
            <Button variant="primary" disabled={!dirty || !valid || save.isPending} onClick={() => save.mutate(values)}>
              {save.isPending ? 'Saving…' : 'Save and deploy'}
            </Button>
          </>
        )
      }
    >
      <div className="space-y-4">
        <Notice>
          Values are stored in the service's revision and are visible to everyone in your team. Put passwords and API
          keys in <a className="font-medium underline" href={`#/services/${serviceId}/secrets`}>Secrets</a> instead.
        </Notice>
        <div className="space-y-2">
          {rows.length === 0 && <p className="text-sm text-slate-500">No environment variables.</p>}
          {rows.map((row) => (
            <div key={row.key} className="flex gap-2">
              <Input
                aria-label="Name"
                className="w-1/3 font-mono"
                placeholder="NAME"
                value={row.name}
                disabled={!canDevelop}
                onChange={(e) => update(row.key, { name: e.target.value })}
              />
              <Input
                aria-label="Value"
                className="flex-1 font-mono"
                placeholder="value"
                value={row.value}
                disabled={!canDevelop}
                onChange={(e) => update(row.key, { value: e.target.value })}
              />
              {canDevelop && (
                <Button variant="ghost" aria-label={`Remove ${row.name}`} onClick={() => setRows(rows.filter((r) => r.key !== row.key))}>
                  ✕
                </Button>
              )}
            </div>
          ))}
        </div>
        {canDevelop && (
          <Button onClick={() => setRows([...rows, { key: nextKey++, name: '', value: '' }])}>Add variable</Button>
        )}
        {problems.map((problem) => (
          <ErrorNote key={problem} error={problem} />
        ))}
        {duplicates.length > 0 && <ErrorNote error={`${[...new Set(duplicates)].join(', ')} appears twice`} />}
        <ErrorNote error={save.error} />
      </div>
    </Card>
  )
}
