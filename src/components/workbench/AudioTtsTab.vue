<template>
  <div class="page-wrap">
    <!-- 顶部音频设置卡 -->
    <div class="app-card audio-head-card">
      <div class="audio-row">
        <div class="mode-group">
          <strong>录音模式</strong>
          <InfoTip text="所有试听均直接播放服务端真实音频文件；删除旧音频后可重新通过浏览器麦克风录音/上传音频、常用音色 TTS 合成或克隆音色合成。" />
          <el-radio-group v-model="aiStore.scriptSettings.audioMode" @change="onAudioModeChange">
            <el-radio value="record">录制音</el-radio>
            <el-radio value="tts">常用音(TTS)</el-radio>
            <el-radio value="hybrid">录制音+变量音</el-radio>
          </el-radio-group>
        </div>
        <div class="voice-actions">
          <el-tag type="primary">当前音色：{{ currentVoiceDisplayName }}</el-tag>
          <el-button size="small" type="primary" plain @click="voiceMarketOpen = true">音色市场</el-button>
          <el-button size="small" type="warning" plain @click="cloneUploadOpen = true">上传克隆音色</el-button>
          <el-button size="small" :loading="loadingList" @click="loadAudioStatus">刷新音频状态</el-button>
        </div>
      </div>

      <div class="progress-row">
        <div class="progress-wrap">
          <el-progress :percentage="recordPct" :stroke-width="8" :show-text="false" status="success" style="flex: 1" />
          <span class="tabular" style="font-size: 12px; font-weight: 600">
            {{ recordPct }}%（已就绪 {{ readyCount }} / {{ totalCount }} 句）
          </span>
        </div>
        <el-checkbox v-model="waitOnly">仅看待录音话术</el-checkbox>
      </div>

      <!-- 实时真实音频播放器条 -->
      <div v-if="playingRow" class="player-strip">
        <div class="player-meta">
          <el-tag size="small" :type="sourceTagType(playingRow.source)">
            {{ sourceLabel(playingRow.source) }}
          </el-tag>
          <strong class="player-title">{{ playingRow.name }}</strong>
        </div>
        <audio
          :key="playingUrl"
          :src="playingUrl"
          controls
          autoplay
          preload="auto"
          class="real-audio-el"
          @error="onAudioPlayError"
        />
        <el-button size="small" text @click="closePlayer">关闭</el-button>
      </div>
    </div>

    <!-- 流程节点 / 知识节点 语音表 -->
    <div class="app-card">
      <div class="table-bar">
        <el-radio-group v-model="subTab" size="small">
          <el-radio-button value="flow">流程节点 ({{ flowRows.length }})</el-radio-button>
          <el-radio-button value="kb">知识节点 ({{ kbRows.length }})</el-radio-button>
        </el-radio-group>
        <div class="bar-btns">
          <el-button
            size="small"
            type="primary"
            plain
            :loading="batchRunning && batchMode === 'tts'"
            :disabled="batchRunning && batchMode !== 'tts'"
            @click="batchSynthesizePending"
          >
            {{ batchRunning && batchMode === 'tts' ? `批量合成中 (${batchProgress})` : '批量合成待录' }}
          </el-button>
          <el-button
            size="small"
            type="warning"
            plain
            :loading="batchRunning && batchMode === 'clone'"
            :disabled="batchRunning && batchMode !== 'clone'"
            @click="openBatchCloneDialog"
          >
            {{ batchRunning && batchMode === 'clone' ? `批量克隆中 (${batchProgress})` : '批量克隆待录' }}
          </el-button>
          <el-button
            v-if="batchRunning"
            size="small"
            type="danger"
            plain
            @click="stopBatchTask"
          >
            停止
          </el-button>
        </div>
      </div>

      <!-- PC 端表格视图 -->
      <el-table v-if="!appStore.isMobile" v-loading="loadingList" :data="visibleRows" stripe style="width: 100%">
        <el-table-column prop="group" label="归属" width="120">
          <template #default="{ row }"><el-tag type="info" size="small">{{ row.group }}</el-tag></template>
        </el-table-column>
        <el-table-column prop="name" label="节点 / 知识点" width="160" show-overflow-tooltip />
        <el-table-column prop="text" label="话术内容" min-width="220" show-overflow-tooltip />
        <el-table-column label="状态" width="108">
          <template #default="{ row }">
            <el-tag :type="row.hasAudio ? sourceTagType(row.source) : 'danger'" size="small">
              {{ row.hasAudio ? sourceLabel(row.source) : '待录音' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="230" fixed="right">
          <template #default="{ row }">
            <div class="op-group">
              <template v-if="row.hasAudio">
                <el-button size="small" type="primary" plain @click="playRow(row)">试听</el-button>
                <el-popconfirm
                  title="删除后可重新录音、合成或克隆，确认删除？"
                  confirm-button-text="删除"
                  cancel-button-text="取消"
                  @confirm="deleteRowAudio(row)"
                >
                  <template #reference>
                    <el-button size="small" type="danger" plain :disabled="batchRunning" :loading="busyKey === row.itemKey">删除</el-button>
                  </template>
                </el-popconfirm>
              </template>
              <template v-else>
                <el-button size="small" :disabled="batchRunning" @click="openRecordDialog(row)">录音</el-button>
                <el-button
                  size="small"
                  type="primary"
                  plain
                  :disabled="batchRunning"
                  :loading="busyKey === row.itemKey"
                  @click="synthRow(row, 'tts')"
                >
                  合成
                </el-button>
                <el-button
                  size="small"
                  type="warning"
                  plain
                  :disabled="batchRunning"
                  :loading="busyKey === row.itemKey"
                  @click="openCloneDialog(row)"
                >
                  克隆
                </el-button>
              </template>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <!-- 移动端卡片视图 (360px-430px) -->
      <div v-else v-loading="loadingList" class="mobile-audio-list">
        <div v-for="row in visibleRows" :key="row.itemKey" class="mobile-audio-card">
          <div class="m-card-head">
            <div class="m-card-titles">
              <el-tag type="info" size="small">{{ row.group }}</el-tag>
              <strong>{{ row.name }}</strong>
            </div>
            <el-tag :type="row.hasAudio ? sourceTagType(row.source) : 'danger'" size="small">
              {{ row.hasAudio ? sourceLabel(row.source) : '待录音' }}
            </el-tag>
          </div>
          <div class="m-card-text">{{ row.text || '（话术文本为空）' }}</div>
          <div class="m-card-ops">
            <template v-if="row.hasAudio">
              <el-button type="primary" plain @click="playRow(row)">试听</el-button>
              <el-popconfirm
                title="删除后可重新录音、合成或克隆，确认删除？"
                confirm-button-text="删除"
                cancel-button-text="取消"
                @confirm="deleteRowAudio(row)"
              >
                <template #reference>
                  <el-button type="danger" plain :disabled="batchRunning" :loading="busyKey === row.itemKey">删除</el-button>
                </template>
              </el-popconfirm>
            </template>
            <template v-else>
              <el-button :disabled="batchRunning" @click="openRecordDialog(row)">录音</el-button>
              <el-button type="primary" plain :disabled="batchRunning" :loading="busyKey === row.itemKey" @click="synthRow(row, 'tts')">合成</el-button>
              <el-button type="warning" plain :disabled="batchRunning" :loading="busyKey === row.itemKey" @click="openCloneDialog(row)">克隆</el-button>
            </template>
          </div>
        </div>
        <el-empty v-if="!visibleRows.length" description="暂无匹配的话术条目" />
      </div>
    </div>

    <!-- 录音 / 上传弹窗 -->
    <el-dialog
      v-model="recordDialogOpen"
      :title="`录制 / 上传音频 · ${recordTarget?.name || ''}`"
      width="min(520px, 94vw)"
      destroy-on-close
      @closed="cleanupRecordDialog"
    >
      <div v-if="recordTarget" class="rec-dialog-body">
        <div class="rec-script-box">{{ recordTarget.text || '（无话术文本）' }}</div>

        <el-radio-group v-model="recordMethod" size="small" :disabled="isRecording">
          <el-radio-button value="mic">浏览器麦克风录音</el-radio-button>
          <el-radio-button value="file">上传本地音频</el-radio-button>
        </el-radio-group>

        <!-- 方式 A：麦克风实时录音 -->
        <div v-if="recordMethod === 'mic'" class="rec-panel">
          <div class="rec-controls">
            <el-button
              v-if="!isRecording"
              type="danger"
              @click="startMicRecord"
            >
              开始录音
            </el-button>
            <el-button
              v-else
              type="warning"
              @click="stopMicRecord()"
            >
              停止录音（{{ formatSec(recordingSec) }} / {{ formatSec(MIC_RECORD_MAX_SEC) }}）
            </el-button>
            <span v-if="isRecording" class="rec-live-dot">正在采集麦克风...（满 {{ MIC_RECORD_MAX_SEC }} 秒自动停止）</span>
          </div>
        </div>

        <!-- 方式 B：上传本地音频 -->
        <div v-else class="rec-panel">
          <input
            type="file"
            accept=".wav,.mp3,.ogg,.m4a,.webm,audio/*"
            class="file-input"
            @change="onPickLocalFile"
          />
          <div v-if="pendingFileName" class="rec-file-name">已选文件：{{ pendingFileName }}</div>
        </div>

        <!-- 录音/上传试听预览 -->
        <div v-if="pendingPreviewUrl" class="rec-preview">
          <audio :key="pendingPreviewUrl" :src="pendingPreviewUrl" controls class="real-audio-el" />
        </div>
      </div>
      <template #footer>
        <el-button @click="recordDialogOpen = false">取消</el-button>
        <el-button
          type="primary"
          :disabled="!pendingBase64 || isRecording"
          :loading="uploadingAudio"
          @click="submitRecordedAudio"
        >
          保存音频
        </el-button>
      </template>
    </el-dialog>

    <!-- 克隆音色合成弹窗（支持单条克隆与批量克隆） -->
    <el-dialog
      v-model="cloneDialogOpen"
      :title="cloneDialogMode === 'batch' ? '批量克隆待录话术' : `使用克隆音色合成 · ${cloneTarget?.name || ''}`"
      width="min(520px, 94vw)"
      destroy-on-close
    >
      <div class="rec-dialog-body">
        <div v-if="cloneDialogMode === 'single' && cloneTarget" class="rec-script-box">
          {{ cloneTarget.text || '（无话术文本）' }}
        </div>
        <el-form v-if="cloneDialogMode === 'batch'" label-position="top" style="margin-bottom: -4px">
          <el-form-item label="批量克隆范围">
            <el-radio-group v-model="batchCloneScope">
              <el-radio value="current">
                仅当前列表（{{ subTab === 'flow' ? '流程节点' : '知识节点' }}待录 {{ currentPendingCount }} 条）
              </el-radio>
              <el-radio value="all">
                全部话术（流程 + 知识节点共 {{ allPendingCount }} 条）
              </el-radio>
            </el-radio-group>
          </el-form-item>
        </el-form>
        <template v-if="cloneVoices.length">
          <el-form label-position="top">
            <el-form-item label="选择已审核通过的克隆音色">
              <div class="clone-select-row">
                <el-select v-model="selectedCloneVoiceCode" style="flex: 1">
                  <el-option
                    v-for="cv in cloneVoices"
                    :key="cv.id"
                    :label="`${cv.label} · ${cv.providerStatus === 'ready' || cv.providerStatus === 'ok' ? '云端就绪' : '本地样本'}`"
                    :value="cv.voiceCode"
                  />
                </el-select>
                <el-button plain @click="cloneUploadOpen = true">上传新音色</el-button>
              </div>
            </el-form-item>
          </el-form>
        </template>
        <el-empty v-else description="暂无已审核通过的克隆音色，可直接上传参考音频创建">
          <div class="op-group" style="justify-content: center">
            <el-button type="primary" size="small" @click="cloneUploadOpen = true">上传 / 录制克隆音色</el-button>
            <el-button size="small" @click="goVoiceAdmin">音色审核管理</el-button>
          </div>
        </el-empty>
      </div>
      <template #footer>
        <el-button @click="cloneDialogOpen = false">取消</el-button>
        <el-button
          type="primary"
          :disabled="!selectedCloneVoiceCode || !cloneVoices.length || (cloneDialogMode === 'batch' && batchCloneTargets.length === 0)"
          :loading="cloneDialogMode === 'single' && busyKey === cloneTarget?.itemKey"
          @click="confirmCloneSynth"
        >
          {{ cloneDialogMode === 'batch' ? `开始批量克隆 (${batchCloneTargets.length} 条)` : '立即克隆合成' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 音色市场弹窗 -->
    <el-dialog v-model="voiceMarketOpen" title="音色市场" width="min(680px, 94vw)" @closed="marketPreviewUrl = ''">
      <div class="vm-top-bar">
        <div class="vm-cats">
          <el-button
            v-for="cat in marketCategories"
            :key="cat"
            size="small"
            :type="vmCat === cat ? 'primary' : 'default'"
            @click="vmCat = cat"
          >
            {{ cat }}
          </el-button>
        </div>
        <el-button size="small" type="warning" plain @click="cloneUploadOpen = true">上传克隆音色</el-button>
      </div>
      <div v-if="marketPreviewUrl" class="player-strip" style="margin-bottom: 12px">
        <strong class="player-title">{{ marketPreviewTitle }}</strong>
        <audio :key="marketPreviewUrl" :src="marketPreviewUrl" controls autoplay class="real-audio-el" />
        <el-button size="small" text @click="marketPreviewUrl = ''">关闭</el-button>
      </div>
      <div v-if="vmCat === '克隆音色'" class="vm-grid">
        <div
          v-for="cv in cloneVoices"
          :key="cv.id"
          class="app-card vm-card"
          :class="{ picked: findMatchingCloneVoice(aiStore.scriptSettings.selectedVoice, cloneVoices)?.id === cv.id }"
        >
          <div class="vm-name">{{ cv.displayName || cv.username }} v{{ cv.versionNo }}</div>
          <div class="vm-meta">
            {{ cv.providerEngine }} · {{ cv.providerStatus === 'ready' || cv.providerStatus === 'ok' ? '云端复刻就绪' : '本地参考样本' }}
            <span v-if="cv.speechSeconds"> · {{ cv.speechSeconds }}s</span>
          </div>
          <div class="vm-foot">
            <el-tag size="small" type="success">已审核</el-tag>
            <div class="op-group">
              <el-button size="small" plain @click="previewMarketCloneVoice(cv)">试听</el-button>
              <el-button size="small" type="primary" plain @click="pickVoice(cv.voiceCode)">选用</el-button>
            </div>
          </div>
        </div>
        <el-empty v-if="!cloneVoices.length" description="暂无已审核克隆音色">
          <el-button type="primary" size="small" @click="cloneUploadOpen = true">上传 / 录制克隆音色</el-button>
        </el-empty>
      </div>
      <div v-else class="vm-grid">
        <div
          v-for="v in VOICE_MARKET[vmCat] || []"
          :key="v.id"
          class="app-card vm-card"
          :class="{ picked: isMarketVoiceSelected(aiStore.scriptSettings.selectedVoice, v) }"
        >
          <div class="vm-name">{{ v.name }}</div>
          <div class="vm-meta">{{ v.lang }} · {{ v.style }}</div>
          <div class="vm-foot">
            <el-tag size="small" type="info">{{ v.tag }}</el-tag>
            <el-button size="small" type="primary" plain @click="pickVoice(v.name)">选用</el-button>
          </div>
        </div>
      </div>
    </el-dialog>

    <VoiceCloneUploadDialog
      v-model="cloneUploadOpen"
      scope="bot"
      @created="onCloneVoiceCreated"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { VOICE_MARKET } from '@/data/seed'
import { botApi, type AvailableCloneVoice, type ScriptAudioMeta } from '@/api/bot'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import VoiceCloneUploadDialog from '@/components/voice/VoiceCloneUploadDialog.vue'
import { BrowserWavRecorder, fileToBase64 } from '@/utils/wavRecorder'
import {
  findMatchingCloneVoice,
  isMarketVoiceSelected,
  resolveTtsVoiceCode,
  resolveVoiceDisplayName
} from '@/utils/voiceCatalog'

interface AudioRow {
  kind: 'flow' | 'kb'
  id: number
  itemKey: string
  group: string
  name: string
  text: string
  hasAudio: boolean
  source: 'record' | 'tts' | 'clone'
  voiceCode: string
}

const props = defineProps<{ scriptId?: number }>()
const router = useRouter()
const aiStore = useAiCallStore()
const appStore = useAppStore()

const subTab = ref<'flow' | 'kb'>('flow')
const waitOnly = ref(false)
const voiceMarketOpen = ref(false)
const cloneUploadOpen = ref(false)
const vmCat = ref('推荐')
const marketPreviewUrl = ref('')
const marketPreviewTitle = ref('')

const loadingList = ref(false)
const audioMap = ref<Record<string, ScriptAudioMeta>>({})
const cloneVoices = ref<AvailableCloneVoice[]>([])
const busyKey = ref('')
const batchRunning = ref(false)
const batchMode = ref<'tts' | 'clone'>('tts')
const batchProgress = ref('')
let batchAborted = false
let recSessionSeq = 0

const currentVoiceDisplayName = computed(() =>
  resolveVoiceDisplayName(aiStore.scriptSettings.selectedVoice, cloneVoices.value)
)

// Real audio player state
const playingRow = ref<AudioRow | null>(null)
const playingUrl = ref('')

// Record / upload dialog state
const recordDialogOpen = ref(false)
const recordTarget = ref<AudioRow | null>(null)
const recordMethod = ref<'mic' | 'file'>('mic')
const isRecording = ref(false)
const recordingSec = ref(0)
const uploadingAudio = ref(false)
const pendingBase64 = ref('')
const pendingFileName = ref('')
const pendingMime = ref('audio/wav')
const pendingDurationMs = ref(0)
const pendingPreviewUrl = ref('')
let recorder: BrowserWavRecorder | null = null
let recTimer: number | null = null

// Clone dialog state
const cloneDialogOpen = ref(false)
const cloneDialogMode = ref<'single' | 'batch'>('single')
const cloneTarget = ref<AudioRow | null>(null)
const selectedCloneVoiceCode = ref('')
const batchCloneScope = ref<'current' | 'all'>('current')

const marketCategories = computed(() => [...Object.keys(VOICE_MARKET), '克隆音色'])

const activeScriptId = computed(() => props.scriptId || aiStore.activeWorkspaceScriptId || 1)

const flowRows = computed<AudioRow[]>(() => {
  const list: AudioRow[] = []
  for (const flowList of [aiStore.flows[10], aiStore.flows[20]]) {
    flowList.forEach(f =>
      f.nodes.forEach(n => {
        // 无话术文本的节点（如跳转节点）不进入录音列表与就绪进度分母
        if ((n.aiword || '').trim().length === 0) return
        const itemKey = `flow_${n.id}`
        const meta = audioMap.value[itemKey]
        list.push({
          kind: 'flow',
          id: n.id,
          itemKey,
          group: f.name,
          name: n.name,
          text: n.aiword,
          hasAudio: Boolean(meta?.exists),
          source: meta?.source || 'record',
          voiceCode: meta?.voiceCode || ''
        })
      })
    )
  }
  return list
})

const kbRows = computed<AudioRow[]>(() =>
  aiStore.kbItems
    .filter(k => (k.voices[0]?.text || '').trim().length > 0)
    .map(k => {
      const itemKey = `kb_${k.id}`
      const meta = audioMap.value[itemKey]
      return {
        kind: 'kb',
        id: k.id,
        itemKey,
        group: k.type,
        name: k.title,
        text: k.voices[0]?.text || '',
        hasAudio: Boolean(meta?.exists),
        source: meta?.source || 'record',
        voiceCode: meta?.voiceCode || ''
      }
    })
)

const totalCount = computed(() => flowRows.value.length + kbRows.value.length)
const readyCount = computed(
  () => flowRows.value.filter(r => r.hasAudio).length + kbRows.value.filter(r => r.hasAudio).length
)
const recordPct = computed(() =>
  Math.round((readyCount.value / Math.max(1, totalCount.value)) * 100)
)

const visibleRows = computed(() => {
  const src = subTab.value === 'flow' ? flowRows.value : kbRows.value
  return waitOnly.value ? src.filter(r => !r.hasAudio) : src
})

const currentPendingRows = computed(() =>
  (subTab.value === 'flow' ? flowRows.value : kbRows.value).filter(r => !r.hasAudio && r.text.trim().length > 0)
)
const allPendingRows = computed(() =>
  [...flowRows.value, ...kbRows.value].filter(r => !r.hasAudio && r.text.trim().length > 0)
)
const currentPendingCount = computed(() => currentPendingRows.value.length)
const allPendingCount = computed(() => allPendingRows.value.length)
const batchCloneTargets = computed(() =>
  batchCloneScope.value === 'all' ? allPendingRows.value : currentPendingRows.value
)

function sourceLabel(src: 'record' | 'tts' | 'clone'): string {
  if (src === 'tts') return '已合成'
  if (src === 'clone') return '已克隆'
  return '已录音'
}

function sourceTagType(src: 'record' | 'tts' | 'clone'): 'success' | 'primary' | 'warning' {
  if (src === 'tts') return 'primary'
  if (src === 'clone') return 'warning'
  return 'success'
}

function formatSec(sec: number): string {
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

async function loadAudioStatus() {
  const targetScriptId = activeScriptId.value
  loadingList.value = true
  try {
    const [audioRes, voicesRes] = await Promise.all([
      botApi.listScriptAudio(targetScriptId),
      botApi.listAvailableCloneVoices().catch(() => [] as AvailableCloneVoice[])
    ])
    if (activeScriptId.value !== targetScriptId) return
    cloneVoices.value = voicesRes
    if (!selectedCloneVoiceCode.value && voicesRes.length) {
      selectedCloneVoiceCode.value = voicesRes[0].voiceCode
    }
    // P1-5 Fix: If voice-runtime is offline, do NOT wipe audioMap or overwrite DB record flags!
    if (audioRes.offline) {
      ElMessage.warning('语音执行面暂未连接，未能同步真实音频文件状态')
      return
    }
    audioMap.value = audioRes.items || {}
    syncRecordFlagsFromAudioMap()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loadingList.value = false
  }
}

function syncRecordFlagsFromAudioMap() {
  for (const flowList of [aiStore.flows[10], aiStore.flows[20]]) {
    flowList.forEach(f =>
      f.nodes.forEach(n => {
        n.isRecord = audioMap.value[`flow_${n.id}`]?.exists ? 1 : 0
      })
    )
  }
  aiStore.kbItems.forEach(k => {
    const exists = Boolean(audioMap.value[`kb_${k.id}`]?.exists)
    k.isRecord = exists ? 1 : 0
    if (k.voices[0]) k.voices[0].recorded = exists
  })
}

async function updateItemRecordFlag(row: AudioRow, exists: boolean, scriptId = activeScriptId.value) {
  if (row.kind === 'flow') {
    for (const flowList of [aiStore.flows[10], aiStore.flows[20]]) {
      for (const f of flowList) {
        const node = f.nodes.find(n => n.id === row.id)
        if (node) {
          node.isRecord = exists ? 1 : 0
          break
        }
      }
    }
  } else {
    const kb = aiStore.kbItems.find(k => k.id === row.id)
    if (kb) {
      kb.isRecord = exists ? 1 : 0
      if (kb.voices[0]) kb.voices[0].recorded = exists
    }
  }
  try {
    await aiStore.persistWorkspace(scriptId)
  } catch {
    // non-fatal; disk audio state is already persisted
  }
}

function playRow(row: AudioRow) {
  if (!row.hasAudio) {
    ElMessage.warning('暂无音频文件，请先录音、合成或克隆')
    return
  }
  playingRow.value = row
  playingUrl.value = botApi.scriptAudioUrl(activeScriptId.value, row.itemKey)
}

function closePlayer() {
  playingRow.value = null
  playingUrl.value = ''
}

function onAudioPlayError() {
  ElMessage.error('音频加载失败，文件可能已删除，请刷新状态后重新录音或合成')
}

async function deleteRowAudio(row: AudioRow) {
  busyKey.value = row.itemKey
  try {
    await botApi.deleteScriptAudio(activeScriptId.value, row.itemKey)
    const next = { ...audioMap.value }
    delete next[row.itemKey]
    audioMap.value = next
    if (playingRow.value?.itemKey === row.itemKey) {
      closePlayer()
    }
    await updateItemRecordFlag(row, false)
    ElMessage.success(`已删除「${row.name}」音频，可重新录音、合成或克隆`)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyKey.value = ''
  }
}

async function synthRow(row: AudioRow, mode: 'tts' | 'clone', overrideVoice?: string, voiceProfileId?: number) {
  if (!row.text.trim()) {
    ElMessage.warning('该话术文本为空，无法合成音频')
    return
  }
  const targetScriptId = activeScriptId.value
  busyKey.value = row.itemKey
  try {
    const selected = overrideVoice || aiStore.scriptSettings.selectedVoice
    const matchedClone = mode === 'clone'
      ? cloneVoices.value.find(c => c.voiceCode === overrideVoice || c.id === voiceProfileId)
      : findMatchingCloneVoice(selected, cloneVoices.value)
    const effectiveMode: 'tts' | 'clone' = matchedClone ? 'clone' : mode
    const voiceCode = effectiveMode === 'clone'
      ? (matchedClone?.voiceCode || overrideVoice || '')
      : resolveTtsVoiceCode(selected)
    const res = await botApi.synthesizeScriptAudio(targetScriptId, row.itemKey, {
      text: row.text,
      voiceCode,
      voiceProfileId: matchedClone?.id ?? voiceProfileId,
      mode: effectiveMode
    })
    if (activeScriptId.value !== targetScriptId) return
    audioMap.value = { ...audioMap.value, [row.itemKey]: res.item }
    await updateItemRecordFlag(row, true, targetScriptId)
    const updatedRow: AudioRow = {
      ...row,
      hasAudio: true,
      source: res.item.source,
      voiceCode: res.item.voiceCode
    }
    playRow(updatedRow)
    ElMessage.success(`已通过${effectiveMode === 'clone' ? '克隆音色' : 'TTS'}合成「${row.name}」并开始试听`)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyKey.value = ''
  }
}

async function batchSynthesizePending() {
  if (batchRunning.value) return
  const targetScriptId = activeScriptId.value
  const targets = currentPendingRows.value
  if (!targets.length) {
    ElMessage.info('当前列表暂无待合成的话术条目')
    return
  }
  batchRunning.value = true
  batchMode.value = 'tts'
  batchAborted = false
  let okCount = 0
  const selected = aiStore.scriptSettings.selectedVoice || ''
  const matchedClone = findMatchingCloneVoice(selected, cloneVoices.value)
  const mode: 'tts' | 'clone' = matchedClone ? 'clone' : 'tts'
  const voiceCode = matchedClone ? matchedClone.voiceCode : resolveTtsVoiceCode(selected)
  try {
    for (let i = 0; i < targets.length; i++) {
      if (batchAborted || activeScriptId.value !== targetScriptId) break
      const r = targets[i]
      batchProgress.value = `${i + 1}/${targets.length}`
      const res = await botApi.synthesizeScriptAudio(targetScriptId, r.itemKey, {
        text: r.text,
        voiceCode,
        voiceProfileId: matchedClone?.id,
        mode
      })
      if (batchAborted || activeScriptId.value !== targetScriptId) break
      audioMap.value = { ...audioMap.value, [r.itemKey]: res.item }
      okCount++
    }
    if (activeScriptId.value === targetScriptId) {
      if (batchAborted) {
        ElMessage.warning(`已停止批量合成，已完成 ${okCount} / ${targets.length} 条`)
      } else {
        ElMessage.success(`批量合成完成，共生成 ${okCount} 条可播放音频`)
      }
    }
  } catch (e) {
    ElMessage.error(`批量合成中断（已完成 ${okCount} 条）：${(e as Error).message}`)
  } finally {
    if (okCount > 0 && activeScriptId.value === targetScriptId) {
      syncRecordFlagsFromAudioMap()
      await aiStore.persistWorkspace(targetScriptId).catch(() => {})
    }
    batchRunning.value = false
    batchProgress.value = ''
  }
}

async function runBatchClone(cv: AvailableCloneVoice, targets: AudioRow[]) {
  if (batchRunning.value || !targets.length) return
  const targetScriptId = activeScriptId.value
  batchRunning.value = true
  batchMode.value = 'clone'
  batchAborted = false
  let okCount = 0
  try {
    for (let i = 0; i < targets.length; i++) {
      if (batchAborted || activeScriptId.value !== targetScriptId) break
      const r = targets[i]
      batchProgress.value = `${i + 1}/${targets.length}`
      const res = await botApi.synthesizeScriptAudio(targetScriptId, r.itemKey, {
        text: r.text,
        voiceCode: cv.voiceCode,
        voiceProfileId: cv.id,
        mode: 'clone'
      })
      if (activeScriptId.value !== targetScriptId) break
      audioMap.value = { ...audioMap.value, [r.itemKey]: res.item }
      okCount++
      if (batchAborted) break
    }
    if (activeScriptId.value === targetScriptId) {
      if (batchAborted) {
        ElMessage.warning(`已停止批量克隆，已完成 ${okCount} / ${targets.length} 条`)
      } else {
        ElMessage.success(`批量克隆完成，共使用「${cv.displayName || cv.username} v${cv.versionNo}」生成 ${okCount} 条音频`)
      }
    }
  } catch (e) {
    ElMessage.error(`批量克隆中断（已完成 ${okCount} / ${targets.length} 条）：${(e as Error).message}`)
  } finally {
    if (okCount > 0 && activeScriptId.value === targetScriptId) {
      syncRecordFlagsFromAudioMap()
      await aiStore.persistWorkspace(targetScriptId).catch(() => {})
    }
    batchRunning.value = false
    batchProgress.value = ''
  }
}

function stopBatchTask() {
  if (!batchRunning.value) return
  batchAborted = true
  ElMessage.info('正在停止批量任务，当前句完成后将立即终止...')
}

// ==================== Record / Upload Dialog ====================

// One script line is a few seconds of speech. Two minutes leaves room for a long introduction and keeps the
// recording well inside the 8MB every layer of the upload path accepts (16kHz mono PCM is about 32KB per second).
const MIC_RECORD_MAX_SEC = 120
const MAX_AUDIO_BYTES = 8 * 1024 * 1024

function openRecordDialog(row: AudioRow) {
  recordTarget.value = row
  recordMethod.value = 'mic'
  clearPendingMedia()
  recordDialogOpen.value = true
}

function clearPendingMedia() {
  if (pendingPreviewUrl.value) {
    URL.revokeObjectURL(pendingPreviewUrl.value)
  }
  pendingPreviewUrl.value = ''
  pendingBase64.value = ''
  pendingFileName.value = ''
  pendingMime.value = 'audio/wav'
  pendingDurationMs.value = 0
}

async function startMicRecord() {
  if (isRecording.value) return
  clearPendingMedia()
  const seq = ++recSessionSeq
  const inst = new BrowserWavRecorder()
  try {
    await inst.start()
    // If dialog closed or another recording superseded while permission prompt was open, abort cleanly!
    if (!recordDialogOpen.value || seq !== recSessionSeq) {
      inst.abort()
      return
    }
    recorder = inst
    isRecording.value = true
    recordingSec.value = 0
    recTimer = window.setInterval(() => {
      recordingSec.value++
      if (recordingSec.value >= MIC_RECORD_MAX_SEC) void stopMicRecord(true)
    }, 1000)
  } catch (e) {
    inst.abort()
    if (seq === recSessionSeq) {
      recorder = null
      isRecording.value = false
      ElMessage.error((e as Error).message || '无法打开麦克风，请检查浏览器权限或改用上传音频')
    }
  }
}

/** `autoStop` is set when the length cap ended the recording rather than the button; the template calls with no argument, so it must not be passed the click event. */
async function stopMicRecord(autoStop = false) {
  if (!recorder) return
  if (recTimer !== null) {
    clearInterval(recTimer)
    recTimer = null
  }
  isRecording.value = false
  const inst = recorder
  recorder = null
  try {
    const res = await inst.stop()
    if (!recordDialogOpen.value) {
      URL.revokeObjectURL(res.objectUrl)
      return
    }
    // The same 8MB rule as an uploaded file: a recording past it could never be saved
    if (res.blob.size > MAX_AUDIO_BYTES) {
      URL.revokeObjectURL(res.objectUrl)
      ElMessage.warning('录音文件超过 8MB，已放弃本次录音，请缩短录音时长后重试')
      return
    }
    pendingBase64.value = res.base64
    pendingFileName.value = 'mic_record.wav'
    pendingMime.value = 'audio/wav'
    pendingDurationMs.value = res.durationMs
    pendingPreviewUrl.value = res.objectUrl
    if (autoStop) {
      ElMessage.info(`录音已达 ${MIC_RECORD_MAX_SEC} 秒上限，已自动停止，可试听后保存`)
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onPickLocalFile(ev: Event) {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (file.size > MAX_AUDIO_BYTES) {
    ElMessage.warning('单条音频不能超过 8MB')
    return
  }
  clearPendingMedia()
  try {
    const b64 = await fileToBase64(file)
    if (!recordDialogOpen.value) return
    pendingBase64.value = b64
    pendingFileName.value = file.name
    pendingMime.value = file.type || 'audio/wav'
    pendingPreviewUrl.value = URL.createObjectURL(file)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function submitRecordedAudio() {
  const target = recordTarget.value
  const targetScriptId = activeScriptId.value
  if (!target || !pendingBase64.value) return
  uploadingAudio.value = true
  try {
    const res = await botApi.uploadScriptAudio(targetScriptId, target.itemKey, {
      audioBase64: pendingBase64.value,
      fileName: pendingFileName.value || 'record.wav',
      mimeType: pendingMime.value || 'audio/wav',
      durationMs: pendingDurationMs.value
    })
    if (activeScriptId.value !== targetScriptId) return
    audioMap.value = { ...audioMap.value, [target.itemKey]: res.item }
    await updateItemRecordFlag(target, true, targetScriptId)
    recordDialogOpen.value = false
    playRow({ ...target, hasAudio: true, source: 'record', voiceCode: '' })
    ElMessage.success(`已保存「${target.name}」录音并开始试听`)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    uploadingAudio.value = false
  }
}

function cleanupRecordDialog() {
  recSessionSeq++
  if (recTimer !== null) {
    clearInterval(recTimer)
    recTimer = null
  }
  if (recorder) {
    recorder.abort()
    recorder = null
  }
  isRecording.value = false
  clearPendingMedia()
  recordTarget.value = null
}

// ==================== Clone Dialog ====================

function pickDefaultCloneVoice() {
  if (!selectedCloneVoiceCode.value && cloneVoices.value.length) {
    const preferred = cloneVoices.value.find(c => c.hasRefAudio) || cloneVoices.value[0]
    selectedCloneVoiceCode.value = preferred.voiceCode
  }
}

function openCloneDialog(row: AudioRow) {
  cloneDialogMode.value = 'single'
  cloneTarget.value = row
  pickDefaultCloneVoice()
  cloneDialogOpen.value = true
}

function openBatchCloneDialog() {
  if (batchRunning.value) return
  if (allPendingCount.value === 0) {
    ElMessage.info('全部话术均已就绪，如需重新克隆请先删除对应音频')
    return
  }
  cloneDialogMode.value = 'batch'
  cloneTarget.value = null
  batchCloneScope.value = currentPendingCount.value > 0 ? 'current' : 'all'
  pickDefaultCloneVoice()
  cloneDialogOpen.value = true
}

async function confirmCloneSynth() {
  if (!selectedCloneVoiceCode.value) return
  const cv = cloneVoices.value.find(c => c.voiceCode === selectedCloneVoiceCode.value)
  if (!cv) return
  if (cloneDialogMode.value === 'batch') {
    const targets = [...batchCloneTargets.value]
    if (!targets.length) {
      ElMessage.info('所选范围内暂无待克隆的话术条目')
      return
    }
    cloneDialogOpen.value = false
    await runBatchClone(cv, targets)
    return
  }
  if (!cloneTarget.value) return
  const row = cloneTarget.value
  cloneDialogOpen.value = false
  await synthRow(row, 'clone', selectedCloneVoiceCode.value, cv.id)
}

function goVoiceAdmin() {
  cloneDialogOpen.value = false
  void router.push('/admin/voices')
}

function onAudioModeChange() {
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('录音模式已切换并保存')
}

function pickVoice(name: string) {
  aiStore.scriptSettings.selectedVoice = name
  aiStore.markScriptNeedsReload(props.scriptId)
  voiceMarketOpen.value = false
  marketPreviewUrl.value = ''
  ElMessage.success(`已选用音色：${resolveVoiceDisplayName(name, cloneVoices.value)}`)
}

function previewMarketCloneVoice(cv: AvailableCloneVoice) {
  marketPreviewTitle.value = `${cv.displayName || cv.username} v${cv.versionNo}`
  marketPreviewUrl.value = botApi.cloneVoicePreviewUrl(cv.id, 'auto')
}

async function onCloneVoiceCreated(payload: { voiceCode: string; approved: boolean }) {
  try {
    const voicesRes = await botApi.listAvailableCloneVoices()
    cloneVoices.value = voicesRes
    if (payload.approved && payload.voiceCode) {
      selectedCloneVoiceCode.value = payload.voiceCode
      vmCat.value = '克隆音色'
    }
  } catch {
    // non-fatal; list will refresh on next open
  }
}

onMounted(loadAudioStatus)
watch(activeScriptId, () => {
  batchAborted = true
  recordDialogOpen.value = false
  cloneDialogOpen.value = false
  cleanupRecordDialog()
  closePlayer()
  void loadAudioStatus()
})
watch(() => aiStore.workspaceLoading, (loading) => {
  if (!loading && Object.keys(audioMap.value).length) {
    syncRecordFlagsFromAudioMap()
  }
})
onBeforeUnmount(() => {
  batchAborted = true
  cleanupRecordDialog()
})
</script>

<style scoped>
.audio-head-card {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.audio-row,
.progress-row,
.table-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.mode-group,
.voice-actions,
.bar-btns,
.op-group {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.progress-wrap {
  flex: 1;
  min-width: 220px;
  display: flex;
  align-items: center;
  gap: 12px;
}
.player-strip {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
}
.player-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 140px;
}
.player-title {
  font-size: 13px;
  color: var(--app-text);
}
.real-audio-el {
  flex: 1;
  min-width: 220px;
  height: 36px;
}
.table-bar {
  padding: 12px 14px;
  border-bottom: 1px solid var(--app-border);
}
.mobile-audio-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
}
.mobile-audio-card {
  border: 1px solid var(--app-border);
  border-radius: 10px;
  padding: 12px;
  background: var(--app-surface);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.m-card-titles {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}
.m-card-text {
  font-size: 12.5px;
  color: var(--app-text-secondary);
  line-height: 1.5;
}
.m-card-ops {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.m-card-ops :deep(.el-button) {
  min-height: 40px;
  flex: 1;
  min-width: 84px;
}
.rec-dialog-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.rec-script-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  font-size: 13px;
  line-height: 1.55;
  color: var(--app-text);
}
.rec-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 0 2px;
}
.rec-controls {
  display: flex;
  align-items: center;
  gap: 12px;
}
.rec-live-dot {
  font-size: 12px;
  color: var(--app-danger);
  font-weight: 600;
}
.file-input {
  font-size: 13px;
  color: var(--app-text);
}
.rec-file-name {
  font-size: 12px;
  color: var(--app-text-muted);
}
.rec-preview {
  display: flex;
  align-items: center;
}
.vm-top-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 14px;
}
.vm-cats {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.clone-select-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}
.vm-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(190px, 1fr));
  gap: 10px;
}
.vm-card {
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.vm-card.picked {
  border-color: var(--app-primary);
}
.vm-name { font-weight: 600; font-size: 13px; }
.vm-meta { font-size: 12px; color: var(--app-text-muted); }
.vm-foot { display: flex; justify-content: space-between; align-items: center; }
@media (max-width: 767px) {
  .voice-actions :deep(.el-button),
  .bar-btns :deep(.el-button) {
    min-height: 40px;
  }
}
</style>
