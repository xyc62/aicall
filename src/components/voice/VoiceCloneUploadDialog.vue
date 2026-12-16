<template>
  <el-dialog
    :model-value="modelValue"
    title="上传 / 录制克隆音色"
    width="min(560px, 95vw)"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
    @closed="resetState"
  >
    <div class="vc-body">
      <el-form label-position="top" class="vc-form">
        <div class="vc-row-2">
          <el-form-item label="音色名称" required>
            <el-input
              v-model="displayName"
              maxlength="40"
              placeholder="如：林老师 · 亲和女声"
            />
          </el-form-item>

          <el-form-item label="克隆引擎">
            <el-select v-model="providerEngine" style="width: 100%">
              <el-option label="千问 CosyVoice" value="qianwen" />
              <el-option label="本地 Breeze" value="local" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item v-if="appStore.isAdmin" label="归属坐席 / 账号">
          <el-select
            v-model="targetUsername"
            filterable
            allow-create
            default-first-option
            placeholder="选择坐席或输入英文标识"
            style="width: 100%"
          >
            <el-option
              v-for="u in userOptions"
              :key="u.username"
              :label="`${u.displayName || u.username} (${u.username})`"
              :value="u.username"
            />
          </el-select>
        </el-form-item>

        <el-form-item>
          <template #label>
            <span class="label-with-tip">
              <span>参考音频采集方式</span>
              <InfoTip text="推荐采集 10~30 秒安静环境下的清晰朗读音频（WAV/MP3/OGG/WebM/M4A，上限 12MB）。若已在千问控制台完成复刻，可直接选「绑定云端 ID」。" />
            </span>
          </template>
          <el-radio-group v-model="acquireMode" @change="onAcquireModeChange">
            <el-radio-button value="upload">上传本地音频</el-radio-button>
            <el-radio-button value="mic">麦克风录制</el-radio-button>
            <el-radio-button value="provider_id">绑定云端 ID</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <!-- 方式 A：上传本地音频 -->
        <div v-if="acquireMode === 'upload'" class="sample-panel">
          <input
            type="file"
            accept=".wav,.mp3,.ogg,.m4a,.webm,audio/*"
            class="file-input"
            @change="onPickFile"
          />
          <div v-if="pendingFileName" class="sample-meta">
            <span>{{ pendingFileName }}</span>
            <el-tag v-if="pendingDurationSec > 0" size="small" type="success" class="tabular">
              {{ pendingDurationSec }}s
            </el-tag>
          </div>
        </div>

        <!-- 方式 B：麦克风录制 -->
        <div v-else-if="acquireMode === 'mic'" class="sample-panel">
          <div class="read-prompt">
            「您好，这里是智能顾问回访中心，本次为您同步最新的政策与服务方案，有任何疑问都可以随时告诉我。」
          </div>
          <div class="mic-bar">
            <el-button
              v-if="!isRecording"
              type="primary"
              class="touch-btn"
              @click="startMic"
            >
              开始录制
            </el-button>
            <el-button
              v-else
              type="danger"
              class="touch-btn"
              @click="stopMic"
            >
              停止录制（{{ formatSec(recordingSec) }}）
            </el-button>
            <span v-if="isRecording" class="rec-dot">采集中...</span>
            <el-tag v-else-if="pendingDurationSec > 0" size="small" type="success" class="tabular">
              已录 {{ pendingDurationSec }}s
            </el-tag>
          </div>
        </div>

        <!-- 方式 C：绑定已有云端复刻 ID 或公网样本 URL -->
        <div v-else class="sample-panel">
          <el-form-item
            :label="providerEngine === 'qianwen' ? '千问 CosyVoice 复刻音色 ID' : '本地 Breeze 音色 ID'"
            style="margin-bottom: 10px"
          >
            <el-input
              v-model="providerVoiceId"
              maxlength="128"
              :placeholder="providerEngine === 'qianwen' ? '如：cosyvoice-v2-lin01-a1b2c3d4' : '如：breeze-speaker-01'"
            />
          </el-form-item>
          <el-form-item v-if="providerEngine === 'qianwen'" style="margin-bottom: 0">
            <template #label>
              <span class="label-with-tip">
                <span>或公网参考音频 URL（在线触发千问复刻）</span>
                <InfoTip text="仅在未填写上方复刻 ID 且配置了千问 API Key 时生效，后端将调用 DashScope voice-enrollment 接口自动注册。" />
              </span>
            </template>
            <el-input
              v-model="enrollAudioUrl"
              maxlength="512"
              placeholder="https://example.com/voice-sample.wav"
            />
          </el-form-item>
        </div>

        <!-- 试听预览 -->
        <div v-if="pendingPreviewUrl" class="preview-box">
          <audio :key="pendingPreviewUrl" :src="pendingPreviewUrl" controls class="audio-el" />
        </div>

        <!-- 本地上传/录音模式下可选填公网 URL 同步注册千问 -->
        <el-collapse v-if="acquireMode !== 'provider_id' && providerEngine === 'qianwen'" class="adv-collapse">
          <el-collapse-item title="高级：同步绑定千问云端复刻 ID / 公网样本 URL" name="adv">
            <el-form-item label="已有千问复刻 ID（选填）" style="margin-bottom: 10px">
              <el-input v-model="providerVoiceId" maxlength="128" placeholder="cosyvoice-v2-..." />
            </el-form-item>
            <el-form-item label="公网参考音频 URL（选填，用于自动注册千问）" style="margin-bottom: 0">
              <el-input v-model="enrollAudioUrl" maxlength="512" placeholder="https://..." />
            </el-form-item>
          </el-collapse-item>
        </el-collapse>

        <el-form-item label="备注（选填）" style="margin-top: 10px; margin-bottom: 8px">
          <el-input v-model="note" maxlength="200" placeholder="适用场景或声音特征说明" />
        </el-form-item>

        <div v-if="appStore.isAdmin" class="approve-row">
          <el-checkbox v-model="autoApprove">提交后直接审核通过并立即可用</el-checkbox>
        </div>
      </el-form>
    </div>

    <template #footer>
      <div class="vc-footer">
        <el-button class="touch-btn" @click="emit('update:modelValue', false)">取消</el-button>
        <el-button
          type="primary"
          class="touch-btn"
          :disabled="!canSubmit || isRecording"
          :loading="submitting"
          @click="submit"
        >
          {{ appStore.isAdmin && autoApprove ? '上传并立即启用' : '提交克隆审核' }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { adminApi } from '@/api/admin'
import { botApi } from '@/api/bot'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import { BrowserWavRecorder, fileToBase64 } from '@/utils/wavRecorder'
import type { AdminUserItem } from '@/types/domain'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    scope?: 'admin' | 'bot'
  }>(),
  { scope: 'bot' }
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'created', payload: { voiceCode: string; approved: boolean }): void
}>()

