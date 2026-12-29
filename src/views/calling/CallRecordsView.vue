<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">{{ isCrm ? '客户通话记录' : '呼出记录' }}</h1>
        <InfoTip text="实时查询入库通话明细，点击「回放」可查看完整对话轮次及 7 重防乱跳守卫决策轨迹，并支持一键标记有效、建跟进提醒或导出 CSV。" />
      </div>
      <div class="header-ops">
        <el-button class="mob-touch" @click="loadRecords">刷新</el-button>
        <el-button class="mob-touch" type="primary" plain @click="exportCsv">导出 CSV</el-button>
      </div>
    </div>

    <!-- 汇总 KPI -->
    <div class="kpi-grid">
      <div class="app-card kpi-mini">
        <span class="kpi-lbl">筛选通话数</span>
        <strong class="kpi-val tabular">{{ summary.total }}</strong>
      </div>
      <div class="app-card kpi-mini">
        <span class="kpi-lbl">接通量 / 接通率</span>
        <strong class="kpi-val tabular">{{ summary.connected }} <small>({{ summary.connectRate }}%)</small></strong>
      </div>
      <div class="app-card kpi-mini">
        <span class="kpi-lbl">A/B 类高意向</span>
        <strong class="kpi-val tabular" style="color: var(--app-success)">{{ summary.intentAB }}</strong>
      </div>
      <div class="app-card kpi-mini">
        <span class="kpi-lbl">有效客户 / 平均时长</span>
        <strong class="kpi-val tabular">{{ summary.validCount }} <small>· {{ formatDur(summary.avgDurationSec) }}</small></strong>
      </div>
    </div>

    <!-- 筛选与明细 -->
    <div class="app-card list-card" v-loading="loading">
      <div class="filter-bar">
        <el-input v-model="filters.q" placeholder="搜索号码、姓名、UUID、CallID 或备注..." clearable style="max-width: 260px" @keyup.enter="onFilterChange" />
        <el-select v-model="filters.grade" clearable placeholder="全部意向" style="width: 145px" @change="onFilterChange">
          <el-option value="A" label="A类(较强)" />
          <el-option value="B" label="B类(一般)" />
          <el-option value="C" label="C类(很少)" />
          <el-option value="D" label="D类(需筛选)" />
          <el-option value="E" label="E类(需再次跟进)" />
        </el-select>
        <el-select v-model="filters.direction" clearable placeholder="全部方向" style="width: 120px" @change="onFilterChange">
          <el-option value="outbound" label="AI 呼出" />
          <el-option value="inbound" label="呼入接待" />
        </el-select>
        <el-checkbox v-model="filters.markedValid" @change="onFilterChange">仅有效客户</el-checkbox>

        <el-date-picker
          v-if="!appStore.isMobile"
          v-model="filters.timeRange"
          class="time-range-pick"
          type="datetimerange"
          value-format="YYYY-MM-DD HH:mm:ss"
          :default-time="defaultTimeRange"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          :shortcuts="timeShortcuts"
          clearable
          @change="onFilterChange"
        />
        <template v-else>
          <div class="time-chips">
            <button
              v-for="p in mobilePresets"
              :key="p.key"
              type="button"
              class="time-chip"
              :class="{ 'is-active': preset === p.key }"
              @click="applyPreset(p.key)"
            >
              {{ p.label }}
            </button>
          </div>
          <el-date-picker
            v-model="filters.startTime"
            class="time-single-pick"
            type="datetime"
            value-format="YYYY-MM-DD HH:mm:ss"
            placeholder="开始时间"
            clearable
            @change="onManualTimeChange"
          />
          <el-date-picker
            v-model="filters.endTime"
            class="time-single-pick"
            type="datetime"
            value-format="YYYY-MM-DD HH:mm:ss"
            placeholder="结束时间"
            clearable
            @change="onManualTimeChange"
          />
        </template>

        <el-button class="mob-touch" @click="onFilterChange">查询</el-button>
        <el-button class="mob-touch" @click="resetFilters">重置</el-button>
      </div>

      <el-table v-if="!appStore.isMobile" :data="records" stripe style="width: 100%" empty-text="暂无通话记录，可在「正在呼叫」发起外呼后回看">
        <el-table-column label="号码 / 客户" min-width="185">
          <template #default="{ row }">
            <div class="tabular" style="font-weight: 600">{{ row.phone }}</div>
            <div class="sub-line">{{ row.customerName || '未知客户' }} · {{ row.direction === 'inbound' ? '呼入' : '呼出' }}</div>
            <div
              v-if="row.externalCallId"
              class="callid-line tabular"
              :title="`点击复制外部 CallID：${row.externalCallId}`"
              @click.stop="copyCallId(row.externalCallId)"
            >
              CallID: {{ row.externalCallId }}
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="scriptName" label="话术 / 任务" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <div>{{ row.scriptName }}</div>
            <div class="sub-line">{{ row.taskName }}</div>
          </template>
        </el-table-column>
        <el-table-column label="时长 / 轮次" width="115" class-name="tabular">
          <template #default="{ row }">{{ formatDur(row.durationSec) }} · {{ row.rounds }}轮</template>
        </el-table-column>
        <el-table-column label="意向等级" width="120">
          <template #default="{ row }">
            <el-tag :type="gradeType(row.grade)" size="small">{{ row.grade }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态 / 结束原因" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">
            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <el-tag :type="row.statusLabel === '已接通' ? 'success' : row.statusLabel === '未接通' ? 'info' : 'warning'" size="small">
                {{ row.statusLabel }}
              </el-tag>
              <el-tag v-if="row.markedValid" type="success" effect="plain" size="small">有效</el-tag>
            </div>
            <div v-if="row.outcome" class="sub-line">{{ row.outcome }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" label="呼叫时间" width="150" class-name="tabular" />
        <el-table-column label="操作" width="100" align="center" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" plain @click="openDetail(row.callUuid)">回放</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in records" :key="row.callUuid" class="mobile-item">
          <div class="m-top">
            <strong class="tabular">{{ row.phone }} · {{ row.customerName || '未知' }}</strong>
            <el-tag :type="gradeType(row.grade)" size="small">{{ row.grade }}</el-tag>
          </div>
          <div class="m-sub">{{ row.scriptName }} · {{ formatDur(row.durationSec) }} · {{ row.rounds }}轮</div>
          <div
            v-if="row.externalCallId"
            class="m-sub callid-line tabular"
            @click.stop="copyCallId(row.externalCallId)"
          >
            CallID: {{ row.externalCallId }}
          </div>
          <div class="m-sub" v-if="row.outcome">原因：{{ row.outcome }}</div>
          <div class="m-foot">
            <span class="tabular m-sub">{{ row.createdAt }}</span>
            <el-button class="mob-touch" size="small" type="primary" plain @click="openDetail(row.callUuid)">回放轨迹</el-button>
          </div>
        </div>
        <el-empty v-if="!records.length" description="暂无通话记录" />
      </div>

      <div v-if="pagination.total > 0" class="pager-bar">
        <el-pagination
          v-model:current-page="pagination.page"
          v-model:page-size="pagination.pageSize"
          :total="pagination.total"
          :page-sizes="[20, 50, 100, 200]"
          :small="appStore.isMobile"
          :layout="appStore.isMobile ? 'prev, pager, next' : 'total, sizes, prev, pager, next'"
          @change="loadRecords"
        />
      </div>
    </div>

    <!-- 通话详情与 7 重防乱跳决策轨迹回放抽屉 -->
    <el-drawer
      v-model="drawerOpen"
      :title="detailRecord ? `通话回放 · ${detailRecord.phone}` : '通话回放'"
      :size="appStore.isMobile ? '100%' : '560px'"
      destroy-on-close
    >
      <div v-if="detailRecord" class="detail-body" v-loading="detailLoading">
        <div class="audio-strip">
          <div class="detail-meta">
            <strong>{{ detailRecord.customerName || '客户' }} · <span class="tabular">{{ detailRecord.phone }}</span></strong>
            <span class="sub-line">{{ detailRecord.scriptName }} · 时长 {{ formatDur(detailRecord.durationSec) }} · {{ detailRecord.rounds }} 轮</span>
            <span
              v-if="detailRecord.externalCallId"
              class="callid-line tabular"
              title="点击复制外部 CallID"
              @click="copyCallId(detailRecord.externalCallId)"
            >
              CallID: {{ detailRecord.externalCallId }}
            </span>
            <span v-if="detailRecord.outcome" class="sub-line">结束原因：{{ detailRecord.outcome }}</span>
          </div>
          <div class="detail-ops">
            <el-tag :type="gradeType(detailRecord.grade)">{{ detailRecord.grade }}</el-tag>
            <el-button
              class="mob-touch"
              size="small"
              :type="detailRecord.markedValid ? 'success' : 'default'"
              :plain="!detailRecord.markedValid"
              @click="toggleValid"
            >
              {{ detailRecord.markedValid ? '✓ 有效客户' : '标为有效' }}
            </el-button>
            <el-button class="mob-touch" size="small" type="primary" plain @click="addReminderFromCall">建提醒</el-button>
          </div>
        </div>

        <div v-if="detailRecord.hasAudio && detailAudioUrl" class="wav-player-box">
          <div class="wav-head">
            <span>双轨全程通话录音（左声道客户 · 右声道 AI/坐席）</span>
            <a :href="detailAudioUrl" :download="`${detailRecord.callUuid}.wav`" class="wav-dl">下载 WAV</a>
          </div>
          <audio :key="detailAudioUrl" ref="fullAudioRef" :src="detailAudioUrl" controls preload="metadata" class="wav-audio" @play="stopTurnAudio" />
        </div>

        <div v-if="detailRecord.remark" class="remark-box">坐席备注：{{ detailRecord.remark }}</div>

        <div v-if="traceSummary.tracedTurns > 0" class="trace-overview-box">
          <div class="trace-overview-head">
            <span class="trace-overview-title">决策轨迹总览</span>
            <el-radio-group v-model="traceFilter" size="small">
              <el-radio-button value="all">全部 ({{ detailTurns.length }})</el-radio-button>
              <el-radio-button value="alert">异常/守卫</el-radio-button>
              <el-radio-button value="kb_llm">知识库/兜底</el-radio-button>
            </el-radio-group>
          </div>
          <div class="trace-stat-chips tabular">
            <el-tag size="small" type="info" effect="plain">追踪 {{ traceSummary.tracedTurns }} 轮</el-tag>
            <el-tag v-if="traceSummary.droppedCount" size="small" type="danger" effect="light">拦截 {{ traceSummary.droppedCount }}</el-tag>
            <el-tag v-if="traceSummary.guardCount" size="small" type="warning" effect="light">守卫 {{ traceSummary.guardCount }}</el-tag>
            <el-tag v-if="traceSummary.kbCount" size="small" type="success" effect="light">知识库 {{ traceSummary.kbCount }}</el-tag>
            <el-tag v-if="traceSummary.bgeCount" size="small" type="primary" effect="light">BGE {{ traceSummary.bgeCount }}</el-tag>
            <el-tag v-if="traceSummary.llmCount" size="small" type="warning" effect="plain">大模型 {{ traceSummary.llmCount }}</el-tag>
            <el-tag v-if="traceSummary.shieldCount" size="small" type="danger" effect="plain">天盾 {{ traceSummary.shieldCount }}</el-tag>
          </div>
          <div v-if="traceSummary.transitions.length" class="trace-timeline">
            <div
              v-for="item in traceSummary.transitions"
              :key="item.turnId"
              class="timeline-step"
              :class="`tone-${item.tone}`"
              :title="`Epoch #${item.epochNo} · ${item.matchedBy || 'DROP'}${item.matchedRule ? ' · ' + item.matchedRule : ''}`"
            >
              <span class="tl-epoch tabular">#{{ item.epochNo }}</span>
              <span class="tl-node">{{ item.toNodeName || item.fromNodeName || '拦截' }}</span>
              <span class="tl-badge">{{ item.label }}</span>
            </div>
          </div>
        </div>

        <div class="transcript-list">
          <div
            v-for="t in filteredDetailTurns"
            :key="t.id"
            class="turn-wrap"
            :class="[t.role === 'customer' ? 'left' : 'right', { 'is-playing': playingTurnId === t.id }]"
          >
            <div class="turn-head">
              <span>{{ roleLabel(t.role) }}{{ t.nodeName ? ` · ${t.nodeName}` : '' }}</span>
              <span class="tabular">Epoch #{{ t.epochNo }}</span>
            </div>
            <div class="t-bubble" :class="t.role">
              {{ t.text }}
            </div>
            <div
              v-if="t.hasTurnAudio && detailRecord"
              class="turn-audio-bar"
              :class="{ 'is-playing': playingTurnId === t.id }"
            >
              <button
                type="button"
                class="turn-audio-btn"
                :class="{ 'is-on': playingTurnId === t.id }"
                :disabled="loadingTurnId === t.id"
                :aria-busy="loadingTurnId === t.id"
                :aria-label="loadingTurnId === t.id ? '音频加载中' : playingTurnId === t.id ? '暂停原声' : '播放原声'"
                @click="toggleTurnAudio(t)"
              >
                {{ loadingTurnId === t.id ? '加载中' : playingTurnId === t.id ? '暂停' : '播放原声' }}
              </button>
              <span class="turn-audio-meta">
                {{ turnChannelLabel(t.role) }}<template v-if="turnAudioDur(t)"> · <span class="tabular">{{ turnAudioDur(t) }}</span></template>
              </span>
              <a class="turn-audio-dl" :href="callRecordApi.turnAudioUrl(detailRecord.callUuid, t.id)" :download="`turn-${t.turnSeq}.wav`">下载</a>
            </div>
            <div v-if="hasDecisionTrace(t.decisionTrace)" class="trace-card" :class="{ 'is-dropped': t.decisionTrace.dropped }">
              <div class="trace-card-row">
                <el-tag
                  v-if="t.decisionTrace.matchedBy"
                  size="small"
                  :type="matchedByMeta(String(t.decisionTrace.matchedBy)).tone"
                  effect="light"
                  :title="String(t.decisionTrace.matchedBy)"
                >
                  {{ matchedByMeta(String(t.decisionTrace.matchedBy)).label }}
                </el-tag>
                <el-tag
                  v-if="t.decisionTrace.dropReason"
                  size="small"
                  type="danger"
                  effect="dark"
                  :title="String(t.decisionTrace.dropReason)"
                >
                  拦截：{{ dropReasonLabel(String(t.decisionTrace.dropReason)) }}
                </el-tag>
                <span v-if="t.decisionTrace.matchedRule" class="trace-rule">{{ t.decisionTrace.matchedRule }}</span>
                <span v-if="t.decisionTrace.fromNodeName || t.decisionTrace.toNodeName" class="trace-path">
                  {{ t.decisionTrace.fromNodeName || '起点' }} → <strong>{{ t.decisionTrace.toNodeName || '原地' }}</strong>
                </span>
                <span
                  v-if="t.decisionTrace.mainResumeNodeId != null && t.decisionTrace.mainResumeNodeId !== t.decisionTrace.toNodeId"
                  class="trace-anchor tabular"
                >
                  主流程锚点 #{{ t.decisionTrace.mainResumeNodeId }}
                </span>
                <el-button link type="info" size="small" class="trace-raw-btn" @click="toggleRawTrace(t.id)">
                  {{ expandedTraceIds.has(t.id) ? '收起 JSON' : 'JSON' }}
                </el-button>
              </div>
              <div v-if="getGuardList(t.decisionTrace).length" class="trace-guards">
                <el-tag
                  v-for="g in getGuardList(t.decisionTrace)"
                  :key="g"
                  size="small"
                  type="warning"
                  effect="plain"
                  :title="g"
                >
                  {{ guardLabel(g) }}
                </el-tag>
              </div>
              <pre v-if="expandedTraceIds.has(t.id)" class="trace-raw-json">{{ JSON.stringify(t.decisionTrace, null, 2) }}</pre>
            </div>
          </div>
          <el-empty
            v-if="!filteredDetailTurns.length && !detailLoading"
            :description="detailTurns.length ? '当前筛选条件下无匹配轮次' : '本次呼叫未接通或无对话轮次记录'"
          />
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { callRecordApi, crmApi, type CallRecordSummary, type CallRecordTurn } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import {
  dropReasonLabel,
  getGuardList,
  guardLabel,
  hasDecisionTrace,
  isAlertTrace,
  isKbOrFallbackTrace,
  matchedByMeta,
  summarizeDecisionTraces,
} from '@/utils/decisionTrace'

const route = useRoute()
const appStore = useAppStore()
const isCrm = computed(() => route.path.startsWith('/crm/'))

const loading = ref(false)
const detailLoading = ref(false)
const drawerOpen = ref(false)
const records = ref<CallRecordSummary[]>([])
const summary = reactive({
  total: 0,
  connected: 0,
  connectRate: 0,
  intentAB: 0,
  validCount: 0,
  avgDurationSec: 0
})

const filters = reactive({
  q: '',
  grade: '',
  direction: '',
  markedValid: false,
  /** PC 端双日历绑定值 */
  timeRange: null as [string, string] | null,
  /** 移动端两个独立选择器的绑定值 */
  startTime: '',
  endTime: ''
})

/** 列表与导出共用的时间跨度 */
const startTime = computed(() => {
  if (appStore.isMobile) return filters.startTime || ''
  return filters.timeRange?.[0] || ''
})
const endTime = computed(() => {
  if (appStore.isMobile) return filters.endTime || ''
  return filters.timeRange?.[1] || ''
})

const defaultTimeRange = [new Date(2000, 0, 1, 0, 0, 0), new Date(2000, 0, 1, 23, 59, 59)]

function pad2(n: number): string {
  return String(n).padStart(2, '0')
}

function fmtTime(d: Date): string {
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`
}

function dayStart(offsetDays: number): Date {
  const d = new Date()
  d.setHours(0, 0, 0, 0)
  d.setDate(d.getDate() + offsetDays)
  return d
}

function dayEnd(offsetDays: number): Date {
  const d = dayStart(offsetDays)
  d.setHours(23, 59, 59, 0)
  return d
}

/** 返回 [开始, 结束]；今天与近 N 天的结束取当前时刻，避免把未来算进范围 */
function rangeForPreset(key: string): [string, string] | null {
  switch (key) {
    case 'today':
      return [fmtTime(dayStart(0)), fmtTime(new Date())]
    case 'yesterday':
      return [fmtTime(dayStart(-1)), fmtTime(dayEnd(-1))]
    case '7d':
      return [fmtTime(dayStart(-6)), fmtTime(new Date())]
    case '30d':
      return [fmtTime(dayStart(-29)), fmtTime(new Date())]
    default:
      return null
  }
}

const timeShortcuts = [
  { text: '今天', value: () => [dayStart(0), new Date()] },
  { text: '昨天', value: () => [dayStart(-1), dayEnd(-1)] },
  { text: '近 7 天', value: () => [dayStart(-6), new Date()] },
  { text: '近 30 天', value: () => [dayStart(-29), new Date()] }
]

const preset = ref('all')
const mobilePresets = [
  { key: 'all', label: '全部' },
  { key: 'today', label: '今天' },
  { key: '7d', label: '近7天' },
  { key: '30d', label: '近30天' }
]

function applyPreset(key: string) {
  preset.value = key
  const range = key === 'all' ? null : rangeForPreset(key)
  filters.startTime = range?.[0] || ''
  filters.endTime = range?.[1] || ''
  onFilterChange()
}

function onManualTimeChange() {
  preset.value = 'all'
  onFilterChange()
}

function resetFilters() {
  filters.q = ''
  filters.grade = ''
  filters.direction = ''
  filters.markedValid = false
  filters.timeRange = null
  filters.startTime = ''
  filters.endTime = ''
  preset.value = 'all'
  onFilterChange()
}

const detailRecord = ref<CallRecordSummary | null>(null)
const detailTurns = ref<CallRecordTurn[]>([])
const detailAudioUrl = ref('')
const traceFilter = ref<'all' | 'alert' | 'kb_llm'>('all')
const expandedTraceIds = ref<Set<number>>(new Set())

const traceSummary = computed(() => summarizeDecisionTraces(detailTurns.value))

const filteredDetailTurns = computed(() => {
  if (traceFilter.value === 'all') return detailTurns.value
  return detailTurns.value.filter(t => {
    if (!hasDecisionTrace(t.decisionTrace)) return false
    return traceFilter.value === 'alert'
      ? isAlertTrace(t.decisionTrace)
      : isKbOrFallbackTrace(t.decisionTrace)
  })
})

// 单句原声：全局共用一个 <audio>，同一时刻只播放一条
const playingTurnId = ref<number | null>(null)
const loadingTurnId = ref<number | null>(null)
let turnAudioEl: HTMLAudioElement | null = null
/** 顶部全程录音：与单轮原声互斥播放 */
const fullAudioRef = ref<HTMLAudioElement | null>(null)
/** 详情请求序号：切换到另一条通话后，丢弃先前通话的迟到响应 */
let detailSeq = 0

function turnChannelLabel(role: CallRecordTurn['role']) {
  if (role === 'customer') return '客户声道'
  if (role === 'agent') return '坐席声道'
  return 'AI 声道'
}

function turnAudioDur(t: CallRecordTurn) {
  if (t.audioStartMs == null || t.audioEndMs == null || t.audioEndMs <= t.audioStartMs) return ''
  return `${((t.audioEndMs - t.audioStartMs) / 1000).toFixed(1)}s`
}

function warnTurnAudio() {
  ElMessage.warning('原声加载失败，请稍后重试')
}

// 暂停并释放当前轮次音频（关闭抽屉、切换到其他录音时调用）
function stopTurnAudio() {
  const el = turnAudioEl
  if (!el) return
  el.onended = null
  el.onerror = null
  el.pause()
  el.removeAttribute('src')
  el.load()
  turnAudioEl = null
  playingTurnId.value = null
  loadingTurnId.value = null
}

async function toggleTurnAudio(t: CallRecordTurn) {
  const callUuid = detailRecord.value?.callUuid
  if (!callUuid || !t.hasTurnAudio) return

  if (playingTurnId.value === t.id && turnAudioEl) {
    turnAudioEl.pause()
    playingTurnId.value = null
    return
  }

  // 全程录音与单轮原声互斥：同一时刻只出一路声音
  if (fullAudioRef.value && !fullAudioRef.value.paused) {
    fullAudioRef.value.pause()
  }

  // 同一条暂停后继续播：复用已加载的音频，其余情况释放上一条再切播
  if (!(turnAudioEl && turnAudioEl.dataset.turnId === String(t.id))) {
    stopTurnAudio()
    const el = new Audio()
    el.preload = 'auto'
    el.dataset.turnId = String(t.id)
    el.onended = () => {
      if (turnAudioEl === el) playingTurnId.value = null
    }
    el.onerror = () => {
      if (turnAudioEl !== el) return
      warnTurnAudio()
      stopTurnAudio()
    }
    el.src = callRecordApi.turnAudioUrl(callUuid, t.id)
    turnAudioEl = el
  }

  const el = turnAudioEl
  loadingTurnId.value = t.id
  try {
    await el.play()
  } catch (e) {
    // 被切播/暂停打断属正常情况，仅真实加载失败才提示
    if (turnAudioEl === el && !(e instanceof DOMException && e.name === 'AbortError') && !el.error) {
      warnTurnAudio()
    }
    if (turnAudioEl === el && el.error) stopTurnAudio()
    return
  } finally {
    if (turnAudioEl === el) loadingTurnId.value = null
  }
  if (turnAudioEl === el && !el.paused) playingTurnId.value = t.id
}

watch(drawerOpen, open => {
  if (!open) stopTurnAudio()
})
// 筛选后正在播放的轮次被隐藏：随之停止，避免声音与可见内容不一致
watch(traceFilter, () => {
  const id = playingTurnId.value
  if (id != null && !filteredDetailTurns.value.some(t => t.id === id)) stopTurnAudio()
})
onBeforeUnmount(stopTurnAudio)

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

function toggleRawTrace(turnId: number) {
  const next = new Set(expandedTraceIds.value)
  if (next.has(turnId)) next.delete(turnId)
  else next.add(turnId)
  expandedTraceIds.value = next
}

const pagination = reactive({
  page: 1,
  pageSize: 50,
  total: 0
})

let loadSeq = 0

function onFilterChange() {
  pagination.page = 1
  void loadRecords()
}

async function loadRecords() {
  const seq = ++loadSeq
  loading.value = true
  try {
    const res = await callRecordApi.list({
      q: filters.q,
      grade: filters.grade,
      direction: filters.direction,
      markedValid: filters.markedValid,
      startTime: startTime.value,
      endTime: endTime.value,
      page: pagination.page,
      pageSize: pagination.pageSize
    })
    if (seq !== loadSeq) return
    records.value = res.records || []
    Object.assign(summary, res.summary)
    pagination.total = res.total ?? res.summary?.total ?? records.value.length
  } catch (e: unknown) {
    if (seq === loadSeq) {
      ElMessage.error(e instanceof Error ? e.message : '加载通话记录失败')
    }
  } finally {
    if (seq === loadSeq) {
      loading.value = false
    }
  }
}

async function openDetail(callUuid: string) {
  stopTurnAudio()
  const seq = ++detailSeq
  detailRecord.value = null
  detailTurns.value = []
  detailAudioUrl.value = ''
  traceFilter.value = 'all'
  expandedTraceIds.value = new Set()
  drawerOpen.value = true
  detailLoading.value = true
  try {
    const res = await callRecordApi.detail(callUuid)
    if (seq !== detailSeq) return
    detailRecord.value = res.record
    detailTurns.value = res.turns || []
    detailAudioUrl.value = res.record?.hasAudio ? callRecordApi.audioUrl(callUuid) : ''
  } catch (e: unknown) {
    if (seq !== detailSeq) return
    ElMessage.error(e instanceof Error ? e.message : '加载通话回放失败')
  } finally {
    if (seq === detailSeq) {
      detailLoading.value = false
    }
  }
}

async function toggleValid() {
  if (!detailRecord.value) return
  try {
    const updated = await callRecordApi.markValid(detailRecord.value.callUuid, !detailRecord.value.markedValid)
    detailRecord.value = updated
    ElMessage.success(updated.markedValid ? '已标记为有效客户' : '已取消有效标记')
    await loadRecords()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '更新状态失败')
  }
}

async function addReminderFromCall() {
  if (!detailRecord.value) return
  try {
    await crmApi.createReminder({
      callUuid: detailRecord.value.callUuid,
      title: `回访 ${detailRecord.value.customerName || '客户'}（${detailRecord.value.phone}）· ${detailRecord.value.grade}`
    })
    ElMessage.success('已写入「工作提醒」待办列表')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '创建工作提醒失败')
  }
}

function exportCsv() {
  const url = callRecordApi.exportUrl({
    q: filters.q,
    grade: filters.grade,
    direction: filters.direction,
    markedValid: filters.markedValid,
    startTime: startTime.value,
    endTime: endTime.value
  })
  const a = document.createElement('a')
  a.href = url
  a.download = 'call-records.csv'
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
}

function formatDur(sec: number): string {
  const s = Math.max(0, Math.floor(sec || 0))
  const m = Math.floor(s / 60)
  const r = s % 60
  return m > 0 ? `${m}分${r}秒` : `${r}秒`
}

function roleLabel(role: string) {
  if (role === 'customer') return '客户'
  if (role === 'agent') return '人工坐席'
  return 'AI 语音助手'
}

function gradeType(g: string) {
  if (g.startsWith('A')) return 'success'
  if (g.startsWith('B')) return 'primary'
  if (g.startsWith('D') || g.startsWith('F')) return 'danger'
  return 'warning'
}

onMounted(loadRecords)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; }
.kpi-mini { padding: 12px 14px; display: flex; flex-direction: column; gap: 4px; }
.kpi-lbl { font-size: 12px; color: var(--app-text-muted); }
.kpi-val { font-size: 20px; font-weight: 700; }
.kpi-val small { font-size: 12px; font-weight: 500; color: var(--app-text-secondary); }
.list-card { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
.filter-bar { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.time-range-pick { width: 360px; max-width: 100%; }
.time-chips { display: flex; flex-wrap: wrap; gap: 8px; width: 100%; min-width: 0; }
.time-chip {
  min-height: 36px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  color: var(--app-text-secondary);
  font-size: 13px;
  cursor: pointer;
}
.time-chip.is-active {
  border-color: var(--app-primary);
  background: var(--app-primary-soft);
  color: var(--app-primary);
  font-weight: 600;
}
.sub-line { font-size: 12px; color: var(--app-text-muted); }
.detail-body { display: flex; flex-direction: column; gap: 12px; }
.audio-strip {
  padding: 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
  flex-wrap: wrap;
}
.detail-meta { display: flex; flex-direction: column; gap: 3px; font-size: 13px; }
.detail-ops { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.wav-player-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.wav-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.wav-dl {
  color: var(--app-primary);
  text-decoration: none;
  font-weight: 500;
}
.wav-audio {
  width: 100%;
  height: 36px;
}
.remark-box {
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--app-primary-soft);
  color: var(--app-text);
  font-size: 12px;
}
.transcript-list { display: flex; flex-direction: column; gap: 12px; }
.turn-wrap { display: flex; flex-direction: column; gap: 4px; max-width: 88%; min-width: 0; }
.turn-wrap.is-playing .t-bubble { box-shadow: 0 0 0 2px var(--app-primary); }
.turn-audio-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
  max-width: 100%;
  min-width: 0;
  padding: 3px 6px 3px 3px;
  border-radius: 999px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  font-size: 11px;
  color: var(--app-text-secondary);
  transition: border-color 0.15s, background-color 0.15s;
}
.turn-audio-bar.is-playing {
  border-color: var(--app-primary);
  background: var(--app-primary-soft);
}
.turn-audio-btn {
  flex: none;
  min-height: 24px;
  padding: 0 10px;
  border: none;
  border-radius: 999px;
  background: var(--app-surface);
  color: var(--app-primary);
  font-size: 11px;
  font-weight: 600;
  line-height: 1;
  cursor: pointer;
}
.turn-audio-btn.is-on { background: var(--app-primary); color: #fff; }
.turn-audio-meta { white-space: nowrap; }
.turn-audio-dl { flex: none; color: var(--app-primary); text-decoration: none; white-space: nowrap; }
.turn-audio-dl:hover { text-decoration: underline; }

@media (max-width: 767px) {
  .turn-audio-bar { border-radius: 10px; gap: 2px 10px; }
  .turn-audio-btn { min-height: 40px; min-width: 44px; padding: 0 12px; font-size: 12px; }
  .turn-audio-dl { padding: 8px 6px; }
}
.turn-wrap.left { align-self: flex-start; }
.turn-wrap.right { align-self: flex-end; align-items: flex-end; }
.turn-head { font-size: 11px; color: var(--app-text-muted); display: flex; gap: 8px; }
.t-bubble {
  padding: 9px 12px;
  border-radius: 10px;
  font-size: 13px;
  line-height: 1.5;
  word-break: break-word;
}
.t-bubble.customer {
  background: var(--app-surface);
  border: 1px solid var(--app-border);
}
.t-bubble.ai {
  background: var(--app-wx-ai-bg);
  color: var(--app-wx-ai-text);
  border: 1px solid var(--app-wx-ai-border);
}
.t-bubble.agent {
  background: var(--app-primary);
  color: #fff;
}
.trace-overview-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.trace-overview-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.trace-overview-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--app-text);
}
.trace-stat-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.trace-timeline {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding-top: 4px;
  border-top: 1px dashed var(--app-border);
}
.timeline-step {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 999px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  color: var(--app-text-secondary);
}
.timeline-step.tone-success { border-color: var(--el-color-success-light-5); color: var(--el-color-success-dark-2); }
.timeline-step.tone-primary { border-color: var(--el-color-primary-light-5); color: var(--el-color-primary-dark-2); }
.timeline-step.tone-warning { border-color: var(--el-color-warning-light-5); color: var(--el-color-warning-dark-2); }
.timeline-step.tone-danger { border-color: var(--el-color-danger-light-5); color: var(--el-color-danger-dark-2); }
.tl-epoch { font-weight: 600; opacity: 0.75; }
.tl-node { max-width: 110px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tl-badge { opacity: 0.8; font-size: 10px; }
.trace-card {
  font-size: 11px;
  color: var(--app-text-secondary);
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 5px 8px;
  display: flex;
  flex-direction: column;
  gap: 5px;
  max-width: 100%;
}
.trace-card.is-dropped {
  border-color: var(--el-color-danger-light-5);
  background: var(--el-color-danger-light-9);
}
.trace-card-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.trace-rule { color: var(--app-text); }
.trace-path { color: var(--app-text-secondary); }
.trace-anchor {
  color: var(--app-primary);
  font-size: 11px;
}
.trace-raw-btn { margin-left: auto; padding: 0 2px; font-size: 11px; }
.trace-guards { display: flex; flex-wrap: wrap; gap: 4px; }
.trace-raw-json {
  margin: 0;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--app-surface);
  border: 1px solid var(--app-border);
  font-size: 11px;
  line-height: 1.4;
  overflow-x: auto;
  max-height: 220px;
  text-align: left;
}
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.callid-line {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  color: var(--app-text-muted);
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
}
.callid-line:hover {
  color: var(--app-primary);
}
.pager-bar {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}
@media (max-width: 767px) {
  .pager-bar {
    justify-content: center;
  }
}
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.m-top, .m-foot { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.m-sub { font-size: 12px; color: var(--app-text-muted); }
@media (max-width: 767px) {
  .mob-touch { min-height: 40px; }
  .time-chip { min-height: 40px; box-sizing: border-box; }
  .filter-bar > .el-input, .filter-bar > .el-select { width: 100% !important; max-width: none !important; }
  .filter-bar > .time-single-pick { width: 100% !important; max-width: none !important; min-width: 0; }
  .time-single-pick { --el-input-height: 40px; height: 40px; }
  .time-single-pick :deep(.el-input__wrapper) { min-height: 40px; height: 40px; box-sizing: border-box; }
  .filter-bar > .el-button { flex: 1 1 calc(50% - 6px); min-width: 110px; min-height: 40px; margin-left: 0; }
}
</style>
