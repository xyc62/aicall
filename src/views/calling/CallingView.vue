<template>
  <div class="calling-shell">
    <!-- 顶部 KPI 与实时筛选栏（移动端进入对话详情时自动收起以留出更大消息区） -->
    <div v-if="!(appStore.isMobile && mobileInChat && activeCall)" class="calling-kpi-bar">
      <div class="kpi-metrics tabular">
        <span>待拨打 <strong>{{ ov.waitCount }}</strong></span>
        <span>正在呼叫 <strong>{{ ov.callingCount }}</strong></span>
        <span>正在通话 <strong style="color: var(--app-success)">{{ talkingCount }}</strong></span>
        <span>实时接通率 <strong>{{ ov.connectRate }}%</strong></span>
        <span class="desktop-only">AI 坐席 <strong>{{ ov.aiNum }}</strong></span>
        <span class="desktop-only">运行任务 <strong>{{ ov.taskNum }}</strong></span>
        <el-tag :type="wsConnected ? 'success' : 'warning'" size="small" effect="plain">
          {{ wsConnected ? 'WS实时流在线' : 'WS重连中' }}
        </el-tag>
        <InfoTip text="通过 WebSocket (/ws/calls) 实时推送通话对话：左侧客户白底气泡、右侧 AI 微信绿气泡；底部支持备注保存及监听、人工接管（静音 AI）、标为有效、挂断实时控制。" />
      </div>

      <div class="kpi-controls">
        <el-button size="small" type="primary" :loading="quickDialing" @click="openQuickDial">
          发起实时外呼
        </el-button>
        <el-tag :type="ov.sipOnline ? 'primary' : 'warning'" size="small" effect="plain" class="desktop-only">
          {{ ov.sipOnline ? `线路在线 · ${ov.sipExt}` : '无实线在线' }}
        </el-tag>

        <el-select v-model="roundFilter" size="small" style="width: 128px">
          <el-option :value="0" label="所有轮次" />
          <el-option :value="1" label="≥ 1 轮对话" />
          <el-option :value="2" label="≥ 2 轮对话" />
          <el-option :value="3" label="≥ 3 轮对话" />
        </el-select>

        <el-segmented
          v-if="!appStore.isMobile"
          v-model="viewMode"
          size="small"
          :options="[
            { label: '微信主窗', value: 'wechat' },
            { label: '4路同屏', value: 'lanes' }
          ]"
        />
      </div>
    </div>

    <!-- 4路同屏监看模式 -->
    <div v-if="viewMode === 'lanes' && !appStore.isMobile" class="lanes-grid">
      <div v-for="c in activeTalkingLanes" :key="c.uuid" class="app-card lane-card">
        <div class="lane-head">
          <div class="lane-title">
            <strong class="truncate">{{ c.username }} · <span class="tabular">{{ c.phone }}</span></strong>
            <span class="lane-sub truncate">{{ c.taskName }}</span>
          </div>
          <el-tag :type="sessionTag(c).type" size="small">{{ sessionTag(c).label }}</el-tag>
        </div>

        <div class="lane-chat">
          <div
            v-for="(m, idx) in c.chatList.filter(x => x.type !== 'divider').slice(-4)"
            :key="idx"
            class="lane-msg"
            :class="m.role === 'customer' ? 'cust' : 'ai'"
          >
            {{ m.text }}
          </div>
        </div>

        <div class="lane-foot">
          <el-button size="small" @click="enterWechatAndAction(c, 'monitor')">监听</el-button>
          <el-button size="small" type="primary" @click="enterWechatAndAction(c, 'handover')">接管</el-button>
          <el-button size="small" type="success" plain @click="markValid(c)">有效</el-button>
        </div>
      </div>
      <div v-if="!activeTalkingLanes.length" class="lanes-empty">
        <el-empty description="当前暂无正在通话窗口，可点击右上角「发起实时外呼」或在「多任务呼叫」启动队列" />
      </div>
    </div>

    <!-- 仿微信主从双栏（默认） -->
    <div v-else class="wx-layout" :class="{ 'mobile-in-chat': mobileInChat && !!activeCall }">
      <!-- 左侧仿微信会话列表 -->
      <aside class="wx-sidebar">
        <div class="wx-search">
          <el-input v-model="search" placeholder="搜索号码、客户或任务..." clearable />
        </div>
        <div class="wx-list">
          <template v-for="(list, taskName) in groupedCalls" :key="taskName">
            <div class="wx-group-head">{{ taskName }}</div>
            <div
              v-for="c in list"
              :key="c.uuid"
              class="wx-item"
              :class="{ active: activeCall?.uuid === c.uuid }"
              @click="pickCall(c.uuid)"
            >
              <div class="wx-avatar cust">{{ (c.username || '客').charAt(0) }}</div>
              <div class="wx-item-body">
                <div class="wx-item-top">
                  <strong class="truncate">{{ c.username }} <span class="tabular phone-sub">{{ c.phone }}</span></strong>
                  <span class="wx-item-meta">
                    <span class="tabular round-sub" :title="`客户发言 ${c.talkCount} 轮`">{{ c.talkCount }} 轮</span>
                    <span class="tabular time-sub">{{ formatSec(c.durationSec) }}</span>
                  </span>
                </div>
                <div class="wx-preview truncate">{{ getLastText(c) }}</div>
                <div class="wx-tags">
                  <el-tag :type="sessionTag(c).type" size="small">{{ sessionTag(c).label }}</el-tag>
                  <el-tag v-if="c.grade" type="info" effect="plain" size="small">{{ c.grade }}</el-tag>
                  <el-tag v-if="c.markedValid" type="success" effect="plain" size="small">有效</el-tag>
                </div>
              </div>
            </div>
          </template>
          <el-empty v-if="!filteredCalls.length" description="暂无实时会话">
            <el-button size="small" type="primary" @click="openQuickDial">发起实时外呼</el-button>
          </el-empty>
        </div>
      </aside>

      <!-- 右侧仿微信实时对话主窗 -->
      <section v-if="activeCall" class="wx-chat-pane">
        <div class="wx-chat-head">
          <div class="wx-head-left">
            <el-button v-if="appStore.isMobile" class="mob-touch" size="small" @click="mobileInChat = false">← 会话</el-button>
            <div>
              <div class="wx-head-title">
                <strong>{{ activeCall.username }}</strong>
                <span class="tabular phone-sub">{{ activeCall.phone }}</span>
                <el-tag :type="sessionTag(activeCall).type" size="small">{{ sessionTag(activeCall).label }}</el-tag>
                <el-tag :type="dialModeTagType(activeCall.dialMode)" size="small" effect="plain">
                  {{ dialModeLabel(activeCall.dialMode) }}
                </el-tag>
                <el-tag v-if="activeCall.markedValid" type="success" size="small">有效客户</el-tag>
              </div>
              <div class="wx-head-sub">
                <span>{{ activeCall.companyName }} · {{ activeCall.scriptName }} · Epoch #{{ activeCall.turnEpoch }}</span>
                <span
                  v-if="activeCall.externalCallId"
                  class="callid-chip tabular"
                  title="点击复制赤兔/线路外部 CallID"
                  @click="copyCallId(activeCall.externalCallId)"
                >
                  CallID: {{ activeCall.externalCallId }}
                </span>
              </div>
            </div>
          </div>

          <div class="wx-head-right">
            <el-tag type="info" class="tabular">时长 {{ formatSec(activeCall.durationSec) }}</el-tag>
            <el-button
              v-if="activeCall.intention === 2 && isSimCall(activeCall)"
              size="small"
              type="primary"
              plain
              :loading="advancing"
              @click="advanceTurn()"
            >
              模拟客户应答
            </el-button>
          </div>
        </div>

        <!-- 监听 / 人工接管状态横幅 -->
        <div v-if="activeCall.handover" class="status-strip handover">
          <span><span class="pulse-dot" style="margin-right: 6px" />已切换为人工坐席接管（分机 {{ ov.sipExt }}），AI 引擎已静音让出通话</span>
          <el-button size="small" @click="setHandover(activeCall, false)">交还 AI 继续</el-button>
        </div>
        <div v-else-if="activeCall.monitoring" class="status-strip monitoring">
          <span><span class="pulse-dot" style="margin-right: 6px" />当前正在被监听（分机 {{ ov.sipExt }} 单向静默监听中）</span>
          <el-button size="small" @click="toggleMonitor(activeCall)">关闭监听</el-button>
        </div>

        <!-- 仿微信消息流 -->
        <div ref="msgScrollRef" class="wx-msg-scroll">
          <template v-for="(m, idx) in activeCall.chatList" :key="idx">
            <div v-if="m.type === 'divider'" class="wx-divider">
              <span>{{ m.text }}</span>
            </div>

            <div v-else class="wx-row" :class="m.role === 'customer' ? 'left' : 'right'">
              <div class="wx-avatar" :class="m.role === 'customer' ? 'cust' : m.role === 'agent' ? 'agent' : 'ai'">
                {{ m.role === 'customer' ? (activeCall.username || '客').charAt(0) : m.role === 'agent' ? '坐' : 'AI' }}
              </div>
              <div class="wx-col">
                <div class="wx-sender">
                  <span>{{ m.role === 'customer' ? activeCall.username : m.role === 'agent' ? m.node || '人工坐席接管' : m.node || 'AI 语音助手' }}</span>
                  <el-tag v-if="m.isLlm" size="small" type="primary">大模型</el-tag>
                </div>
                <div
                  class="wx-bubble"
                  :class="{
                    'ai-bubble': m.role === 'ai',
                    'agent-bubble': m.role === 'agent',
                    'lost-line': m.loseFlag
                  }"
                >
                  {{ m.text }}
                </div>
                <div class="wx-meta">
                  <span class="tabular">{{ m.time }}</span>
                  <el-tag v-if="m.tag" size="small" type="info">{{ m.tag }}</el-tag>
                </div>
              </div>
            </div>
          </template>
        </div>

        <!-- 底部真实操作区 -->
        <div class="wx-bottom">
          <div v-if="activeCall.handover && activeCall.intention === 2" class="wx-input-row">
            <el-input
              v-model="agentReply"
              placeholder="输入人工坐席回复内容按回车发送..."
              @keyup.enter="sendAgentReply"
            />
            <el-button class="mob-touch" type="primary" size="small" :loading="sendingAgent" @click="sendAgentReply">发送人工回复</el-button>
          </div>

          <div v-else-if="activeCall.intention === 2 && isSimCall(activeCall)" class="wx-input-row">
            <el-input
              v-model="simCustomerText"
              placeholder="输入模拟客户语句（留空点右侧按钮按预设推进）..."
              @keyup.enter="advanceTurn(simCustomerText)"
            />
            <el-button class="mob-touch" size="small" :loading="advancing" @click="advanceTurn(simCustomerText)">注入客户语句</el-button>
          </div>

          <div class="wx-input-row">
            <el-input v-model="remarkDraft" placeholder="请输入客户描述备注..." />
            <el-button class="mob-touch" size="small" type="primary" plain @click="saveRemark">保存备注</el-button>
          </div>

          <div class="wx-action-bar">
            <div class="wx-action-btns">
              <el-button
                class="mob-touch"
                size="small"
                :type="activeCall.monitoring ? 'primary' : 'default'"
                plain
                :disabled="activeCall.intention !== 2"
                @click="toggleMonitor(activeCall)"
              >
                {{ activeCall.monitoring ? '取消监听' : '监听' }}
              </el-button>
              <el-button
                class="mob-touch"
                size="small"
                type="primary"
                :disabled="activeCall.intention !== 2 || activeCall.handover"
                @click="setHandover(activeCall, true)"
              >
                {{ activeCall.handover ? '已人工接管' : '接管' }}
              </el-button>
              <el-button
                class="mob-touch"
                size="small"
                type="success"
                :plain="!activeCall.markedValid"
                @click="markValid(activeCall)"
              >
                {{ activeCall.markedValid ? '✓ 已标有效' : '有效' }}
              </el-button>
              <el-button
                class="mob-touch"
                size="small"
                type="danger"
                plain
                :disabled="activeCall.intention === 9"
                @click="hangupCall(activeCall)"
              >
                挂断
              </el-button>
            </div>
            <span class="desktop-only dir-hint">左侧为客户回复 · 右侧为 AI / 坐席回复</span>
          </div>
        </div>
      </section>

      <section v-else class="wx-chat-pane wx-empty-pane">
        <el-empty description="当前暂无正在进行的通话，可发起实时外呼或在「多任务呼叫」启动任务">
          <div style="display: flex; gap: 8px; justify-content: center; flex-wrap: wrap">
            <el-button type="primary" @click="openQuickDial">发起实时外呼</el-button>
            <el-button plain @click="router.push('/dialcenter/multtask')">前往多任务呼叫</el-button>
          </div>
        </el-empty>
      </section>
    </div>

    <!-- 发起实时外呼弹窗 -->
    <el-dialog v-model="quickDialOpen" title="发起实时外呼" width="min(460px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="外呼线路" required>
          <el-select v-model="quickForm.lineId" style="width: 100%" @change="onQuickLineChange">
            <el-option :value="NO_LINE_ID" :label="`不绑定线路（${dialModeLabel('sim')}）`" />
            <el-option
              v-for="l in quickDialLines"
              :key="l.id"
              :value="l.id"
              :label="`${l.name}（${dialModeLabel(l.dialMode)}）`"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="目标号码（自动校验通话黑名单）" required>
          <el-input
            v-model="quickForm.phone"
            :placeholder="quickDialIsReal ? '请输入真实被叫号码' : '如 13800138666'"
          />
        </el-form-item>
        <el-form-item label="客户姓名">
          <el-input v-model="quickForm.customerName" placeholder="如 周先生" />
        </el-form-item>
        <el-form-item v-if="!quickDialIsReal" label="自动模拟客户连续应答">
          <el-switch v-model="quickForm.autoCustomer" active-text="接通后自动多轮对话" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="quickDialOpen = false">取消</el-button>
        <el-button type="primary" :loading="quickDialing" @click="submitQuickDial">立即呼叫</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { connectLiveCallsWs, dialApi, type LiveCallsOverview, type LiveCallView } from '@/api/dial'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const router = useRouter()