const appStore = useAppStore()

const displayName = ref('')
const targetUsername = ref('')
const providerEngine = ref<'qianwen' | 'local'>('qianwen')
const acquireMode = ref<'upload' | 'mic' | 'provider_id'>('upload')
const providerVoiceId = ref('')
const enrollAudioUrl = ref('')
const note = ref('')
const autoApprove = ref(true)

const userOptions = ref<AdminUserItem[]>([])
const submitting = ref(false)
const isRecording = ref(false)
const recordingSec = ref(0)
const pendingBase64 = ref('')
const pendingFileName = ref('')
const pendingMime = ref('audio/wav')
const pendingDurationSec = ref(0)
const pendingPreviewUrl = ref('')

let recorder: BrowserWavRecorder | null = null
let recTimer: number | null = null
let recSeq = 0

const canSubmit = computed(() => {
  if (!displayName.value.trim()) return false
  if (acquireMode.value === 'provider_id') {
    return Boolean(providerVoiceId.value.trim() || enrollAudioUrl.value.trim())
  }
  return Boolean(pendingBase64.value || providerVoiceId.value.trim() || enrollAudioUrl.value.trim())
})

function formatSec(sec: number): string {
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

function clearPendingAudio() {
  if (pendingPreviewUrl.value) {
    URL.revokeObjectURL(pendingPreviewUrl.value)
    pendingPreviewUrl.value = ''
  }
  pendingBase64.value = ''
  pendingFileName.value = ''
  pendingMime.value = 'audio/wav'
  pendingDurationSec.value = 0
}

function stopRecSession() {
  recSeq++
  if (recTimer !== null) {
    window.clearInterval(recTimer)
    recTimer = null
  }
  if (recorder) {
    recorder.abort()
    recorder = null
  }
  isRecording.value = false
  recordingSec.value = 0
}

function resetState() {
  stopRecSession()
  clearPendingAudio()
  displayName.value = ''
  targetUsername.value = appStore.user?.username || ''
  providerEngine.value = 'qianwen'
  acquireMode.value = 'upload'
  providerVoiceId.value = ''
  enrollAudioUrl.value = ''
  note.value = ''
  autoApprove.value = Boolean(appStore.isAdmin)
}

function onAcquireModeChange() {
  stopRecSession()
  clearPendingAudio()
}

async function probeAudioDuration(objectUrl: string): Promise<number> {
  return new Promise(resolve => {
    const audio = new Audio()
    audio.preload = 'metadata'
    const done = (val: number) => {
      audio.src = ''
      resolve(Number.isFinite(val) && val > 0 ? Math.round(val * 10) / 10 : 0)
    }
    audio.onloadedmetadata = () => done(audio.duration)
    audio.onerror = () => done(0)
    audio.src = objectUrl
  })
}

async function onPickFile(ev: Event) {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  if (file.size > 12 * 1024 * 1024) {
    ElMessage.error('克隆参考音频文件不能超过 12MB')
    input.value = ''
    return
  }
  try {
    const b64 = await fileToBase64(file)
    clearPendingAudio()
    const objUrl = URL.createObjectURL(file)
    pendingPreviewUrl.value = objUrl
    pendingBase64.value = b64
    pendingFileName.value = file.name
    pendingMime.value = file.type || 'audio/wav'
    pendingDurationSec.value = await probeAudioDuration(objUrl)
    if (!displayName.value.trim()) {
      displayName.value = file.name.replace(/\.[^.]+$/, '').slice(0, 32)
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function startMic() {
  clearPendingAudio()
  const seq = ++recSeq
  try {
    const rec = new BrowserWavRecorder()
    await rec.start()
    if (seq !== recSeq || !props.modelValue) {
      rec.abort()
      return
    }
    recorder = rec
    isRecording.value = true
    recordingSec.value = 0
    recTimer = window.setInterval(() => {
      recordingSec.value++
      if (recordingSec.value >= 60) {
        stopMic()
      }
    }, 1000)
  } catch (e) {
    ElMessage.error((e as Error).message || '无法访问麦克风，请检查浏览器权限或改用本地音频上传')
  }
}

async function stopMic() {
  if (recTimer !== null) {
    window.clearInterval(recTimer)
    recTimer = null
  }
  isRecording.value = false
  if (!recorder) return
  const active = recorder
  recorder = null
  try {
    const res = await active.stop()
    clearPendingAudio()
    pendingBase64.value = res.base64
    pendingFileName.value = 'clone-mic-sample.wav'
    pendingMime.value = 'audio/wav'
    pendingDurationSec.value = Math.round((res.durationMs / 1000) * 10) / 10
    pendingPreviewUrl.value = res.objectUrl
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function loadUsersIfAdmin() {
  if (!appStore.isAdmin) return
  try {
    userOptions.value = await adminApi.listUsers()
  } catch {
    userOptions.value = []
  }
}

async function submit() {
  if (!canSubmit.value) {
    ElMessage.warning('请填写音色名称并提供参考音频或云端复刻 ID')
    return
  }
  submitting.value = true
  try {
    const payload = {
      username: appStore.isAdmin ? (targetUsername.value || appStore.user?.username || '') : undefined,
      displayName: displayName.value.trim(),
      providerEngine: providerEngine.value,
      source: acquireMode.value,
      audioBase64: acquireMode.value === 'provider_id' ? '' : pendingBase64.value,
      fileName: pendingFileName.value || 'reference.wav',
      mimeType: pendingMime.value || 'audio/wav',
      durationSec: pendingDurationSec.value,
      providerVoiceId: providerVoiceId.value.trim(),
      enrollAudioUrl: enrollAudioUrl.value.trim(),
      autoApprove: appStore.isAdmin ? autoApprove.value : false,
      note: note.value.trim()
    }
    const res =
      props.scope === 'admin' && appStore.isAdmin
        ? await adminApi.createVoice(payload)
        : await botApi.uploadCloneVoice(payload)

    const actualApproved = (res.voice as { status?: string })?.status === 'approved'
    if (res.enrollFailed) {
      ElMessage.warning(`本地参考样本已保存，但云端复刻注册失败（未自动通过）：${res.enrollDetail || '请检查配置'}`)
    } else {
      ElMessage.success(
        `${actualApproved ? '克隆音色已创建并启用' : '克隆音色已提交审核'}：${res.enrollDetail || '完成'}`
      )
    }
    emit('created', { voiceCode: res.voiceCode, approved: actualApproved })
    emit('update:modelValue', false)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    submitting.value = false
  }
}

watch(
  () => props.modelValue,
  open => {
    if (open) {
      targetUsername.value = appStore.user?.username || ''
      autoApprove.value = Boolean(appStore.isAdmin)
      loadUsersIfAdmin()
    } else {
      stopRecSession()
    }
  }
)

onBeforeUnmount(() => {
  stopRecSession()
  clearPendingAudio()
})
</script>

<style scoped>
.vc-body {
  display: flex;
  flex-direction: column;
}
.vc-row-2 {
  display: grid;
  grid-template-columns: 1fr 180px;
  gap: 12px;
}
.label-with-tip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.sample-panel {
  border: 1px dashed var(--el-border-color);
  border-radius: 10px;
  padding: 14px;
  background: var(--el-fill-color-lighter);
  margin-bottom: 12px;
}
.file-input {
  width: 100%;
  font-size: 13px;
}
.sample-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 8px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  word-break: break-all;
}
.read-prompt {
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-primary);
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
.mic-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.rec-dot {
  font-size: 12px;
  color: var(--el-color-danger);
  font-weight: 600;
}
.preview-box {
  margin-bottom: 12px;
}
.audio-el {
  width: 100%;
  height: 36px;
}
.adv-collapse {
  margin-top: 4px;
  border-radius: 8px;
}
.approve-row {
  margin-top: 4px;
}
.vc-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
.touch-btn {
  min-height: 36px;
}
@media (max-width: 767px) {
  .vc-row-2 {
    grid-template-columns: 1fr;
    gap: 0;
  }
  .vc-footer {
    display: grid;
    grid-template-columns: 1fr 1fr;
    width: 100%;
  }
  .touch-btn,
  .vc-footer :deep(.el-button) {
    height: 42px;
    min-height: 42px;
  }
}
</style>
