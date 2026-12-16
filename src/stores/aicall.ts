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
  const workspaceLoading = ref(false)
  const workspaceSaving = ref(false)
  let saveTimer: ReturnType<typeof setTimeout> | null = null
  let pendingSaveScriptId: number | null = null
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
    voiceprintEnabled: true,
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
      scriptSettings.value = { ...createInitialScriptSettings(), ...(ws.settings || {}) }
      trainHistory.value = Array.isArray(ws.trainHistory) ? ws.trainHistory : []
      activeWorkspaceScriptId.value = scriptId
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
    workspaceSaving.value = true
    try {
      const curScript = scripts.value.find(s => s.id === scriptId)
      const ws = await botApi.saveWorkspace(scriptId, {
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
      const idx = scripts.value.findIndex(s => s.id === ws.script.id)
      if (idx >= 0) scripts.value[idx] = ws.script
      if (Array.isArray(ws.kbItems)) kbItems.value = ws.kbItems
    } finally {
      workspaceSaving.value = false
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
    deleteScript,
    createSemanticLabel,
    deleteSemanticLabel,
    claimSeaCustomer
  }
})
