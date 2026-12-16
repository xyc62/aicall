<template>
  <div v-if="sub === 'history'" class="history-split">
    <aside class="app-card nav-box">
      <button type="button" class="nav-btn" @click="sub = 'live'">在线训练</button>
      <button type="button" class="nav-btn active" @click="sub = 'history'">历史训练</button>
    </aside>
    <div class="app-card history-card">
      <div class="history-head">
        <strong>防乱跳回归与历史训练记录</strong>
        <el-button size="small" type="primary" :loading="batchRunning" @click="runAntiJumpBatch">
          运行防乱跳压测
        </el-button>
      </div>
      <el-table :data="aiStore.trainHistory" stripe style="width: 100%">
        <el-table-column prop="id" label="批次ID" width="110" class-name="tabular" />
        <el-table-column prop="time" label="训练时间" width="155" class-name="tabular" />
        <el-table-column label="训练类型" width="135">
          <template #default="{ row }"><el-tag type="primary" size="small">{{ row.type }}</el-tag></template>
        </el-table-column>
        <el-table-column label="状态" width="95">
          <template #default="{ row }">
            <el-tag :type="row.status === '存在告警' ? 'warning' : 'success'" size="small">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="用例通过" width="96" class-name="tabular">
          <template #default="{ row }">
            {{ row.totalCases ? `${row.passedCases}/${row.totalCases}` : '-' }}
          </template>
        </el-table-column>
        <el-table-column prop="sessions" label="会话数" width="84" class-name="tabular" />
        <el-table-column prop="totalRounds" label="总轮次" width="84" class-name="tabular" />
      </el-table>
    </div>
  </div>

  <div v-else class="train-grid">
    <aside class="app-card nav-box">
      <button type="button" class="nav-btn active" @click="sub = 'live'">在线训练</button>
      <button type="button" class="nav-btn" @click="sub = 'history'">历史训练</button>
    </aside>

    <!-- 中间实时对话仿真窗（直连 Python 7 项防乱跳引擎） -->
    <div class="app-card chat-panel">
      <div class="chat-head">
        <div class="chat-head-left">
          <strong>实时话术对练窗口</strong>
          <el-tag :type="running ? (callEnded ? 'warning' : 'success') : 'info'" size="small">
            {{ !running ? '未开始' : callEnded ? '已结束' : `通话中 · Epoch #${turnEpoch}` }}
          </el-tag>
        </div>
        <div class="chat-head-ops">
          <el-button v-if="running && !callEnded" size="small" plain @click="injectStaleEpoch">
            注入过期包
          </el-button>
          <el-button v-if="running && !callEnded" size="small" plain @click="injectSelfEcho">
            注入自回声
          </el-button>
          <el-button v-if="running" size="small" type="danger" plain @click="resetTrain">结束重置</el-button>
        </div>
      </div>

      <div ref="scrollRef" class="chat-body">
        <div v-if="!messages.length" class="chat-empty">
          点击右侧「文本训练」直连后端防回复乱跳状态机验证话术走向
        </div>
        <div v-for="(m, i) in messages" :key="i" class="msg-bubble" :class="m.role">
          <div class="msg-meta">
            {{ m.role === 'bot' ? `AI 语音助手 · ${m.nodeName}` : m.role === 'guard' ? '防乱跳守卫拦截' : '客户回复' }}
          </div>
          <div>{{ m.text }}</div>
        </div>
      </div>

      <div class="chat-foot">
        <div class="quick-bar">
          <el-button v-for="q in quickReplies" :key="q" size="small" :disabled="sending || callEnded" @click="sendReply(q)">
            {{ q }}
          </el-button>
        </div>
        <div class="input-bar">
          <el-input
            v-model="userInput"
            :disabled="sending || callEnded"
            placeholder="输入客户语句按回车发送..."
            @keyup.enter="sendReply()"
          />
          <el-button type="primary" :loading="sending" :disabled="callEnded" @click="sendReply()">发送</el-button>
        </div>
      </div>
    </div>

    <!-- 右侧入口与防乱跳诊断面板 -->
    <div class="diag-col">
      <div class="app-card diag-card">
        <div class="diag-head">
          <strong>后端引擎训练入口</strong>
          <el-tag size="small" type="success" effect="plain">7重防乱跳</el-tag>
        </div>
        <div class="entry-btns">
          <el-button size="small" type="primary" :loading="starting" @click="startTrain('text')">文本训练</el-button>
          <el-button size="small" type="primary" plain :loading="starting" @click="startTrain('llm')">快速演练</el-button>
          <el-button size="small" type="warning" plain :loading="batchRunning" @click="runAntiJumpBatch">防乱跳压测</el-button>
        </div>
      </div>

      <div class="app-card diag-card">
        <strong>实时决策轨迹与防乱跳状态</strong>
        <div class="kv-row"><span>当前节点</span><strong>{{ hitNode }}</strong></div>
        <div class="kv-row"><span>主流程锁定指针</span><strong class="tabular">{{ mainResumeNodeId || '-' }}</strong></div>
        <div class="kv-row"><span>匹配路径</span><el-tag size="small" type="info">{{ matchedSummary }}</el-tag></div>
        <div class="kv-row">
          <span>实时意向等级</span>
          <el-tag :type="grade.startsWith('A') ? 'success' : grade.startsWith('B') ? 'primary' : 'warning'" size="small">{{ grade }}</el-tag>
        </div>
        <div v-if="lastGuards.length">
          <div class="sub-lbl">最近触发守卫</div>
          <div class="tag-wrap">
            <el-tag v-for="g in lastGuards" :key="g" type="danger" size="small">{{ g }}</el-tag>
          </div>
        </div>
        <div>
          <div class="sub-lbl">命中语义标签</div>
          <div class="tag-wrap">
            <el-tag v-for="t in semanticHits" :key="t" size="small">{{ t }}</el-tag>
            <span v-if="!semanticHits.length" class="muted">暂无命中</span>
          </div>
        </div>
        <div>
          <div class="sub-lbl">话术节点标签</div>
          <div class="tag-wrap">
            <el-tag v-for="t in scriptTags" :key="t" type="info" size="small">{{ t }}</el-tag>
          </div>
        </div>
        <div class="kv-row stats-row tabular">
          <span>对话轮次：{{ rounds }} 轮</span>
          <span>模拟时长：{{ duration }}s</span>
        </div>
        <div v-if="analysis" class="analysis-box">
          <strong>话后诊断摘要</strong>
          <div>{{ analysis }}</div>
        </div>
      </div>

      <div v-if="batchCases.length" class="app-card diag-card">
        <div class="diag-head">
          <strong>最近压测报告</strong>
          <el-tag size="small" :type="batchCases.every(c => c.passed) ? 'success' : 'warning'" class="tabular">
            {{ batchCases.filter(c => c.passed).length }}/{{ batchCases.length }} 通过
          </el-tag>
        </div>
        <div v-for="c in batchCases" :key="c.name" class="batch-case-row">
          <div class="case-top">
            <span>{{ c.name }}</span>
            <el-tag size="small" :type="c.passed ? 'success' : 'danger'">{{ c.passed ? '通过' : '失败' }}</el-tag>
          </div>
          <div class="case-detail">{{ c.detail }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { botApi, type SimBatchCaseResult, type SimTurnResponse } from '@/api/bot'
import { useAiCallStore } from '@/stores/aicall'

const props = defineProps<{ scriptId: number }>()

const aiStore = useAiCallStore()
const sub = ref<'live' | 'history'>('live')
const running = ref(false)
const starting = ref(false)
const sending = ref(false)
const batchRunning = ref(false)
const callEnded = ref(false)

const sessionId = ref('')
const turnEpoch = ref(1)
const mainResumeNodeId = ref<number | null>(null)
const matchedSummary = ref('待开始')
const lastGuards = ref<string[]>([])
const userInput = ref('')
const scrollRef = ref<HTMLElement | null>(null)
const hitNode = ref('待开始')
const grade = ref('C类(很少)')
const semanticHits = ref<string[]>([])
const scriptTags = ref<string[]>([])
const rounds = ref(0)
const duration = ref(0)
const analysis = ref('')
const lastBotText = ref('')
const batchCases = ref<SimBatchCaseResult[]>([])
const messages = ref<{ role: 'bot' | 'user' | 'guard'; text: string; nodeName?: string }[]>([])

const quickReplies = ['今年高三，可以加微信', '你们学费多少钱', '这个号不是微信', '不需要谢谢']

watch(
  () => props.scriptId,
  () => {
    resetTrain()
    batchCases.value = []
  }
)

function scrollBottom() {
  nextTick(() => {
    if (scrollRef.value) scrollRef.value.scrollTop = scrollRef.value.scrollHeight
  })
}

function applySimResponse(res: SimTurnResponse) {
  sessionId.value = res.sessionId
  turnEpoch.value = res.turnEpoch
  mainResumeNodeId.value = res.mainResumeNodeId
  grade.value = res.grade || 'C类(很少)'
  semanticHits.value = res.semanticHits || []
  scriptTags.value = res.scriptTags || []
  rounds.value = res.rounds || 0
  duration.value = res.duration || 0
  callEnded.value = Boolean(res.callEnded)
  analysis.value = res.analysis || ''

  const tr = res.decisionTrace
  if (tr) {
    hitNode.value = tr.toNodeName || `节点 ${tr.toNodeId}`
    matchedSummary.value = tr.dropped ? `已拦截 · ${tr.dropReason}` : `${tr.matchedBy} · ${tr.matchedRule}`
    lastGuards.value = tr.guardsTriggered || []
    if (tr.dropped) {
      messages.value.push({
        role: 'guard',
        text: `[${tr.dropReason}] ${tr.matchedRule}（节点保持 ${tr.toNodeId}，Epoch 保持 #${tr.turnEpoch}）`
      })
    }
  }
  for (const m of res.messages || []) {
    messages.value.push({ role: 'bot', nodeName: m.nodeName, text: m.text })
    lastBotText.value = m.text
  }
  scrollBottom()
}

async function startTrain(mode: 'text' | 'llm') {
  starting.value = true
  try {
    // Ensure latest edited workspace is persisted before starting backend simulation
    if (aiStore.activeWorkspaceScriptId === props.scriptId) {
      await aiStore.persistWorkspace(props.scriptId)
    }
    const res = await botApi.simStart(props.scriptId, {
      mode,
      variables: { name: '周建国', city: '杭州' }
    })
    running.value = true
    callEnded.value = false
    messages.value = []
    lastGuards.value = []
    applySimResponse(res)
    if (mode === 'llm') {
      await sendReply('你们学费多少钱？')
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '启动后端仿真失败')
  } finally {
    starting.value = false
  }
}

function resetTrain() {
  running.value = false
  callEnded.value = false
  sessionId.value = ''
  turnEpoch.value = 1
  mainResumeNodeId.value = null
  matchedSummary.value = '待开始'
  lastGuards.value = []
  messages.value = []
  hitNode.value = '待开始'
  grade.value = 'C类(很少)'
  semanticHits.value = []
  scriptTags.value = []
  rounds.value = 0
  duration.value = 0
  analysis.value = ''
}

async function sendReply(override?: string) {
  const text = (override ?? userInput.value).trim()
  if (!text || sending.value) return
  if (!running.value || !sessionId.value) {
    await startTrain('text')
    if (!sessionId.value) return
  }
  userInput.value = ''
  messages.value.push({ role: 'user', text })
  scrollBottom()
  sending.value = true
  try {
    const res = await botApi.simTurn(props.scriptId, {
      sessionId: sessionId.value,
      text,
      clientEpoch: turnEpoch.value
    })
    applySimResponse(res)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '仿真推进失败')
  } finally {
    sending.value = false
  }
}

