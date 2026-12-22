import { apiRequest, appendTenantQuery } from './http'
import type {
  AfterCallRule,
  BotGroup,
  FlowType,
  KnowledgeGroup,
  KnowledgeItem,
  ScriptFlow,
  ScriptItem,
  ScriptSettings,
  SemanticLabel,
  SystemKeywordLibrary,
  TrainBatchRecord
} from '@/types/domain'

export interface ScriptWorkspaceResponse {
  script: ScriptItem
  revision: {
    id: number
    versionNo: number
    compiledHash: string
    createdAt: string
  }
  flows: Record<FlowType, ScriptFlow[]>
  kbGroups: KnowledgeGroup[]
  kbItems: KnowledgeItem[]
  afterCallRules: AfterCallRule[]
  settings: ScriptSettings
  trainHistory: TrainBatchRecord[]
}

export interface CompileReloadResponse {
  script: ScriptItem
  compiledHash: string
  warnings: string[]
  nodeCount: number
  kbCount: number
  runtimeSynced?: boolean
  runtimeSync: Record<string, unknown>
}

export interface ScriptExportPackage {
  format: string
  schemaVersion: number
  exportedAt: string
  script: {
    name: string
    category: string
    industry: string
    subIndustry: string
    desc: string
  }
  flows: Record<FlowType, ScriptFlow[]>
  kbGroups: KnowledgeGroup[]
  kbItems: KnowledgeItem[]
  afterCallRules: AfterCallRule[]
  settings: ScriptSettings
}

export interface ScriptImportResponse {
  script: ScriptItem
  importedFlowCount: number
  importedNodeCount: number
  importedKbCount: number
}

export interface SimDecisionTrace {
  turnEpoch: number
  fromNodeId: number | null
  fromNodeName: string
  toNodeId: number
  toNodeName: string
  mainResumeNodeId: number
  matchedBy: string
  matchedRule: string
  dropped: boolean
  dropReason: string
  guardsTriggered: string[]
  callEnded: boolean
  endReason: string
}

export interface SimTurnResponse {
  sessionId: string
  turnEpoch: number
  currentNodeId: number
  mainResumeNodeId: number
  grade: string
  semanticHits: string[]
  scriptTags: string[]
  rounds: number
  duration: number
  callEnded: boolean
  endReason: string
  joinBlacklist: boolean
  analysis: string
  messages: { role: 'bot' | 'user'; nodeName: string; text: string }[]
  decisionTrace: SimDecisionTrace
}

export interface SimBatchCaseResult {
  name: string
  passed: boolean
  detail: string
}

export interface SimBatchResponse {
  record: TrainBatchRecord
  report: {
    scriptId: number
    compiledHash: string
    passedCases: number
    totalCases: number
    totalRounds: number
    cases: SimBatchCaseResult[]
  }
}

export interface ScriptAudioMeta {
  key: string
  exists: boolean
  ext: string
  contentType: string
  sizeBytes: number
  source: 'record' | 'tts' | 'clone'
  voiceCode: string
  durationMs: number
  updatedAt: number
}

export interface AvailableCloneVoice {
  id: number
  username: string
  displayName?: string
  versionNo: number
  providerEngine: string
  providerStatus?: string
  speechSeconds?: number
  hasRefAudio?: boolean
  voiceCode: string
  label: string
}

