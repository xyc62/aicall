<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">系统监控与审计日志</h1>
        <InfoTip text="实时监测 Java 业务控制面与 Python 语音执行面双服务状态、已加载线路数、活跃通话与近期关键管理操作审计。" />
      </div>
      <el-button @click="loadOverview" :loading="loading">刷新状态</el-button>
    </div>

    <div v-if="overview" class="kpi-grid">
      <div class="app-card kpi-card">
        <span class="kpi-label">Java 控制面 (:8080)</span>
        <div class="kpi-val-row">
          <el-tag type="success" size="small">{{ overview.controlPlane.status }}</el-tag>
          <span class="muted">JDK {{ overview.controlPlane.javaVersion }}</span>
        </div>
      </div>

      <div class="app-card kpi-card">
        <span class="kpi-label">Python 语音执行面 (:8090)</span>
        <div class="kpi-val-row">
          <el-tag :type="overview.voiceRuntime.online ? 'success' : 'danger'" size="small">
            {{ overview.voiceRuntime.online ? 'ONLINE' : 'OFFLINE' }}
          </el-tag>
          <span class="muted">
            {{ overview.voiceRuntime.online ? `Py ${overview.voiceRuntime.pythonVersion} · SIP已注册 ${overview.voiceRuntime.registeredLines ?? 0} / 同步 ${overview.voiceRuntime.loadedLines} 线` : (overview.voiceRuntime.detail || '未连接') }}
          </span>
        </div>
      </div>

      <div class="app-card kpi-card">
        <span class="kpi-label">启用线路 / 总线路</span>
        <strong class="kpi-num tabular">{{ overview.counts.enabledLines }} / {{ overview.counts.totalLines }}</strong>
      </div>

      <div class="app-card kpi-card">
        <span class="kpi-label">活跃账号 / 待审音色</span>
        <strong class="kpi-num tabular">{{ overview.counts.activeUsers }} / {{ overview.counts.pendingVoices }}</strong>
      </div>
    </div>

    <div v-if="overview?.voiceRuntime?.online" class="app-card media-strip">
      <div class="media-item">
        <span class="kpi-label">语音引擎</span>
        <div class="kpi-val-row">
          <el-tag size="small" type="primary">ASR: {{ overview.voiceRuntime.asrProvider || 'aliyun' }}</el-tag>
          <el-tag size="small" type="success">TTS: {{ overview.voiceRuntime.ttsProvider || 'qianwen' }}</el-tag>
        </div>
      </div>
      <div class="media-item">
        <span class="kpi-label">语义检索与大模型</span>
        <div class="kpi-val-row">
          <el-tag size="small" :type="overview.voiceRuntime.bgeEnabled ? 'success' : 'info'">
            BGE: {{ overview.voiceRuntime.bgeEnabled ? (overview.voiceRuntime.bgeStatus?.circuitOpen ? '熔断中' : '已启用') : '未开启' }}
          </el-tag>
          <el-tag size="small" :type="overview.voiceRuntime.llmConfigured ? 'success' : 'info'">
            LLM: {{ overview.voiceRuntime.llmConfigured ? '已接入' : '未填密钥' }}
          </el-tag>
        </div>
      </div>
      <div class="media-item">
        <span class="kpi-label">WS 媒体流 / 活跃通话</span>
        <strong class="tabular">{{ overview.voiceRuntime.activeMediaStreams ?? 0 }} / {{ overview.voiceRuntime.activeCalls ?? 0 }}</strong>
      </div>
      <div class="media-item">
        <span class="kpi-label">双轨 WAV 录音落盘</span>
        <strong class="tabular">{{ overview.voiceRuntime.recordingsCount ?? 0 }} 份</strong>
      </div>
    </div>

    <div class="app-card audit-card" v-loading="loading">
      <div class="card-head">
        <strong>最近系统操作审计</strong>
        <span class="muted tabular">共 {{ audits.length }} 条</span>
      </div>

      <el-table v-if="!appStore.isMobile" :data="audits" stripe style="width: 100%">
        <el-table-column label="时间" width="185" class-name="tabular">
          <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column prop="operator" label="操作人" width="120" />
        <el-table-column label="动作" width="160">
          <template #default="{ row }">
            <el-tag size="small" type="info">{{ row.action }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="detail" label="详情" min-width="220" />
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in audits" :key="row.id" class="mobile-item">
          <div class="m-top">
            <el-tag size="small" type="info">{{ row.action }}</el-tag>
            <span class="muted tabular">{{ fmtTime(row.createdAt) }}</span>
          </div>
          <div class="m-detail">{{ row.operator }}：{{ row.detail }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { adminApi } from '@/api/admin'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import type { AuditLogItem, MonitorOverview } from '@/types/domain'

const appStore = useAppStore()
const loading = ref(false)
const overview = ref<MonitorOverview | null>(null)
const audits = ref<AuditLogItem[]>([])

function fmtTime(raw: string) {
  if (!raw) return '-'
  return raw.replace('T', ' ').slice(0, 19)
}

async function loadOverview() {
  loading.value = true
  try {
    const res = await adminApi.getMonitorOverview()
    overview.value = res
    audits.value = res.recentAudits || []
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

onMounted(loadOverview)
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.kpi-card { padding: 14px; display: flex; flex-direction: column; gap: 8px; }
.kpi-label { font-size: 12px; color: var(--app-text-secondary); }
.kpi-val-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.kpi-num { font-size: 20px; }
.media-strip {
  padding: 12px 14px;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
.media-item { display: flex; flex-direction: column; gap: 6px; }
.audit-card { padding: 14px; display: flex; flex-direction: column; gap: 10px; }
.card-head { display: flex; align-items: center; justify-content: space-between; }
.muted { color: var(--app-text-muted); font-size: 12px; }
.mobile-list { display: flex; flex-direction: column; gap: 8px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 10px; display: flex; flex-direction: column; gap: 6px; }
.m-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.m-detail { font-size: 13px; }
@media (max-width: 960px) { .kpi-grid, .media-strip { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 520px) { .kpi-grid, .media-strip { grid-template-columns: 1fr; } }
</style>
