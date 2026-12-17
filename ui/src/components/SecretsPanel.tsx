import { useMutation, useQuery } from '@tanstack/react-query'
import { useState, type FormEvent } from 'react'
import { useApp } from '../context'
import { nameProblem } from '../env'
import { useRefreshService } from './hooks'
import { Button, Card, Empty, ErrorNote, Field, Input, Notice, Spinner, Time } from './ui'

/** Secret names and when they changed; values are write-only and never come back from the API. */
export function SecretsPanel({ serviceId }: { serviceId: string }) {
  const { api, canDevelop } = useApp()
  const refresh = useRefreshService(serviceId)
  const secrets = useQuery({ queryKey: ['secrets', serviceId], queryFn: () => api.secrets(serviceId) })
  const [name, setName] = useState('')
  const [value, setValue] = useState('')
  const [confirming, setConfirming] = useState<string | null>(null)

  const put = useMutation({
    mutationFn: () => api.putSecret(serviceId, name.trim(), value),
    onSuccess: async () => {
      setName('')
      setValue('')
      await refresh()
    },
  })
  const remove = useMutation({
    mutationFn: (secret: string) => api.deleteSecret(serviceId, secret),
    onSuccess: async () => {
      setConfirming(null)
      await refresh()
    },
  })

  const problem = name.trim() ? nameProblem(name.trim()) : null
  function submit(event: FormEvent) {
    event.preventDefault()
    put.mutate()
  }

  return (
    <div className="grid gap-6 lg:grid-cols-3">
      <div className="lg:col-span-2">
        <Card title={`Secrets (revision #${secrets.data?.revisionNumber ?? '?'})`}>
          {secrets.isPending ? (
            <Spinner />
          ) : secrets.error ? (
            <ErrorNote error={secrets.error} />
          ) : secrets.data.secrets.length === 0 ? (
            <Empty>No secrets.</Empty>
          ) : (
            <ul className="divide-y divide-slate-100">
              {secrets.data.secrets.map((secret) => (
                <li key={secret.name} className="flex items-center justify-between gap-3 py-2.5 text-sm">
                  <span className="font-mono">{secret.name}</span>
                  <span className="flex items-center gap-3">
                    <span className="text-xs text-slate-500">
                      changed <Time value={secret.updatedAt} />
                    </span>
                    {canDevelop &&
                      (confirming === secret.name ? (
                        <>
                          <Button variant="danger" disabled={remove.isPending} onClick={() => remove.mutate(secret.name)}>
                            Remove and deploy
                          </Button>
                          <Button variant="ghost" onClick={() => setConfirming(null)}>
                            Keep
                          </Button>
                        </>
                      ) : (
                        <Button variant="ghost" onClick={() => setConfirming(secret.name)}>
                          Remove
                        </Button>
                      ))}
                  </span>
                </li>
              ))}
            </ul>
          )}
          <div className="mt-3">
            <ErrorNote error={remove.error} />
          </div>
        </Card>
      </div>
      <div className="space-y-6">
        {canDevelop && (
          <Card title="Set a secret">
            <form className="space-y-3" onSubmit={submit}>
              <Field label="Name" hint="Setting an existing name replaces its value.">
                <Input required className="font-mono" placeholder="DATABASE_PASSWORD" value={name} onChange={(e) => setName(e.target.value)} />
              </Field>
              <Field label="Value">
                <Input
                  required
                  type="password"
                  autoComplete="new-password"
                  value={value}
                  onChange={(e) => setValue(e.target.value)}
                />
              </Field>
              {problem && <ErrorNote error={problem} />}
              <ErrorNote error={put.error} />
              <Button type="submit" variant="primary" className="w-full" disabled={!!problem || put.isPending}>
                {put.isPending ? 'Saving…' : 'Save and deploy'}
              </Button>
            </form>
          </Card>
        )}
        <Notice>
          Values go to AWS Secrets Manager and are injected into the containers as environment variables. The platform
          never shows them again. Each revision pins the secret versions it was deployed with, so a rollback restores
          old values too.
        </Notice>
      </div>
    </div>
  )
}
