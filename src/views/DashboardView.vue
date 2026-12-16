<template>
  <div class="page-wrap" v-loading="loading">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">我的主页</h1>
        <InfoTip text="实时聚合真实通话记录、近 7 日接通趋势、意向分布、并发线路容量及待处理工作提醒。" />
      </div>
      <div class="head-btns">
        <el-button class="mob-touch" @click="loadData">刷新</el-button>
        <el-button class="mob-touch" @click="router.push('/call/calling')">实时监看</el-button>
        <el-button class="mob-touch" @click="router.push('/bot/botview')">BOT管理</el-button>
        <el-button class="mob-touch" type="primary" @click="router.push('/dialcenter/multtask')">+ 新建外呼任务</el-button>
      </div>
    </div>

    <div class="kpi-grid">
      <div class="app-card kpi-box">
        <div class="kpi-lbl">
          <span>今日通话总量</span>
          <el-tag size="small" type="primary">运行任务 {{ stats.kpi.runningTasks }}</el-tag>
        </div>
        <div class="kpi-val tabular">{{ stats.kpi.todayTotal }}</div>
        <div class="kpi-sub">近 7 日累计 <strong class="tabular">{{ stats.kpi.sevenDayTotal }}</strong> 通</div>
      </div>
      <div class="app-card kpi-box">
        <div class="kpi-lbl">
          <span>今日接通率</span>
          <el-tag size="small" type="success">实时统计</el-tag>
        </div>
        <div class="kpi-val tabular">{{ stats.kpi.todayConnectRate }}%</div>
        <div class="kpi-sub">今日已接通 <span class="tabular">{{ stats.kpi.todayConnected }}</span> 通</div>
      </div>
      <div class="app-card kpi-box">
        <div class="kpi-lbl">
          <span>今日 A/B 高意向</span>
          <el-tag size="small" type="success">{{ stats.kpi.todayAbRate }}%</el-tag>
        </div>
        <div class="kpi-val tabular">{{ stats.kpi.todayIntentAB }}</div>
        <div class="kpi-sub">
          待办提醒 <el-button link type="primary" size="small" @click="router.push('/crm/workremain')">{{ stats.kpi.pendingReminders }} 条</el-button>
        </div>
      </div>
      <div class="app-card kpi-box">
        <div class="kpi-lbl">
          <span>当前并发路数</span>
          <el-tag size="small" type="warning">容量 {{ stats.kpi.lineCapacity }} 路</el-tag>
        </div>
        <div class="kpi-val tabular">{{ stats.kpi.activeCalls }} / {{ stats.kpi.lineCapacity }}</div>
        <div class="kpi-sub">语音执行面在线调度</div>
      </div>
    </div>

    <div class="charts-grid">
      <div class="app-card panel-box">
        <div class="panel-head">
          <h2>近 7 日通话与接通趋势</h2>
          <div class="chart-legend">
            <span><i class="dot primary" />总通话</span>
            <span><i class="dot success" />已接通</span>
          </div>
        </div>
        <svg viewBox="0 0 460 185" style="width: 100%; height: auto">
          <g stroke="var(--app-border)" stroke-dasharray="3 3">
            <line x1="36" y1="25" x2="444" y2="25" />
            <line x1="36" y1="70" x2="444" y2="70" />
            <line x1="36" y1="115" x2="444" y2="115" />
            <line x1="36" y1="158" x2="444" y2="158" />
          </g>
          <g font-size="11" fill="var(--app-text-muted)">
            <text x="6" y="29">{{ maxTrend }}</text>
            <text x="6" y="74">{{ Math.round(maxTrend * 0.66) }}</text>
            <text x="6" y="119">{{ Math.round(maxTrend * 0.33) }}</text>
            <text x="16" y="162">0</text>
          </g>
          <polyline v-if="totalPoints" fill="none" stroke="var(--app-primary)" stroke-width="2.5" :points="totalPoints" />
          <polyline v-if="connPoints" fill="none" stroke="var(--app-success)" stroke-width="2.5" :points="connPoints" />
          <g font-size="11" fill="var(--app-text-muted)" text-anchor="middle">
            <text v-for="(item, idx) in stats.trend" :key="item.date" :x="trendX(idx)" y="176">{{ item.label }}</text>
          </g>
        </svg>
      </div>

      <div class="app-card panel-box">
        <div class="panel-head">
          <h2>近 7 日客户意向分布</h2>
          <el-button size="small" @click="router.push('/dialcenter/callout')">查看明细</el-button>
        </div>
        <div class="intent-bars">
          <div v-for="item in stats.intentStats" :key="item.name" class="intent-row">
            <div class="intent-top">
              <span>{{ item.name }}</span>
              <strong class="tabular">{{ item.count }}</strong>
            </div>
            <el-progress :percentage="item.pct" :stroke-width="7" :show-text="false" :color="item.color" />
          </div>
        </div>
      </div>
    </div>

    <div class="app-card panel-box">
      <div class="panel-head">
        <h2>外呼任务概况</h2>
        <el-button size="small" type="primary" plain @click="router.push('/dialcenter/multtask')">管理全部任务</el-button>
      </div>
      <el-table v-if="!appStore.isMobile" :data="stats.tasks" stripe style="width: 100%" empty-text="暂无外呼任务">
        <el-table-column prop="name" label="任务名称" min-width="200" />
        <el-table-column label="关联话术" min-width="190">
          <template #default="{ row }">
            <el-button link type="primary" @click="openScript(row.scriptId)">{{ row.script }}</el-button>
          </template>
        </el-table-column>
        <el-table-column label="并发" width="90" class-name="tabular">
          <template #default="{ row }">{{ row.concurrency }} 路</template>
        </el-table-column>
        <el-table-column label="进度" width="110" class-name="tabular">
          <template #default="{ row }">{{ row.done }} / {{ row.total }}</template>
        </el-table-column>
        <el-table-column prop="intentAB" label="A/B意向" width="90" class-name="tabular" />
        <el-table-column label="状态" width="94">
          <template #default="{ row }">
            <el-tag :type="row.status === 'running' ? 'success' : 'warning'" size="small">
              {{ row.status === 'running' ? '运行中' : '已暂停' }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-task-list">
        <div v-for="row in stats.tasks" :key="row.id" class="mobile-task-item">
          <div class="mt-top">
            <strong>{{ row.name }}</strong>
            <el-tag :type="row.status === 'running' ? 'success' : 'warning'" size="small">
              {{ row.status === 'running' ? '运行中' : '已暂停' }}
            </el-tag>
          </div>
          <div class="mt-sub">话术：{{ row.script }}</div>
          <div class="mt-sub tabular">并发 {{ row.concurrency }} 路 · 进度 {{ row.done }}/{{ row.total }} · A/B意向 {{ row.intentAB }}</div>
        </div>
        <el-empty v-if="!stats.tasks.length" description="暂无外呼任务" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { callRecordApi, type DashboardStatsResponse } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const router = useRouter()
const appStore = useAppStore()
const loading = ref(false)
const stats = ref<DashboardStatsResponse>({
  kpi: {
    todayTotal: 0,
    todayConnected: 0,
    todayConnectRate: 0,
    todayIntentAB: 0,
    todayAbRate: 0,
    runningTasks: 0,
    activeCalls: 0,
    lineCapacity: 1,
    pendingReminders: 0,
    sevenDayTotal: 0
  },
  trend: [],
  intentStats: [],
  tasks: []
})

const maxTrend = computed(() => Math.max(5, ...stats.value.trend.map(t => t.total)))

function trendX(idx: number): number {
  const n = Math.max(2, stats.value.trend.length)
  return Math.round(58 + (idx * 372) / (n - 1))
}

const totalPoints = computed(() =>
  stats.value.trend
    .map((t, idx) => {
      const y = Math.round(158 - (t.total / maxTrend.value) * 130)
      return `${trendX(idx)},${y}`
    })
    .join(' ')
)

const connPoints = computed(() =>
  stats.value.trend
    .map((t, idx) => {
      const y = Math.round(158 - (t.connected / maxTrend.value) * 130)
      return `${trendX(idx)},${y}`
    })
    .join(' ')
)

async function loadData() {
  loading.value = true
  try {
    stats.value = await callRecordApi.dashboard()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载主页统计失败')
  } finally {
    loading.value = false
  }
}

function openScript(scriptId: number) {
  router.push({ path: '/bot/botview', query: { openWordsId: String(scriptId), tab: 'flow' } })
}

onMounted(loadData)
</script>

<style scoped>
.head-btns { display: flex; gap: 8px; flex-wrap: wrap; }
.kpi-box {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.kpi-lbl {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
  font-size: 12px;
  color: var(--app-text-muted);
}
.kpi-val { font-size: 24px; font-weight: 700; }
.kpi-sub { font-size: 12px; color: var(--app-text-secondary); }
.charts-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 16px;
}
.panel-box {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.panel-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.panel-head h2 { margin: 0; font-size: 15px; font-weight: 600; }
.intent-bars { display: flex; flex-direction: column; gap: 10px; }
.intent-top { display: flex; justify-content: space-between; font-size: 13px; margin-bottom: 4px; }
.chart-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.chart-legend .dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-right: 4px;
}
.chart-legend .dot.primary { background: var(--app-primary); }
.chart-legend .dot.success { background: var(--app-success); }
.mobile-task-list { display: flex; flex-direction: column; gap: 8px; }
.mobile-task-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.mt-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.mt-sub { font-size: 12px; color: var(--app-text-secondary); }
@media (max-width: 767px) {
  .mob-touch { min-height: 40px; }
}
</style>
