import { useInfiniteQuery } from '@tanstack/react-query'
import { useEffect, useRef, useState } from 'react'
import { useApp } from '../context'
import { Button, Card, Empty, ErrorNote, Input, Select, Spinner } from './ui'

const RANGES = [
  { label: 'Last 15 minutes', minutes: 15 },
  { label: 'Last hour', minutes: 60 },
  { label: 'Last 6 hours', minutes: 360 },
  { label: 'Last 24 hours', minutes: 1440 },
  { label: 'Last 7 days', minutes: 10080 },
]

interface PageParam {
  start: string
  end: string
  nextToken?: string
}

/** Container output from CloudWatch Logs, oldest first, with an optional live refresh. */
export function LogsViewer({ serviceId }: { serviceId: string }) {
  const { api } = useApp()
  const [minutes, setMinutes] = useState(15)
  const [filterInput, setFilterInput] = useState('')
  const [filter, setFilter] = useState('')
  const [live, setLive] = useState(false)
  const bottom = useRef<HTMLDivElement>(null)

  const logs = useInfiniteQuery({
    queryKey: ['logs', serviceId, minutes, filter],
    // The first page's window is computed when it is fetched, so a refresh moves it to "now".
    initialPageParam: null as PageParam | null,
    queryFn: ({ pageParam }) => {
      const end = new Date()
      const param = pageParam ?? { start: new Date(end.getTime() - minutes * 60_000).toISOString(), end: end.toISOString() }
      return api.logs(serviceId, { ...param, filter: filter || undefined })
    },
    getNextPageParam: (last) => (last.nextToken ? { start: last.start, end: last.end, nextToken: last.nextToken } : undefined),
    refetchInterval: live ? 5_000 : false,
  })

  const lines = logs.data?.pages.flatMap((page) => page.lines) ?? []
  useEffect(() => {
    if (live) {
      bottom.current?.scrollIntoView({ block: 'end' })
    }
  }, [live, lines.length])

  return (
    <Card
      title="Logs"
      actions={
        <form
          className="flex items-center gap-2"
          onSubmit={(event) => {
            event.preventDefault()
            setFilter(filterInput.trim())
          }}
        >
          <Input
            aria-label="Filter"
            className="w-48"
            placeholder="Filter, e.g. ERROR"
            title={'CloudWatch Logs filter pattern: every word must appear. Quote text with spaces or symbols, e.g. "GET /health".'}
            value={filterInput}
            maxLength={200}
            onChange={(e) => setFilterInput(e.target.value)}
          />
          <Select aria-label="Time range" className="w-40" value={minutes} onChange={(e) => setMinutes(Number(e.target.value))}>
            {RANGES.map((range) => (
              <option key={range.minutes} value={range.minutes}>
                {range.label}
              </option>
            ))}
          </Select>
          <label className="flex items-center gap-1.5 text-sm text-slate-600">
            <input type="checkbox" checked={live} onChange={(e) => setLive(e.target.checked)} />
            Live
          </label>
          <Button type="submit">Search</Button>
        </form>
      }
    >
      {logs.isPending ? (
        <Spinner />
      ) : logs.error ? (
        <ErrorNote error={logs.error} />
      ) : lines.length === 0 ? (
        <Empty>No log lines in this time range{filter && ` matching “${filter}”`}.</Empty>
      ) : (
        <div className="max-h-[32rem] overflow-auto rounded-md bg-slate-950 p-3 font-mono text-xs leading-relaxed text-slate-200">
          {lines.map((line, index) => (
            <div key={`${line.timestamp}-${index}`} className="flex gap-3 whitespace-pre-wrap">
              <span className="shrink-0 text-slate-500">{new Date(line.timestamp).toLocaleTimeString()}</span>
              <span className="shrink-0 text-sky-400" title={`task ${line.taskId}`}>
                {line.taskId.slice(0, 8)}
              </span>
              <span className="break-all">{line.message}</span>
            </div>
          ))}
          <div ref={bottom} />
        </div>
      )}
      {logs.hasNextPage && (
        <div className="mt-3 text-center">
          <Button disabled={logs.isFetchingNextPage} onClick={() => void logs.fetchNextPage()}>
            {logs.isFetchingNextPage ? 'Loading…' : 'Load more'}
          </Button>
        </div>
      )}
    </Card>
  )
}