async function injectStaleEpoch() {
  if (!sessionId.value || sending.value) return
  sending.value = true
  try {
    const res = await botApi.simTurn(props.scriptId, {
      sessionId: sessionId.value,
      text: '不需要挂了',
      clientEpoch: Math.max(0, turnEpoch.value - 1)
    })
    applySimResponse(res)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '注入测试失败')
  } finally {
    sending.value = false
  }
}

async function injectSelfEcho() {
  if (!sessionId.value || sending.value) return
  sending.value = true
  try {
    const sample = (lastBotText.value || '您好这边是智能顾问').slice(0, 12)
    const res = await botApi.simTurn(props.scriptId, {
      sessionId: sessionId.value,
      text: sample,
      clientEpoch: turnEpoch.value,
      aiSpeaking: true,
      playbackProgressPct: 60
    })
    applySimResponse(res)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '注入测试失败')
  } finally {
    sending.value = false
  }
}

async function runAntiJumpBatch() {
  batchRunning.value = true
  try {
    if (aiStore.activeWorkspaceScriptId === props.scriptId) {
      await aiStore.persistWorkspace(props.scriptId)
    }
    const res = await botApi.simBatch(props.scriptId)
    batchCases.value = res.report.cases || []
    aiStore.trainHistory.unshift(res.record)
    ElMessage.success(`防乱跳压测完成：${res.report.passedCases}/${res.report.totalCases} 项守卫验证通过`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '防乱跳压测失败')
  } finally {
    batchRunning.value = false
  }
}
</script>