const aiStore = useAiCallStore()
const appStore = useAppStore()

const wsConnected = ref(false)
const quickDialOpen = ref(false)
const quickDialing = ref(false)
const advancing = ref(false)
const sendingAgent = ref(false)
const controlling = ref(false)

const ov = ref<LiveCallsOverview>({
  waitCount: 0,
  callingCount: 0,
  talkingCount: 0,
  connectRate: 0,
  aiNum: 2,
  taskNum: 0,
  sipOnline: true,
  sipExt: '8001',
  wsClients: 0,
  lines: []
})
const calls = ref<LiveCallView[]>([])
const roundFilter = ref(0)
const search = ref('')
const viewMode = ref<'wechat' | 'lanes'>('wechat')
const activeUuid = ref('')
const mobileInChat = ref(false)
const agentReply = ref('')
const simCustomerText = ref('')
const remarkDraft = ref('')
const msgScrollRef = ref<HTMLElement | null>(null)

// Sentinel for「不绑定线路」in the quick-dial dialog; the backend treats any id <= 0 the same way
const NO_LINE_ID = 0
const quickForm = reactive({
  lineId: NO_LINE_ID,
  phone: '13800138666',
  customerName: '王先生',
  companyName: '',
  autoCustomer: false
})
// The generated demo number currently sitting in the form, so switching to a real line can drop it
let quickDemoPhone = ''

