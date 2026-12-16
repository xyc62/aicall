export class ApiError extends Error {
  status: number
  code: number

  constructor(status: number, code: number, message: string) {
    super(message)
    this.status = status
    this.code = code
  }
}

type AuthHooks = {
  onUnauthorized?: () => void
  onForbidden?: () => void
}

let authHooks: AuthHooks = {}

export function registerAuthHooks(hooks: AuthHooks) {
  authHooks = hooks
}

interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE'
  body?: unknown
  skipAuthRedirect?: boolean
}

export async function apiRequest<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const method = opts.method ?? 'GET'
  let url = path
  if (method === 'GET') {
    const sep = url.includes('?') ? '&' : '?'
    url = `${url}${sep}_t=${Date.now()}`
  }

  const headers: Record<string, string> = {
    'Cache-Control': 'no-cache'
  }
  if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }

  const res = await fetch(url, {
    method,
    headers,
    credentials: 'include',
    body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined
  })

  let payload: { code?: number; message?: string; data?: T } | null = null
  try {
    payload = await res.json()
  } catch {
    payload = null
  }

  if (res.status === 401 && !opts.skipAuthRedirect && !path.includes('/auth/login') && !path.includes('/auth/me')) {
    authHooks.onUnauthorized?.()
  } else if (res.status === 403) {
    authHooks.onForbidden?.()
  }

  if (!res.ok || (payload && typeof payload.code === 'number' && payload.code !== 0)) {
    const msg = payload?.message || `请求失败 (${res.status})`
    throw new ApiError(res.status, payload?.code ?? res.status, msg)
  }

  return (payload ? payload.data : undefined) as T
}