<style scoped>
.history-split {
  display: grid;
  grid-template-columns: 160px minmax(0, 1fr);
  gap: 14px;
  padding: 16px;
  align-items: start;
}
.history-card {
  padding: 14px;
}
.history-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.train-grid {
  display: grid;
  grid-template-columns: 160px minmax(0, 1fr) 330px;
  gap: 14px;
  padding: 16px;
  min-height: 540px;
}
.nav-box {
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  align-self: start;
}
.nav-btn {
  width: 100%;
  border: none;
  background: transparent;
  padding: 9px 12px;
  border-radius: 6px;
  text-align: left;
  font-size: 13px;
  color: var(--app-text-secondary);
  cursor: pointer;
}
.nav-btn:hover { background: var(--app-surface-hover); color: var(--app-text); }
.nav-btn.active { background: var(--app-primary-soft); color: var(--app-primary); font-weight: 600; }
.chat-panel {
  display: flex;
  flex-direction: column;
  min-height: 490px;
  overflow: hidden;
}
.chat-head {
  padding: 10px 14px;
  border-bottom: 1px solid var(--app-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.chat-head-left,
.chat-head-ops {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.chat-body {
  flex: 1;
  padding: 14px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
  background: var(--app-surface-subtle);
}
.chat-empty {
  margin: auto;
  color: var(--app-text-muted);
  font-size: 13px;
  text-align: center;
}
.msg-bubble {
  max-width: 82%;
  padding: 9px 12px;
  border-radius: 10px;
  font-size: 13px;
  line-height: 1.5;
}
.msg-bubble.bot {
  align-self: flex-start;
  background: var(--app-surface);
  border: 1px solid var(--app-border);
}
.msg-bubble.user {
  align-self: flex-end;
  background: var(--app-primary);
  color: #fff;
}
.msg-bubble.guard {
  align-self: center;
  max-width: 94%;
  background: color-mix(in srgb, var(--el-color-warning) 14%, var(--app-surface));
  border: 1px dashed var(--el-color-warning);
  font-size: 12px;
}
.msg-meta {
  font-size: 11px;
  opacity: 0.72;
  margin-bottom: 2px;
}
.chat-foot {
  padding: 10px 12px;
  border-top: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.quick-bar { display: flex; flex-wrap: wrap; gap: 6px; }
.input-bar { display: flex; gap: 8px; }
.diag-col { display: flex; flex-direction: column; gap: 12px; }
.diag-card {
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 9px;
  font-size: 12px;
}
.diag-head,
.kv-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.entry-btns {
  display: grid;
  grid-template-columns: 1fr 1fr 1fr;
  gap: 6px;
}
.sub-lbl { color: var(--app-text-muted); margin-bottom: 4px; }
.tag-wrap { display: flex; flex-wrap: wrap; gap: 4px; }
.muted { color: var(--app-text-muted); }
.stats-row { border-top: 1px solid var(--app-border); padding-top: 8px; color: var(--app-text-muted); }
.analysis-box {
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 8px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  color: var(--app-text-secondary);
}
.batch-case-row {
  border-top: 1px solid var(--app-border);
  padding-top: 7px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.case-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-weight: 600;
}
.case-detail {
  font-size: 11px;
  color: var(--app-text-muted);
}
@media (max-width: 1024px) {
  .train-grid,
  .history-split { grid-template-columns: 1fr; padding: 12px; }
  .nav-box { flex-direction: row; }
  .nav-btn { width: auto; }
}
</style>
