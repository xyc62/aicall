import { apiRequest } from './http'

export interface DialLeadItem {
  id: number
  taskId: number | null
  taskName: string
  batchNo: string
  phone: string
  customerName: string
  varsJson: string
  status: string
  retryCount: number
  nextRetryAt?: string
  lastCallUuid: string
  createdAt: string
}

export interface DialLeadBatch {
  batchNo: string
  taskId: number | null
  taskName: string
  total: number
  pending: number
  retrying?: number
  done: number
  blocked: number
  createdAt: string
}

export interface DialTaskView {
  id: number
  code: string
  name: string
  ownerUserId?: number | null
  ownerName?: string
  scriptId: number
  script: string
  lineId: number | null
  line: string
  status: 'running' | 'paused'
  pauseReason?: string
  scheduleStart?: string
  scheduleEnd?: string
  maxRetry?: number
  retryIntervalMin?: number
  concurrency: number
  activeCalls: number
  total: number
  done: number
  connected: number
  intentAB: number
  updatedAt: string
}

export interface DialTaskLineOption {
  id: number
  name: string
  enabled: boolean
  dialMode?: DialMode
  ownerUserId?: number | null
  ownerName?: string
  registered?: boolean
  concurrencyLimit: number
  mediaTransport: string
}

export interface DialTaskListResponse {
  tasks: DialTaskView[]
  scripts: { id: number; name: string; enabled: boolean }[]
  lines: DialTaskLineOption[]
  recommendedLineId?: number | null
  tenantMaxConcurrency?: number
  tenantActiveCalls?: number
}

export interface LiveChatMsg {
  type?: 'divider'
  role?: 'customer' | 'ai' | 'agent'
  text: string
  time?: string
  node?: string
  hasAudio?: boolean
  isLlm?: boolean
  tag?: string
  llmMeta?: string
  loseFlag?: boolean
}

export type DialMode = 'sim' | 'chitu_ws' | 'sip_rtp'

export interface LiveCallView {
  uuid: string
  externalCallId?: string
  dialMode?: DialMode
  phone: string
  username: string
  companyName: string
  taskId: number | null
  taskName: string
  scriptId: number | null
  scriptName: string
  intention: 0 | 2 | 9
  talkCount: number
  turnEpoch: number
  grade: string
  durationSec: number
  monitoring: boolean
  handover: boolean
  markedValid: boolean
  remark: string
  endReason: string
  chatList: LiveChatMsg[]
}

export interface QuickDialLineOption {
  id: number
  name: string
  dialMode: DialMode
  concurrencyLimit: number
}

export interface LiveCallsOverview {
  waitCount: number
  callingCount: number
  talkingCount: number
  connectRate: number
  aiNum: number
  taskNum: number
  sipOnline: boolean
  sipExt: string
  wsClients: number
  /** 启用线路摘要；旧版控制面不下发该字段 */
  lines?: QuickDialLineOption[]
}

export interface LiveCallsSnapshot {
  overview: LiveCallsOverview
  calls: LiveCallView[]
}

