<template>
  <div class="page-wrap" v-loading="loading">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">通话统计</h1>
        <InfoTip text="基于真实入库通话记录实时聚合近 7 日外呼总量、接通率、平均通话时长与 A/B 类高意向转化漏斗。" />
      </div>
      <div class="header-ops">
        <el-button class="mob-touch" @click="loadData">刷新数据</el-button>
        <el-button class="mob-touch" type="primary" plain @click="exportCsv">导出通话明细</el-button>
      </div>
    </div>

    <div class="kpi-grid">
      <div class="app-card kpi-box">
        <span class="kpi-lbl">近 7 日总通话</span>
        <strong class="kpi-val tabular">{{ stats.kpi.sevenDayTotal }}</strong>
      </div>
      <div class="app-card kpi-box">
        <span class="kpi-lbl">今日呼叫 / 接通</span>
        <strong class="kpi-val tabular">{{ stats.kpi.todayTotal }} / {{ stats.kpi.todayConnected }}</strong>
      </div>
      <div class="app-card kpi-box">
        <span class="kpi-lbl">今日接通率</span>
        <strong class="kpi-val tabular" style="color: var(--app-primary)">{{ stats.kpi.todayConnectRate }}%</strong>
      </div>
      <div class="app-card kpi-box">
        <span class="kpi-lbl">今日 A/B 高意向</span>
        <strong class="kpi-val tabular" style="color: var(--app-success)">{{ stats.kpi.todayIntentAB }}</strong>
      </div>
    </div>

    <div class="app-card panel-box">
      <div class="panel-head">
        <h2>近 7 日按日通话明细</h2>
      </div>
      <el-table v-if="!appStore.isMobile" :data="[...stats.trend].reverse()" stripe style="width: 100%">
        <el-table-column prop="date" label="统计日期" width="140" class-name="tabular" />
        <el-table-column prop="total" label="通话总量" width="110" class-name="tabular" />
        <el-table-column prop="connected" label="接通量" width="110" class-name="tabular" />
        <el-table-column label="接通率" width="110" class-name="tabular">
          <template #default="{ row }">{{ row.connectRate }}%</template>
        </el-table-column>
        <el-table-column label="平均通话时长" width="130" class-name="tabular">
          <template #default="{ row }">{{ row.avgDurationSec }} 秒</template>
        </el-table-column>
        <el-table-column label="A/B 类意向" min-width="120" class-name="tabular">
          <template #default="{ row }">
            <strong style="color: var(--app-success)">{{ row.intentAB }}</strong>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in [...stats.trend].reverse()" :key="row.date" class="mobile-item">
          <div class="m-top">
            <strong class="tabular">{{ row.date }}</strong>
            <el-tag size="small" type="success">A/B 意向 {{ row.intentAB }}</el-tag>
          </div>
          <div class="m-sub tabular">总量 {{ row.total }} · 接通 {{ row.connected }} ({{ row.connectRate }}%) · 均长 {{ row.avgDurationSec }}s</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { callRecordApi, type DashboardStatsResponse } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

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

async function loadData() {
  loading.value = true
  try {
    stats.value = await callRecordApi.dashboard()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载通话统计失败')
  } finally {
    loading.value = false
  }
}

function exportCsv() {
  const a = document.createElement('a')
  a.href = callRecordApi.exportUrl()
  a.download = 'call-records.csv'
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
}

onMounted(loadData)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; }
.kpi-box { padding: 14px; display: flex; flex-direction: column; gap: 6px; }
.kpi-lbl { font-size: 12px; color: var(--app-text-muted); }
.kpi-val { font-size: 22px; font-weight: 700; }
.panel-box { padding: 16px; display: flex; flex-direction: column; gap: 12px; }
.panel-head h2 { margin: 0; font-size: 15px; font-weight: 600; }
.mobile-list { display: flex; flex-direction: column; gap: 8px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 4px; }
.m-top { display: flex; justify-content: space-between; align-items: center; }
.m-sub { font-size: 12px; color: var(--app-text-secondary); }
@media (max-width: 767px) {
  .mob-touch { min-height: 40px; }
}
</style>
