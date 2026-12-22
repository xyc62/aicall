import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { botApi, type CompileReloadResponse } from '@/api/bot'
import {
  createInitialActiveCalls,
  createInitialAfterCallRules,
  createInitialBotGroups,
  createInitialCallRecords,
  createInitialCustomers,
  createInitialFlows,
  createInitialKbGroups,
  createInitialKbItems,
  createInitialScriptSettings,
  createInitialScripts,
  createInitialSeaCustomers,
  createInitialSemanticLabels,
  createInitialShieldCategories,
  createInitialTasks,
  createInitialTrainHistory,
  createInitialVoiceprints
} from '@/data/seed'
import type {
  AfterCallRule,
  BotGroup,
  CallRecordItem,
  CallTaskItem,
  CustomerItem,
  FlowType,
  KnowledgeGroup,
  KnowledgeItem,
  LiveCallSession,
  ScriptFlow,
  ScriptItem,
  ScriptSettings,
  SeaCustomerItem,
  SemanticLabel,
  ShieldCategory,
  TrainBatchRecord,
  VoiceprintItem
} from '@/types/domain'

// The three settings the editor offers a fixed list for. Scripts saved before those lists existed carry other
// values ("none" / "office", a volume of 18, a sentence number of 500), which the editor would show as a blank
// control or as the raw number.
const BACK_VOICE_OPTIONS: ReadonlySet<string> = new Set([
  '办公室轻度环境音（FreeSWITCH）',
  '呼叫中心标准底噪',
  '无背景音'
])
const LEGACY_BACK_VOICE: ReadonlyMap<string, string> = new Map([
  ['none', '无背景音'],
  ['office', '办公室轻度环境音（FreeSWITCH）']
])
const BACK_VOLUME_OPTIONS: ReadonlySet<number> = new Set([-2, -1, 0, 1, 2])
const ASR_START_SENTENCE_OPTIONS: ReadonlySet<number> = new Set([0, 1, 2, 3])

function pickListedNumber(value: unknown, options: ReadonlySet<number>, fallback: number): number {
  return typeof value === 'number' && options.has(value) ? value : fallback
}

/** Bring the three list-valued settings onto their list. Nothing in a call reads them, so this only changes what the editor shows. */
function normalizeScriptSettings(raw: ScriptSettings): ScriptSettings {
  const backVoice = typeof raw.backVoice === 'string' ? raw.backVoice.trim() : ''
  return {
    ...raw,
    backVoice: LEGACY_BACK_VOICE.get(backVoice) ?? (BACK_VOICE_OPTIONS.has(backVoice) ? backVoice : '无背景音'),
    backVolume: pickListedNumber(raw.backVolume, BACK_VOLUME_OPTIONS, 0),
    asrStartSentence: pickListedNumber(raw.asrStartSentence, ASR_START_SENTENCE_OPTIONS, 1)
  }
}

