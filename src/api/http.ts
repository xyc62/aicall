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

const SUPER_TENANT_KEY = 'aicall_super_tenant_id'

export function getOverrideTenantId(): number | null {
  try {
    const raw = localStorage.getItem(SUPER_TENANT_KEY)
    if (!raw) return null
    const n = Number(raw)
    return Number.isInteger(n) && n > 0 ? n : null
  } catch {
    return null
  }
}

export function setOverrideTenantId(tenantId: number | null) {
  try {
    if (tenantId && tenantId > 0) {
      localStorage.setItem(SUPER_TENANT_KEY, String(tenantId))
    } else {
      localStorage.removeItem(SUPER_TENANT_KEY)
    }
  } catch {
    // ignore storage errors
  }
}

export function registerAuthHooks(hooks: AuthHooks) {
  authHooks = hooks
}

/**
 * The tenant a super admin is viewing, as a query parameter. `<audio src>`, download links and anything else the
 * browser fetches by URL cannot carry the X-Tenant-Id header that apiRequest sends, so for those the backend reads
 * the same switch from `tenantId`. Links built for ordinary users are returned untouched.
 */
export function appendTenantQuery(url: string): string {
  const tenantId = getOverrideTenantId()
  if (tenantId === null || !url) return url
  const hashAt = url.indexOf('#')
  const base = hashAt >= 0 ? url.slice(0, hashAt) : url
  const hash = hashAt >= 0 ? url.slice(hashAt) : ''
  const sep = /[?&]$/.test(base) ? '' : base.includes('?') ? '&' : '?'
  return `${base}${sep}tenantId=${tenantId}${hash}`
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
  const overrideTenantId = getOverrideTenantId()
  if (overrideTenantId !== null) {
    headers['X-Tenant-Id'] = String(overrideTenantId)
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