let disconnectWs: (() => void) | null = null
let tickTimer: ReturnType<typeof setInterval> | null = null
let snapshotDebounceTimer: ReturnType<typeof setTimeout> | null = null
let snapshotSeq = 0

const talkingCount = computed(() => calls.value.filter(c => c.intention === 2).length)
// An older control plane does not send overview.lines; fall back to the unbound simulated call there
const quickDialLines = computed(() => ov.value.lines || [])
const quickDialLine = computed(() => quickDialLines.value.find(l => l.id === quickForm.lineId) || null)
const quickDialIsReal = computed(() => !!quickDialLine.value && quickDialLine.value.dialMode !== 'sim')

const filteredCalls = computed(() => {
  const kw = search.value.trim().toLowerCase()
  return calls.value.filter(c => {
    if (roundFilter.value > 0 && c.talkCount < roundFilter.value) return false
    if (kw) {
      const hay = `${c.username || ''} ${c.phone || ''} ${c.companyName || ''} ${c.taskName || ''} ${c.externalCallId || ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

const groupedCalls = computed(() => {
  const map: Record<string, LiveCallView[]> = {}
  filteredCalls.value.forEach(c => {
    const key = c.taskName || '实时外呼'
    if (!map[key]) map[key] = []
    map[key].push(c)
  })
  return map
})

const activeCall = computed(() => filteredCalls.value.find(c => c.uuid === activeUuid.value) || filteredCalls.value[0] || null)
const activeTalkingLanes = computed(() => filteredCalls.value.filter(x => x.intention === 2).slice(0, 4))

// Sync remarkDraft ONLY when switching active conversation UUID, never clobbering mid-typing on WS updates
watch(
  () => activeCall.value?.uuid,
  (uuid, prevUuid) => {
    if (!uuid) {
      mobileInChat.value = false
      remarkDraft.value = ''
    } else if (uuid !== prevUuid) {
      remarkDraft.value = activeCall.value?.remark || ''
    }
  },
  { immediate: true }
)

async function copyCallId(id?: string) {
  if (!id) return
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(id)
    } else {
      const ta = document.createElement('textarea')
      ta.value = id
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      const ok = document.execCommand('copy')
      document.body.removeChild(ta)
      if (!ok) throw new Error('copy failed')
    }
    ElMessage.success(`已复制 CallID：${id}`)
  } catch {
    ElMessage.warning('复制失败，请手动选中复制')
  }
}

function upsertCall(updated: LiveCallView) {
  const idx = calls.value.findIndex(c => c.uuid === updated.uuid)
  if (idx >= 0) {
    calls.value[idx] = updated
  } else {
    calls.value.unshift(updated)
    if (!activeUuid.value) activeUuid.value = updated.uuid
  }
  aiStore.callingOverview.callingCount = calls.value.filter(c => c.intention !== 9).length
  if (activeCall.value?.uuid === updated.uuid) {
    scrollBottom()
  }
}

function scheduleSnapshot() {
  if (snapshotDebounceTimer) clearTimeout(snapshotDebounceTimer)
  snapshotDebounceTimer = setTimeout(() => {
    void loadSnapshot(true)
  }, 350)
}

async function loadSnapshot(merge = false) {
  const mySeq = ++snapshotSeq
  try {
    const snap = await dialApi.getLiveCalls()
    if (mySeq !== snapshotSeq) return
    ov.value = snap.overview
    const incoming = snap.calls || []
    if (merge && calls.value.length > 0) {
      const existingByUuid = new Map(calls.value.map(c => [c.uuid, c]))
      calls.value = incoming.map(sc => {
        const cur = existingByUuid.get(sc.uuid)
        if (!cur) return sc
        // Keep whichever has progressed further to avoid stale snapshot overwriting a newer WS turn/hangup
        if (cur.intention === 9 && sc.intention !== 9) return cur
        if (cur.intention === sc.intention && cur.chatList.length > sc.chatList.length) return cur
        return sc
      })
    } else {
      calls.value = incoming
    }
    aiStore.callingOverview.callingCount = calls.value.filter(c => c.intention !== 9).length
    if (!activeUuid.value && calls.value.length) {
      activeUuid.value = calls.value[0].uuid
    }
  } catch (e: unknown) {
    if (!merge) ElMessage.error(e instanceof Error ? e.message : '加载实时通话状态失败')
  }
}

function randomDemoPhone(): string {
  return '13800138' + String(Math.floor(100 + Math.random() * 899))
}

function isSimCall(c: LiveCallView): boolean {
  return !c.dialMode || c.dialMode === 'sim'
}

function dialModeLabel(mode?: string): string {
  if (mode === 'chitu_ws') return '赤兔实线'
  if (mode === 'sip_rtp') return 'SIP 实线'
  return '模拟联调'
}

function dialModeTagType(mode?: string): 'info' | 'warning' | 'success' {
  if (mode === 'chitu_ws') return 'warning'
  if (mode === 'sip_rtp') return 'success'
  return 'info'
}

function openQuickDial() {
  // Prefer a real line when the tenant has one; otherwise fall back to the unbound simulated call
  const defaultLine = quickDialLines.value.find(l => l.dialMode !== 'sim')
  quickForm.lineId = defaultLine?.id ?? NO_LINE_ID
  quickForm.customerName = '王先生'
  quickForm.companyName = ''
  quickForm.autoCustomer = false
  quickDemoPhone = randomDemoPhone()
  // A real line reaches the PSTN, so never seed a made-up number behind the user's back
  quickForm.phone = defaultLine ? '' : quickDemoPhone
  quickDialOpen.value = true
}

function onQuickLineChange() {
  quickForm.autoCustomer = false
  if (quickDialIsReal.value) {
    // Only drop the number while it is still the generated demo value; keep whatever the user typed
    if (quickForm.phone === quickDemoPhone) quickForm.phone = ''
  } else if (!quickForm.phone.trim()) {
    quickForm.phone = quickDemoPhone
  }
}

async function submitQuickDial() {
  const phone = quickForm.phone.trim()
  if (!phone) {
    ElMessage.warning('请输入目标号码')
    return
  }
  const isReal = quickDialIsReal.value
  const lineName = quickDialLine.value?.name ?? ''
  quickDialing.value = true
  try {
    const created = await dialApi.quickDial({
      phone,
      customerName: quickForm.customerName,
      companyName: quickForm.companyName || '即时外呼',
      lineId: quickForm.lineId || null,
      autoCustomer: quickForm.autoCustomer
    })
    upsertCall(created)
    activeUuid.value = created.uuid
    if (appStore.isMobile) mobileInChat.value = true
    quickDialOpen.value = false
    ElMessage.success(
      isReal
        ? `已通过「${lineName}」发起实线呼叫 ${created.phone}，等待客户接听...`
        : `已发起模拟呼叫 ${created.phone}，等待接通...`
    )
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '发起外呼失败')
  } finally {
    quickDialing.value = false
  }
}

function formatSec(sec: number): string {
  const m = String(Math.floor(sec / 60)).padStart(2, '0')
  const s = String(sec % 60).padStart(2, '0')
  return `${m}:${s}`
}

function getLastText(c: LiveCallView): string {
  for (let i = c.chatList.length - 1; i >= 0; i--) {
    const m = c.chatList[i]
    if (m && m.type !== 'divider') return m.text
  }
  // No bubble was ever exchanged: an ended call was never answered, it is not still ringing
  return c.intention === 9 ? '未接通，通话已结束' : '正在振铃等待接通...'
}

function sessionTag(c: LiveCallView): { label: string; type: 'danger' | 'primary' | 'success' | 'warning' } {
  if (c.intention === 9) return { label: '已挂机', type: 'danger' }
  if (c.handover) return { label: '人工接管', type: 'primary' }
  if (c.monitoring) return { label: '监听中', type: 'success' }
  if (c.intention === 2) return { label: `已接通 · ${c.talkCount}轮`, type: 'success' }
  return { label: '拨号中', type: 'warning' }
}

function scrollBottom() {
  nextTick(() => {
    if (msgScrollRef.value) msgScrollRef.value.scrollTop = msgScrollRef.value.scrollHeight
  })
}

function pickCall(uuid: string) {
  activeUuid.value = uuid
  if (appStore.isMobile) mobileInChat.value = true
  scrollBottom()
}

async function enterWechatAndAction(c: LiveCallView, action: 'monitor' | 'handover') {
  activeUuid.value = c.uuid
  viewMode.value = 'wechat'
  if (action === 'monitor') await toggleMonitor(c)
  else await setHandover(c, true)
}

async function toggleMonitor(c: LiveCallView) {
  if (controlling.value) return
  controlling.value = true
  try {
    const res = await dialApi.setMonitor(c.uuid, !c.monitoring)
    upsertCall(res)
    ElMessage.success(res.monitoring ? `已开启对 ${c.phone} 的静默监听` : '已关闭监听')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '监听控制失败')
  } finally {
    controlling.value = false
  }
}

async function setHandover(c: LiveCallView, enabled: boolean) {
  if (controlling.value) return
  controlling.value = true
  try {
    const res = await dialApi.setHandover(c.uuid, enabled)
    upsertCall(res)
    ElMessage.success(enabled ? '已人工接管通话，AI 已静音' : '已交还 AI 继续通话')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '接管切换失败')
  } finally {
    controlling.value = false
  }
}

async function sendAgentReply() {
  if (!activeCall.value || !agentReply.value.trim() || sendingAgent.value) return
  const text = agentReply.value.trim()
  sendingAgent.value = true
  try {
    const res = await dialApi.agentSay(activeCall.value.uuid, text)
    agentReply.value = ''
    upsertCall(res)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '发送人工回复失败')
  } finally {
    sendingAgent.value = false
  }
}

async function advanceTurn(customText = '') {
  if (!activeCall.value || advancing.value) return
  advancing.value = true
  try {
    const res = await dialApi.customerSay(activeCall.value.uuid, customText)
    simCustomerText.value = ''
    upsertCall(res)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '推进对话失败')
  } finally {
    advancing.value = false
  }
}

async function markValid(c: LiveCallView) {
  try {
    const res = await dialApi.markValid(c.uuid, !c.markedValid)
    upsertCall(res)
    ElMessage.success(res.markedValid ? '已标记为有效客户' : '已取消有效标记')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '标记失败')
  }
}

async function saveRemark() {
  if (!activeCall.value) return
  try {
    const res = await dialApi.saveRemark(activeCall.value.uuid, remarkDraft.value)
    upsertCall(res)
    ElMessage.success('客户描述备注已保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存备注失败')
  }
}

async function hangupCall(c: LiveCallView) {
  try {
    const res = await dialApi.hangup(c.uuid)
    upsertCall(res)
    ElMessage.warning(`已挂断与 ${c.phone} 的通话`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '挂断失败')
  }
}

onMounted(() => {
  void loadSnapshot(false)
  disconnectWs = connectLiveCallsWs(
    evt => {
      if (evt.call) upsertCall(evt.call)
      if (evt.type === 'call.started' || evt.type === 'call.answered' || evt.type === 'call.ended') {
        scheduleSnapshot()
      }
    },
    (connected, isReconnect) => {
      wsConnected.value = connected
      if (connected && isReconnect) {
        scheduleSnapshot()
      }
    }
  )
  tickTimer = setInterval(() => {
    calls.value.forEach(c => {
      if (c.intention === 2) c.durationSec += 1
    })
  }, 1000)
})

onUnmounted(() => {
  disconnectWs?.()
  if (tickTimer) clearInterval(tickTimer)
  if (snapshotDebounceTimer) clearTimeout(snapshotDebounceTimer)
})
</script>

<style scoped>
.calling-shell {
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.calling-kpi-bar {
  background: var(--app-surface);
  border-bottom: 1px solid var(--app-border);
  padding: 10px 16px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-shrink: 0;
}
.kpi-metrics,
.kpi-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  font-size: 13px;
  color: var(--app-text-secondary);
}
.kpi-metrics strong {
  color: var(--app-text);
  margin-left: 3px;
}
.lanes-grid {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
  align-content: start;
}
.lane-card {
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 270px;
}
.lane-head,
.lane-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.lane-title {
  min-width: 0;
  display: flex;
  flex-direction: column;
  font-size: 13px;
}
.lane-sub {
  font-size: 11px;
  color: var(--app-text-muted);
}
.lane-chat {
  flex: 1;
  background: var(--app-surface-subtle);
  border-radius: 8px;
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  overflow-y: auto;
}
.lane-msg {
  max-width: 86%;
  padding: 6px 9px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.45;
}
.lane-msg.cust {
  align-self: flex-start;
  background: var(--app-surface);
  border: 1px solid var(--app-border);
}
.lane-msg.ai {
  align-self: flex-end;
  background: var(--app-wx-ai-bg);
  border: 1px solid var(--app-wx-ai-border);
  color: var(--app-wx-ai-text);
}
.lanes-empty {
  grid-column: 1 / -1;
}
.wx-layout {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: 310px minmax(0, 1fr);
  overflow: hidden;
}
.wx-sidebar {
  background: var(--app-surface);
  border-right: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  min-height: 0;
}
.wx-search {
  padding: 10px 12px;
  border-bottom: 1px solid var(--app-border);
}
.wx-list {
  flex: 1;
  overflow-y: auto;
  padding: 8px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.wx-group-head {
  font-size: 11px;
  font-weight: 600;
  color: var(--app-text-muted);
  padding: 6px 8px 2px;
}
.wx-item {
  display: flex;
  gap: 10px;
  padding: 9px 10px;
  border-radius: 8px;
  cursor: pointer;
  border: 1px solid transparent;
  transition: all 0.15s;
}
.wx-item:hover {
  background: var(--app-surface-hover);
}
.wx-item.active {
  background: var(--app-primary-soft);
  border-color: rgba(22, 119, 255, 0.25);
}
.wx-item-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.wx-item-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}
.phone-sub {
  font-weight: 400;
  font-size: 12px;
  color: var(--app-text-muted);
}
.time-sub {
  font-size: 11px;
  color: var(--app-text-muted);
}
.wx-item-meta {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex: none;
  white-space: nowrap;
}
.round-sub {
  padding: 0 7px;
  border-radius: 999px;
  font-size: 12px;
  line-height: 18px;
  color: var(--app-text-secondary);
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
}
.wx-preview {
  font-size: 12px;
  color: var(--app-text-secondary);
}
.wx-tags {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.wx-chat-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--app-bg);
}
.wx-empty-pane {
  align-items: center;
  justify-content: center;
}
.wx-chat-head {
  background: var(--app-surface);
  border-bottom: 1px solid var(--app-border);
  padding: 10px 16px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.wx-head-left,
.wx-head-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.wx-head-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 14px;
}
.wx-head-sub {
  font-size: 12px;
  color: var(--app-text-muted);
  margin-top: 2px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.callid-chip {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  color: var(--app-text-secondary);
  cursor: pointer;
  max-width: 100%;
  overflow-wrap: anywhere;
}
.callid-chip:hover {
  border-color: var(--app-primary);
  color: var(--app-primary);
}
.status-strip {
  padding: 8px 16px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
  font-weight: 500;
  flex-wrap: wrap;
}
.status-strip.handover {
  background: rgba(22, 119, 255, 0.12);
  color: var(--app-primary);
  border-bottom: 1px solid rgba(22, 119, 255, 0.25);
}
.status-strip.monitoring {
  background: var(--app-success-soft);
  color: var(--app-success);
  border-bottom: 1px solid rgba(16, 185, 129, 0.25);
}
.wx-msg-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.wx-divider {
  text-align: center;
}
.wx-divider span {
  display: inline-block;
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 11px;
  background: var(--app-surface);
  border: 1px solid var(--app-border);
  color: var(--app-text-muted);
}
.wx-row {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  max-width: 82%;
}
.wx-row.left {
  align-self: flex-start;
}
.wx-row.right {
  align-self: flex-end;
  flex-direction: row-reverse;
}
.wx-avatar {
  width: 34px;
  height: 34px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 700;
  flex-shrink: 0;
}
.wx-avatar.cust {
  background: #e2e8f0;
  color: #334155;
}
.wx-avatar.ai {
  background: #10b981;
  color: #fff;
}
.wx-avatar.agent {
  background: #2563eb;
  color: #fff;
}
.wx-col {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.wx-row.right .wx-col {
  align-items: flex-end;
}
.wx-sender {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--app-text-muted);
}
.wx-bubble {
  padding: 10px 13px;
  border-radius: 10px;
  font-size: 13px;
  line-height: 1.55;
  background: var(--app-surface);
  border: 1px solid var(--app-border);
  color: var(--app-text);
  word-break: break-word;
}
.wx-bubble.ai-bubble {
  background: var(--app-wx-ai-bg);
  border-color: var(--app-wx-ai-border);
  color: var(--app-wx-ai-text);
}
.wx-bubble.agent-bubble {
  background: var(--app-primary);
  border-color: transparent;
  color: #fff;
}
.wx-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--app-text-muted);
}
.wx-bottom {
  background: var(--app-surface);
  border-top: 1px solid var(--app-border);
  padding: 10px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  flex-shrink: 0;
}
.wx-input-row {
  display: flex;
  gap: 8px;
}
.wx-action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.wx-action-btns {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.dir-hint {
  font-size: 12px;
  color: var(--app-text-muted);
}
@media (max-width: 768px) {
  .wx-layout {
    grid-template-columns: 1fr;
  }
  .wx-layout:not(.mobile-in-chat) .wx-chat-pane {
    display: none;
  }
  .wx-layout.mobile-in-chat .wx-sidebar {
    display: none;
  }
  .wx-row {
    max-width: 92%;
  }
  .mob-touch {
    min-height: 40px;
  }
  .wx-action-btns :deep(.el-button + .el-button) {
    margin-left: 0;
  }
}
</style>
