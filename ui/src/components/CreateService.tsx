import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useState, type FormEvent } from 'react'
import { useApp } from '../context'
import { links, navigate } from '../router'
import { parseEnv } from '../env'
import { Button, Card, cpuLabel, ErrorNote, FARGATE_SIZES, Field, Input, memoryLabel, Select } from './ui'

export function CreateService() {
  const { api } = useApp()
  const queryClient = useQueryClient()
  const [name, setName] = useState('')
  const [image, setImage] = useState('nginx:1.27')
  const [cpu, setCpu] = useState(256)
  const [memory, setMemory] = useState(512)
  const [port, setPort] = useState(80)
  const [healthCheckPath, setHealthCheckPath] = useState('/')
  const [replicas, setReplicas] = useState(1)
  const [envText, setEnvText] = useState('')
  const env = parseEnv(envText)

  const create = useMutation({
    mutationFn: () =>
      api.create({ name, image, cpu, memory, port, healthCheckPath, replicas, env: env.ok ? env.env : undefined }),
    onSuccess: (service) => {
      void queryClient.invalidateQueries({ queryKey: ['services'] })
      navigate(links.service(service.id))
    },
  })

  function submit(event: FormEvent) {
    event.preventDefault()
    if (env.ok) {
      create.mutate()
    }
  }

  return (
    <div className="mx-auto max-w-2xl space-y-6">
      <div>
        <a href={links.services()} className="text-sm text-slate-500 hover:text-slate-900">
          ← Services
        </a>
        <h1 className="mt-2 text-2xl font-semibold tracking-tight">New service</h1>
        <p className="mt-1 text-sm text-slate-500">
          The platform registers the service and starts its first deployment right away.
        </p>
      </div>
      <Card>
        <form className="space-y-4" onSubmit={submit}>
          <Field label="Name" hint="Lowercase letters, digits and hyphens. Part of the service's URL.">
            <Input
              required
              value={name}
              pattern="[a-z]([a-z0-9\-]*[a-z0-9])?"
              maxLength={54}
              placeholder="payments-api"
              onChange={(e) => setName(e.target.value)}
            />
          </Field>
          <Field label="Container image" hint="From the platform's ECR repository, Docker official images (nginx:1.28) or the AWS public gallery (public.ecr.aws/…).">
            <Input required value={image} onChange={(e) => setImage(e.target.value)} />
          </Field>
          <div className="grid grid-cols-2 gap-4 sm:grid-cols-4">
            <Field label="CPU">
              <Select
                value={cpu}
                onChange={(e) => {
                  const next = Number(e.target.value)
                  setCpu(next)
                  setMemory(FARGATE_SIZES[next]![0]!)
                }}
              >
                {Object.keys(FARGATE_SIZES).map((value) => (
                  <option key={value} value={value}>
                    {cpuLabel(Number(value))}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Memory">
              <Select value={memory} onChange={(e) => setMemory(Number(e.target.value))}>
                {FARGATE_SIZES[cpu]!.map((value) => (
                  <option key={value} value={value}>
                    {memoryLabel(value)}
                  </option>
                ))}
              </Select>
            </Field>
            <Field label="Port">
              <Input type="number" min={1} max={65535} required value={port} onChange={(e) => setPort(Number(e.target.value))} />
            </Field>
            <Field label="Replicas">
              <Input type="number" min={1} max={100} required value={replicas} onChange={(e) => setReplicas(Number(e.target.value))} />
            </Field>
          </div>
          <Field label="Health check path" hint="The load balancer sends traffic only to tasks answering 200–399 here.">
            <Input required value={healthCheckPath} onChange={(e) => setHealthCheckPath(e.target.value)} />
          </Field>
          <Field label="Environment variables" hint="One KEY=value per line. Add secrets after creating the service.">
            <textarea
              rows={4}
              value={envText}
              onChange={(e) => setEnvText(e.target.value)}
              placeholder={'LOG_LEVEL=info\nFEATURE_X=true'}
              className="block w-full rounded-md border-0 px-2.5 py-1.5 font-mono text-sm shadow-sm ring-1 ring-inset ring-slate-300 focus:ring-2 focus:ring-indigo-600 focus:outline-none"
            />
          </Field>
          {!env.ok && <ErrorNote error={env.error} />}
          <ErrorNote error={create.error} />
          <div className="flex justify-end gap-2">
            <a href={links.services()}>
              <Button>Cancel</Button>
            </a>
            <Button type="submit" variant="primary" disabled={create.isPending || !env.ok}>
              {create.isPending ? 'Creating…' : 'Create and deploy'}
            </Button>
          </div>
        </form>
      </Card>
    </div>
  )
}
