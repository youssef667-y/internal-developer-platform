/** Mirrors the control plane's rules for variable names, to catch mistakes before a request. */
export const ENV_NAME = /^[A-Za-z_][A-Za-z0-9_]{0,127}$/
const RESERVED_PREFIXES = ['AWS_', 'ECS_']

export function nameProblem(name: string): string | null {
  if (!ENV_NAME.test(name)) {
    return `${name || '(empty)'}: use letters, digits and underscores, not starting with a digit`
  }
  if (RESERVED_PREFIXES.some((prefix) => name.toUpperCase().startsWith(prefix))) {
    return `${name}: names starting with AWS_ or ECS_ are reserved`
  }
  return null
}

export type ParsedEnv = { ok: true; env: Record<string, string> } | { ok: false; error: string }

/** Parses KEY=value lines; blank lines and lines starting with # are ignored. */
export function parseEnv(text: string): ParsedEnv {
  const env: Record<string, string> = {}
  for (const raw of text.split('\n')) {
    const line = raw.trim()
    if (!line || line.startsWith('#')) {
      continue
    }
    const equals = line.indexOf('=')
    if (equals < 0) {
      return { ok: false, error: `“${line}” is not KEY=value` }
    }
    const name = line.slice(0, equals).trim()
    const problem = nameProblem(name)
    if (problem) {
      return { ok: false, error: problem }
    }
    if (name in env) {
      return { ok: false, error: `${name} appears twice` }
    }
    env[name] = line.slice(equals + 1)
  }
  return { ok: true, env }
}