export const useAiCallStore = defineStore('aicall', () => {
  const botGroups = ref<BotGroup[]>(createInitialBotGroups())
  const scripts = ref<ScriptItem[]>(createInitialScripts())
  const flows = ref<Record<FlowType, ScriptFlow[]>>(createInitialFlows())
  const kbGroups = ref<KnowledgeGroup[]>(createInitialKbGroups())
  const kbItems = ref<KnowledgeItem[]>(createInitialKbItems())
  const afterCallRules = ref<AfterCallRule[]>(createInitialAfterCallRules())
  const scriptSettings = ref<ScriptSettings>(createInitialScriptSettings())
  const semanticLabels = ref<SemanticLabel[]>(createInitialSemanticLabels())
  const trainHistory = ref<TrainBatchRecord[]>(createInitialTrainHistory())

  const botLoaded = ref(false)
  const activeWorkspaceScriptId = ref<number | null>(null)
  const workspaceVersionNo = ref<number | null>(null)
  const workspaceLoading = ref(false)
  const workspaceSaving = ref(false)
  let saveTimer: ReturnType<typeof setTimeout> | null = null
  let pendingSaveScriptId: number | null = null
  let inFlightSavePromise: Promise<void> | null = null
  let workspaceLoadSeq = 0

  // 正在呼叫实时监控
  const callingOverview = ref({
    waitCount: 1032,
    callingCount: 14,
    connectRate: 58.3,
    aiNum: 2,
    taskNum: 3,
    sipOnline: true,
    sipExt: '8006'
  })
  const activeCalls = ref<LiveCallSession[]>(createInitialActiveCalls())

  // 天盾拦截
  const dayShield = ref({
    superAdminView: false,
    sysCategories: createInitialShieldCategories() as ShieldCategory[],
    customWords: ['不需要推销', '同行勿扰', '不要加我微信'],
    joinBlacklist: false,
    blacklistDays: -1,
    voiceprintEnabled: false,
    voiceprintAccounts: [
      { id: 'acc-1', label: 'hz_admin（张顾问）' },
      { id: 'acc-2', label: 'sh_ops（李顾问）' }
    ],
    voiceprints: createInitialVoiceprints() as VoiceprintItem[]
  })

  // 外呼与 CRM 业务数据
  const tasks = ref<CallTaskItem[]>(createInitialTasks())
  const callRecords = ref<CallRecordItem[]>(createInitialCallRecords())
  const customers = ref<CustomerItem[]>(createInitialCustomers())
  const seaCustomers = ref<SeaCustomerItem[]>(createInitialSeaCustomers())

  const liveTalkingCount = computed(() => activeCalls.value.filter(c => c.intention === 2).length)

  function getScriptById(id: number): ScriptItem {
    return scripts.value.find(s => s.id === id) || scripts.value[0]
  }

  async function fetchBotCatalog() {
    const [grps, scs, lbls] = await Promise.all([
      botApi.listGroups(),
      botApi.listScripts(),
      botApi.listSemanticLabels()
    ])
    botGroups.value = grps
    scripts.value = scs
    semanticLabels.value = lbls
    botLoaded.value = true
  }

  async function fetchSemanticLabels() {
    semanticLabels.value = await botApi.listSemanticLabels()
  }

  async function flushPendingSave() {
    if (saveTimer) {
      clearTimeout(saveTimer)
      saveTimer = null
    }
    if (pendingSaveScriptId !== null && pendingSaveScriptId === activeWorkspaceScriptId.value) {
      const target = pendingSaveScriptId
      pendingSaveScriptId = null
      await persistWorkspace(target)
    } else {
      pendingSaveScriptId = null
    }
  }

  async function loadScriptWorkspace(scriptId: number) {
    // Flush any pending unsaved edits on previous script before switching!
    if (activeWorkspaceScriptId.value !== null && activeWorkspaceScriptId.value !== scriptId) {
      await flushPendingSave().catch(() => {})
    }
    const seq = ++workspaceLoadSeq
    workspaceLoading.value = true
    try {
      const ws = await botApi.getWorkspace(scriptId)
      if (seq !== workspaceLoadSeq) return ws

      const idx = scripts.value.findIndex(s => s.id === ws.script.id)
      if (idx >= 0) scripts.value[idx] = ws.script
      else scripts.value.unshift(ws.script)

      flows.value = {
        10: Array.isArray(ws.flows[10]) ? ws.flows[10] : [],
        20: Array.isArray(ws.flows[20]) ? ws.flows[20] : []
      }
      kbGroups.value = ws.kbGroups?.length ? ws.kbGroups : createInitialKbGroups()
      kbItems.value = Array.isArray(ws.kbItems) ? ws.kbItems : []
      afterCallRules.value = Array.isArray(ws.afterCallRules) ? ws.afterCallRules : []
      scriptSettings.value = normalizeScriptSettings({
        ...createInitialScriptSettings(),
        ...(ws.settings || {})
      })
      trainHistory.value = Array.isArray(ws.trainHistory) ? ws.trainHistory : []
      activeWorkspaceScriptId.value = scriptId
      workspaceVersionNo.value = ws.revision?.versionNo ?? null
      return ws
    } finally {
      if (seq === workspaceLoadSeq) workspaceLoading.value = false
    }
  }

  async function persistWorkspace(scriptId: number) {
    if (saveTimer) {
      clearTimeout(saveTimer)
      saveTimer = null
    }
    pendingSaveScriptId = null
    if (activeWorkspaceScriptId.value !== scriptId) return
    if (inFlightSavePromise) {
      await inFlightSavePromise.catch(() => {})
      if (activeWorkspaceScriptId.value !== scriptId) return
    }
    const run = (async () => {
      workspaceSaving.value = true
      try {
        const curScript = scripts.value.find(s => s.id === scriptId)
        const ws = await botApi.saveWorkspace(scriptId, {
          expectedVersionNo: workspaceVersionNo.value ?? undefined,
          flows: flows.value,
          kbGroups: kbGroups.value,
          kbItems: kbItems.value,
          afterCallRules: afterCallRules.value,
          settings: scriptSettings.value,
          meta: curScript
            ? {
                name: curScript.name,
                desc: curScript.desc,
                industry: curScript.industry,
                subIndustry: curScript.subIndustry,
                groupId: curScript.groupId
              }
            : undefined
        })
        if (activeWorkspaceScriptId.value !== scriptId) return
        workspaceVersionNo.value = ws.revision?.versionNo ?? workspaceVersionNo.value
        const idx = scripts.value.findIndex(s => s.id === ws.script.id)
        if (idx >= 0) scripts.value[idx] = ws.script
        if (Array.isArray(ws.kbItems)) kbItems.value = ws.kbItems
      } finally {
        workspaceSaving.value = false
      }
    })()
    inFlightSavePromise = run
    try {
      await run
    } finally {
      if (inFlightSavePromise === run) {
        inFlightSavePromise = null
      }
    }
  }

  function markScriptNeedsReload(scriptId?: number) {
    const targetId = scriptId ?? activeWorkspaceScriptId.value ?? scripts.value[0]?.id
    const s = scripts.value.find(x => x.id === targetId)
    if (s) s.needsReload = true
    if (targetId && activeWorkspaceScriptId.value === targetId) {
      if (saveTimer) clearTimeout(saveTimer)
      pendingSaveScriptId = targetId
      saveTimer = setTimeout(() => {
        void persistWorkspace(targetId).catch((e: unknown) => {
          ElMessage.error(e instanceof Error ? `自动保存失败：${e.message}` : '自动保存话术失败')
        })
      }, 450)
    }
  }

  async function reloadScript(scriptId: number, publish = false): Promise<CompileReloadResponse> {
    if (activeWorkspaceScriptId.value === scriptId) {
      await persistWorkspace(scriptId)
    }
    const res = publish ? await botApi.publishScript(scriptId) : await botApi.reloadScript(scriptId)
    const idx = scripts.value.findIndex(s => s.id === res.script.id)
    if (idx >= 0) scripts.value[idx] = res.script
    return res
  }

  async function enableScript(scriptId: number) {
    await botApi.enableScript(scriptId)
    scripts.value.forEach(s => {
      s.enabled = s.id === scriptId
    })
  }

  async function createGroup(name: string) {
    const created = await botApi.createGroup(name)
    botGroups.value.push(created)
    return created
  }

  async function createScript(payload: { name: string; groupId?: number; category?: string }) {
    const created = await botApi.createScript(payload)
    scripts.value.unshift(created)
    return created
  }

  async function exportScript(scriptId: number): Promise<string> {
    if (activeWorkspaceScriptId.value === scriptId) {
      await flushPendingSave().catch(() => {})
    }
    const pkg = await botApi.exportScript(scriptId)
    const rawName = (pkg.script?.name || `script-${scriptId}`).trim()
    const safeName = rawName.replace(/[\\/:*?"<>|]/g, '_') || `script-${scriptId}`
    const fileName = `${safeName}.bot.json`
    const blob = new Blob([JSON.stringify(pkg, null, 2)], { type: 'application/json;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = fileName
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    return fileName
  }

  async function importScript(payload: {
    name?: string
    groupId?: number
    category?: string
    packageData: Record<string, unknown>
  }) {
    const res = await botApi.importScript(payload)
    scripts.value.unshift(res.script)
    return res
  }

  async function deleteScript(scriptId: number) {
    if (pendingSaveScriptId === scriptId) {
      if (saveTimer) clearTimeout(saveTimer)
      saveTimer = null
      pendingSaveScriptId = null
    }
    await botApi.deleteScript(scriptId)
    scripts.value = scripts.value.filter(s => s.id !== scriptId)
    if (activeWorkspaceScriptId.value === scriptId) {
      activeWorkspaceScriptId.value = null
    }
  }

  async function createSemanticLabel(name: string, keys: string) {
    const created = await botApi.createSemanticLabel(name, keys)
    semanticLabels.value.unshift(created)
    return created
  }

  async function deleteSemanticLabel(id: number) {
    await botApi.deleteSemanticLabel(id)
    semanticLabels.value = semanticLabels.value.filter(l => l.id !== id)
  }

  function claimSeaCustomer(index: number): SeaCustomerItem | null {
    const [item] = seaCustomers.value.splice(index, 1)
    if (!item) return null
    customers.value.unshift({
      id: `CUS-${1090 + customers.value.length}`,
      name: item.name,
      phone: item.phone,
      grade: item.grade,
      owner: '张顾问',
      source: item.source,
      nextFollow: '2026-12-15 10:00',
      tags: ['公海领取'],
      status: '待跟进'
    })
    return item
  }

  return {
    botGroups,
    scripts,
    flows,
    kbGroups,
    kbItems,
    afterCallRules,
    scriptSettings,
    semanticLabels,
    trainHistory,
    botLoaded,
    activeWorkspaceScriptId,
    workspaceLoading,
    workspaceSaving,
    callingOverview,
    activeCalls,
    dayShield,
    tasks,
    callRecords,
    customers,
    seaCustomers,
    liveTalkingCount,
    getScriptById,
    fetchBotCatalog,
    fetchSemanticLabels,
    flushPendingSave,
    loadScriptWorkspace,
    persistWorkspace,
    markScriptNeedsReload,
    reloadScript,
    enableScript,
    createGroup,
    createScript,
    exportScript,
    importScript,
    deleteScript,
    createSemanticLabel,
    deleteSemanticLabel,
    claimSeaCustomer
  }
})