export const dialApi = {
  listLeads(params?: { taskId?: number; status?: string; q?: string }) {
    const qs = new URLSearchParams()
    if (params?.taskId) qs.set('taskId', String(params.taskId))
    if (params?.status) qs.set('status', params.status)
    if (params?.q) qs.set('q', params.q)
    const suffix = qs.toString() ? `?${qs.toString()}` : ''
    return apiRequest<{ leads: DialLeadItem[]; batches: DialLeadBatch[] }>(`/api/v1/dial/leads${suffix}`)
  },
  importLeads(payload: { taskId?: number | null; batchNo?: string; rawText: string }) {
    return apiRequest<{
      batchNo: string
      imported: number
      duplicateSkipped: number
      blacklistBlocked: number
      invalidSkipped: number
    }>('/api/v1/dial/leads/import', { method: 'POST', body: payload })
  },
  deleteLead(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/dial/leads/${id}`, { method: 'DELETE' })
  },
  bindBatchToTask(payload: { batchNo: string; taskId: number }) {
    return apiRequest<{ batchNo: string; taskId: number; bound: number; duplicateSkipped: number }>(
      '/api/v1/dial/leads/bind-task',
      { method: 'POST', body: payload }
    )
  },
  listTasks() {
    return apiRequest<DialTaskListResponse>('/api/v1/dial/tasks')
  },
  createTask(payload: {
    name: string
    scriptId: number
    lineId?: number | null
    concurrency: number
    scheduleStart?: string
    scheduleEnd?: string
    maxRetry?: number
    retryIntervalMin?: number
    bindBatchNo?: string
    initialLeadsText?: string
  }) {
    return apiRequest<{
      task: DialTaskView
      importSummary?: Record<string, unknown>
      bindSummary?: Record<string, unknown>
    }>('/api/v1/dial/tasks', {
      method: 'POST',
      body: payload
    })
  },
  startTask(id: number) {
    return apiRequest<DialTaskView>(`/api/v1/dial/tasks/${id}/start`, { method: 'POST' })
  },
  pauseTask(id: number) {
    return apiRequest<DialTaskView>(`/api/v1/dial/tasks/${id}/pause`, { method: 'POST' })
  },
  deleteTask(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/dial/tasks/${id}`, { method: 'DELETE' })
  },
  getLiveCalls() {
    return apiRequest<LiveCallsSnapshot>('/api/v1/calls/live')
  },
  quickDial(payload?: {
    phone?: string
    customerName?: string
    companyName?: string
    scriptId?: number
    /** 0 / null = 不绑定线路（模拟联调）；其余为线路 id，呼叫模式随线路 */
    lineId?: number | null
    autoCustomer?: boolean
  }) {
    return apiRequest<LiveCallView>('/api/v1/calls/live/quick-dial', { method: 'POST', body: payload || {} })
  },
  setMonitor(callUuid: string, enabled: boolean) {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/monitor`, { method: 'POST', body: { enabled } })
  },
  setHandover(callUuid: string, enabled: boolean) {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/handover`, { method: 'POST', body: { enabled } })
  },
  agentSay(callUuid: string, text: string) {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/agent-say`, { method: 'POST', body: { text } })
  },
  customerSay(callUuid: string, text = '') {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/customer-say`, { method: 'POST', body: { text } })
  },
  markValid(callUuid: string, valid: boolean) {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/mark-valid`, { method: 'POST', body: { valid } })
  },
  saveRemark(callUuid: string, remark: string) {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/remark`, { method: 'POST', body: { remark } })
  },
  hangup(callUuid: string) {
    return apiRequest<LiveCallView>(`/api/v1/calls/live/${callUuid}/hangup`, { method: 'POST' })
  }
}

export function connectLiveCallsWs(
  onEvent: (evt: { type: string; call?: LiveCallView; callUuid?: string }) => void,
  onStatus?: (connected: boolean, isReconnect: boolean) => void
) {
  let ws: WebSocket | null = null
  let closed = false
  let hasConnectedOnce = false
  let backoffMs = 2000
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null
  let pingTimer: ReturnType<typeof setInterval> | null = null

  function open() {
    if (closed) return
    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    ws = new WebSocket(`${proto}//${window.location.host}/ws/calls`)
    ws.onopen = () => {
      const isReconnect = hasConnectedOnce
      hasConnectedOnce = true
      backoffMs = 2000
      onStatus?.(true, isReconnect)
      if (pingTimer) clearInterval(pingTimer)
      pingTimer = setInterval(() => {
        if (ws && ws.readyState === WebSocket.OPEN) ws.send('ping')
      }, 20000)
    }
    ws.onmessage = ev => {
      try {
        const data = JSON.parse(ev.data)
        if (data && data.type && data.type !== 'pong') {
          onEvent(data)
        }
      } catch {
        // ignore non-json frames
      }
    }
    ws.onclose = () => {
      onStatus?.(false, false)
      if (pingTimer) {
        clearInterval(pingTimer)
        pingTimer = null
      }
      if (!closed) {
        const jitter = Math.floor(Math.random() * 600)
        reconnectTimer = setTimeout(open, backoffMs + jitter)
        backoffMs = Math.min(backoffMs * 2, 30000)
      }
    }
    ws.onerror = () => {
      onStatus?.(false, false)
    }
  }

  open()
  return () => {
    closed = true
    if (reconnectTimer) clearTimeout(reconnectTimer)
    if (pingTimer) clearInterval(pingTimer)
    if (ws && ws.readyState <= WebSocket.OPEN) ws.close()
  }
}