export const botApi = {
  getSystemKeywords() {
    return apiRequest<SystemKeywordLibrary>('/api/v1/bot/system-keywords')
  },
  listGroups() {
    return apiRequest<BotGroup[]>('/api/v1/bot/groups')
  },
  createGroup(name: string) {
    return apiRequest<BotGroup>('/api/v1/bot/groups', { method: 'POST', body: { name } })
  },
  deleteGroup(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/bot/groups/${id}`, { method: 'DELETE' })
  },
  listScripts() {
    return apiRequest<ScriptItem[]>('/api/v1/bot/scripts')
  },
  createScript(payload: {
    name: string
    category?: string
    groupId?: number
    industry?: string
    subIndustry?: string
    desc?: string
  }) {
    return apiRequest<ScriptItem>('/api/v1/bot/scripts', { method: 'POST', body: payload })
  },
  getWorkspace(scriptId: number) {
    return apiRequest<ScriptWorkspaceResponse>(`/api/v1/bot/scripts/${scriptId}`)
  },
  saveWorkspace(scriptId: number, payload: Record<string, unknown>) {
    return apiRequest<ScriptWorkspaceResponse>(`/api/v1/bot/scripts/${scriptId}/workspace`, {
      method: 'PUT',
      body: payload
    })
  },
  enableScript(scriptId: number) {
    return apiRequest<ScriptItem>(`/api/v1/bot/scripts/${scriptId}/enable`, { method: 'POST' })
  },
  reloadScript(scriptId: number) {
    return apiRequest<CompileReloadResponse>(`/api/v1/bot/scripts/${scriptId}/reload`, { method: 'POST' })
  },
  publishScript(scriptId: number) {
    return apiRequest<CompileReloadResponse>(`/api/v1/bot/scripts/${scriptId}/publish`, { method: 'POST' })
  },
  exportScript(scriptId: number) {
    return apiRequest<ScriptExportPackage>(`/api/v1/bot/scripts/${scriptId}/export`)
  },
  importScript(payload: {
    name?: string
    groupId?: number
    category?: string
    packageData: Record<string, unknown>
  }) {
    return apiRequest<ScriptImportResponse>('/api/v1/bot/scripts/import', { method: 'POST', body: payload })
  },
  deleteScript(scriptId: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/bot/scripts/${scriptId}`, { method: 'DELETE' })
  },
  listSemanticLabels() {
    return apiRequest<SemanticLabel[]>('/api/v1/bot/semantic-labels')
  },
  createSemanticLabel(name: string, keys: string) {
    return apiRequest<SemanticLabel>('/api/v1/bot/semantic-labels', { method: 'POST', body: { name, keys } })
  },
  deleteSemanticLabel(id: number) {
    return apiRequest<{ deleted: boolean }>(`/api/v1/bot/semantic-labels/${id}`, { method: 'DELETE' })
  },
  simStart(scriptId: number, payload?: { mode?: string; variables?: Record<string, string> }) {
    return apiRequest<SimTurnResponse>(`/api/v1/bot/scripts/${scriptId}/sim/start`, {
      method: 'POST',
      body: payload || {}
    })
  },
  simTurn(
    scriptId: number,
    payload: {
      sessionId: string
      text: string
      clientEpoch?: number
      aiSpeaking?: boolean
      playbackProgressPct?: number
      utteranceId?: string
    }
  ) {
    return apiRequest<SimTurnResponse>(`/api/v1/bot/scripts/${scriptId}/sim/turn`, {
      method: 'POST',
      body: payload
    })
  },
  simBatch(scriptId: number) {
    return apiRequest<SimBatchResponse>(`/api/v1/bot/scripts/${scriptId}/sim/batch`, {
      method: 'POST',
      body: {}
    })
  },
  listTrainHistory(scriptId: number) {
    return apiRequest<TrainBatchRecord[]>(`/api/v1/bot/scripts/${scriptId}/train-history`)
  },
  listAvailableCloneVoices() {
    return apiRequest<AvailableCloneVoice[]>('/api/v1/bot/voices')
  },
  uploadCloneVoice(body: {
    username?: string
    displayName: string
    providerEngine: 'qianwen' | 'local'
    source: 'mic' | 'upload' | 'provider_id'
    audioBase64?: string
    fileName?: string
    mimeType?: string
    durationSec?: number
    providerVoiceId?: string
    enrollAudioUrl?: string
    autoApprove?: boolean
    note?: string
  }) {
    return apiRequest<{
      voice: Record<string, unknown>
      voiceCode: string
      enrollDetail: string
      enrollFailed?: boolean
      pregen: Record<string, unknown>
    }>('/api/v1/bot/voices', { method: 'POST', body })
  },
  // Played straight from the URL by an <audio> element, so the tenant travels as a query parameter
  cloneVoicePreviewUrl(id: number, kind: 'auto' | 'ref' | 'synth' = 'auto') {
    return appendTenantQuery(`/api/v1/bot/voices/${id}/preview?kind=${kind}&_t=${Date.now()}`)
  },
  listScriptAudio(scriptId: number) {
    return apiRequest<{ scriptId: number; items: Record<string, ScriptAudioMeta>; offline?: boolean }>(
      `/api/v1/bot/scripts/${scriptId}/audio`
    )
  },
  scriptAudioUrl(scriptId: number, itemKey: string) {
    return appendTenantQuery(
      `/api/v1/bot/scripts/${scriptId}/audio/${encodeURIComponent(itemKey)}?_t=${Date.now()}`
    )
  },
  synthesizeScriptAudio(
    scriptId: number,
    itemKey: string,
    payload: { text: string; voiceCode?: string; voiceProfileId?: number; mode?: 'tts' | 'clone' }
  ) {
    return apiRequest<{ ok: boolean; item: ScriptAudioMeta }>(
      `/api/v1/bot/scripts/${scriptId}/audio/${encodeURIComponent(itemKey)}/synthesize`,
      { method: 'POST', body: payload }
    )
  },
  uploadScriptAudio(
    scriptId: number,
    itemKey: string,
    payload: { audioBase64: string; fileName: string; mimeType: string; durationMs?: number }
  ) {
    return apiRequest<{ ok: boolean; item: ScriptAudioMeta }>(
      `/api/v1/bot/scripts/${scriptId}/audio/${encodeURIComponent(itemKey)}/upload`,
      { method: 'POST', body: payload }
    )
  },
  deleteScriptAudio(scriptId: number, itemKey: string) {
    return apiRequest<{ ok: boolean; deleted: boolean; key: string }>(
      `/api/v1/bot/scripts/${scriptId}/audio/${encodeURIComponent(itemKey)}`,
      { method: 'DELETE' }
    )
  }
}
