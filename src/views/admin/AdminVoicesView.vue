<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">音色克隆与预生成审核</h1>
        <InfoTip text="支持在此直接上传本地音频或麦克风录制 10~30 秒样本创建克隆音色，也可审核员工提交的样本；审核通过后即可在「音色市场」和话术「克隆」中使用。" />
      </div>
      <div class="header-actions">
        <el-button type="primary" class="header-btn" @click="uploadOpen = true">上传克隆音色</el-button>
        <el-button class="header-btn" @click="loadVoices" :loading="loading">刷新</el-button>
      </div>
    </div>

    <div class="app-card table-card">
      <el-table v-if="!appStore.isMobile" :data="voices" v-loading="loading" stripe style="width: 100%">
        <el-table-column label="音色 / 归属坐席" min-width="170">
          <template #default="{ row }">
            <strong>{{ row.displayName || row.username }}</strong>
            <span class="muted"> ({{ row.username }})</span>
          </template>
        </el-table-column>
        <el-table-column label="版本" width="76">
          <template #default="{ row }"><el-tag size="small" class="tabular">v{{ row.versionNo }}</el-tag></template>
        </el-table-column>
        <el-table-column label="复刻引擎 / 状态" min-width="150">
          <template #default="{ row }">
            <div class="prog-cell">
              <span>{{ row.providerEngine }}</span>
              <el-tag size="small" :type="providerStatusType(row.providerStatus)">
                {{ providerStatusLabel(row.providerStatus) }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="样本时长" width="90">
          <template #default="{ row }"><span class="tabular">{{ row.speechSeconds }}s</span></template>
        </el-table-column>
        <el-table-column label="审核状态" width="95">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="预生成进度" min-width="135">
          <template #default="{ row }">
            <div class="prog-cell">
              <span class="tabular">{{ row.pregenDone }} / {{ row.pregenTotal }}</span>
              <el-tag v-if="row.pregenRunning" size="small" type="warning">合成中</el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="note" label="备注" min-width="140" show-overflow-tooltip />
        <el-table-column label="操作" width="290" fixed="right">
          <template #default="{ row }">
            <el-button link type="info" size="small" @click="playVoice(row)">
              {{ row.refAudioPath ? '试听样本' : '试听' }}
            </el-button>
            <el-button v-if="row.status !== 'approved'" link type="success" size="small" :disabled="busyId === row.id" @click="review(row, 'approve')">通过</el-button>
            <el-button v-if="row.status !== 'rejected'" link type="warning" size="small" :disabled="busyId === row.id" @click="review(row, 'reject')">驳回</el-button>
            <el-button v-if="row.status === 'approved'" link type="primary" size="small" :disabled="Boolean(row.pregenRunning) || busyId === row.id" @click="triggerPregen(row)">
              {{ row.pregenRunning ? '预生成中' : '预生成' }}
            </el-button>
            <el-popconfirm
              title="确认删除该克隆音色及参考音频？"
              confirm-button-text="删除"
              cancel-button-text="取消"
              @confirm="deleteVoice(row)"
            >
              <template #reference>
                <el-button link type="danger" size="small" :disabled="busyId === row.id">删除</el-button>
              </template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list" v-loading="loading">
        <div v-for="row in voices" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong>{{ row.displayName || row.username }} · v{{ row.versionNo }}</strong>
            <el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag>
          </div>
          <div class="m-meta">
            <span>{{ row.providerEngine }} · {{ providerStatusLabel(row.providerStatus) }}</span>
            <span>时长 {{ row.speechSeconds }}s</span>
            <span>预生成 {{ row.pregenDone }}/{{ row.pregenTotal }}</span>
          </div>
          <div class="m-btns">
            <el-button class="touch-btn" plain @click="playVoice(row)">
              {{ row.refAudioPath ? '试听样本' : '试听' }}
            </el-button>
            <el-button v-if="row.status !== 'approved'" class="touch-btn" type="success" plain :disabled="busyId === row.id" @click="review(row, 'approve')">通过</el-button>
            <el-button v-if="row.status !== 'rejected'" class="touch-btn" type="warning" plain :disabled="busyId === row.id" @click="review(row, 'reject')">驳回</el-button>
            <el-button v-if="row.status === 'approved'" class="touch-btn" type="primary" plain :disabled="Boolean(row.pregenRunning) || busyId === row.id" @click="triggerPregen(row)">
              {{ row.pregenRunning ? '预生成中' : '预生成' }}
            </el-button>
            <el-popconfirm
              title="确认删除该克隆音色？"
              confirm-button-text="删除"
              cancel-button-text="取消"
              @confirm="deleteVoice(row)"
            >
              <template #reference>
                <el-button class="touch-btn" type="danger" plain :disabled="busyId === row.id">删除</el-button>
              </template>
            </el-popconfirm>
          </div>
        </div>
        <el-empty v-if="!loading && !voices.length" description="暂无克隆音色，请点击上方「上传克隆音色」" />
      </div>

      <div v-if="previewVoice" class="preview-bar">
        <span>正在试听：<strong>{{ previewVoice.displayName || previewVoice.username }} v{{ previewVoice.versionNo }}</strong></span>
        <audio :key="previewUrl" :src="previewUrl" controls autoplay class="preview-audio" @error="onPreviewError" />
        <el-button size="small" @click="previewVoice = null">关闭</el-button>
      </div>
    </div>

    <VoiceCloneUploadDialog
      v-model="uploadOpen"
      scope="admin"
      @created="onVoiceCreated"
    />
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { adminApi } from '@/api/admin'
import { appendTenantQuery } from '@/api/http'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import VoiceCloneUploadDialog from '@/components/voice/VoiceCloneUploadDialog.vue'
import type { VoiceProfileItem } from '@/types/domain'

const appStore = useAppStore()
const voices = ref<VoiceProfileItem[]>([])
const loading = ref(false)
const busyId = ref<number | null>(null)
const previewVoice = ref<VoiceProfileItem | null>(null)
const previewUrl = ref('')
const uploadOpen = ref(false)
let refreshTimer: number | null = null

function playVoice(row: VoiceProfileItem) {
  previewVoice.value = row
  // Played straight from the URL by an <audio> element, so the tenant travels as a query parameter
  previewUrl.value = appendTenantQuery(`/api/v1/admin/voices/${row.id}/preview?kind=auto&_t=${Date.now()}`)
}

function onPreviewError() {
  ElMessage.error('音色试听加载失败，请确认语音执行面在线后重试')
}

function statusType(s: string) {
  if (s === 'approved') return 'success'
  if (s === 'rejected') return 'danger'
  return 'warning'
}

function statusLabel(s: string) {
  if (s === 'approved') return '已通过'
  if (s === 'rejected') return '已驳回'
  return '待审核'
}

function providerStatusType(s: string) {
  if (s === 'ready' || s === 'ok') return 'success'
  if (s === 'local_ref') return 'primary'
  if (s === 'failed') return 'danger'
  return 'info'
}

function providerStatusLabel(s: string) {
  if (s === 'ready' || s === 'ok') return '云端复刻就绪'
  if (s === 'local_ref') return '本地参考样本'
  if (s === 'failed') return '云端注册失败'
  return '待复刻'
}

function scheduleVoiceRefresh() {
  if (refreshTimer !== null) {
    window.clearTimeout(refreshTimer)
  }
  refreshTimer = window.setTimeout(() => {
    refreshTimer = null
    void loadVoices()
  }, 1500)
}

async function loadVoices() {
  loading.value = true
  try {
    voices.value = await adminApi.listVoices()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function onVoiceCreated() {
  await loadVoices()
}

async function review(row: VoiceProfileItem, action: 'approve' | 'reject') {
  let note = '管理员审核通过'
  if (action === 'reject') {
    try {
      const { value } = await ElMessageBox.prompt(`请填写驳回「${row.displayName || row.username} v${row.versionNo}」的原因`, '驳回确认', {
        inputValue: '样本背景噪音偏大，请重新录制',
        inputValidator: v => (v && v.trim().length > 0) || '请填写驳回原因'
      })
      note = value.trim()
    } catch {
      return
    }
  }
  busyId.value = row.id
  try {
    const res = await adminApi.reviewVoice(row.id, action, note)
    ElMessage.success(action === 'approve'
      ? (res.pregen?.accepted ? '审核通过，已派发预生成任务' : '审核通过')
      : '已驳回该音色版本')
    await loadVoices()
    if (action === 'approve' && res.pregen?.accepted) {
      scheduleVoiceRefresh()
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyId.value = null
  }
}

async function triggerPregen(row: VoiceProfileItem) {
  busyId.value = row.id
  try {
    const res = await adminApi.triggerPregen(row.id)
    ElMessage.success(res.pregen?.accepted ? '已下发预生成队列' : '语音执行面未连接，请稍后重试')
    await loadVoices()
    if (res.pregen?.accepted) {
      scheduleVoiceRefresh()
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyId.value = null
  }
}

async function deleteVoice(row: VoiceProfileItem) {
  busyId.value = row.id
  try {
    await adminApi.deleteVoice(row.id)
    if (previewVoice.value?.id === row.id) {
      previewVoice.value = null
      previewUrl.value = ''
    }
    ElMessage.success(`已删除「${row.displayName || row.username} v${row.versionNo}」`)
    await loadVoices()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyId.value = null
  }
}

onMounted(loadVoices)
onBeforeUnmount(() => {
  if (refreshTimer !== null) {
    window.clearTimeout(refreshTimer)
    refreshTimer = null
  }
})
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.header-btn { min-height: 36px; }
.table-card { padding: 14px; }
.muted { color: var(--app-text-muted); font-size: 12px; }
.prog-cell { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 8px; }
.m-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.m-meta { display: flex; flex-wrap: wrap; gap: 10px; font-size: 12px; color: var(--app-text-secondary); }
.m-btns { display: flex; flex-wrap: wrap; gap: 8px; }
.touch-btn { min-height: 40px; padding: 6px 12px; }
.preview-bar {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 13px;
}
.preview-audio { flex: 1; min-width: 200px; height: 36px; }
@media (max-width: 767px) {
  .header-actions { width: 100%; }
  .header-btn { min-height: 40px; flex: 1; }
}
</style>
