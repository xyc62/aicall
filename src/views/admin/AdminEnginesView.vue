<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">AI 引擎与全局配置</h1>
        <InfoTip text="所有密钥均经 AES-256-GCM 加密存储，接口只返回脱敏掩码 ********；修改服务地址后体检须重新填写密钥，保存后自动热同步至语音执行面。" />
      </div>
      <div class="header-actions">
        <el-button @click="loadAll" :loading="loading">刷新配置</el-button>
        <el-button v-if="canProbe" type="success" plain :loading="probing" @click="runProbe">连通体检</el-button>
        <el-button type="primary" :loading="saving" @click="saveCurrent">保存当前分节</el-button>
      </div>
    </div>

    <div v-if="probeResult" class="probe-banner" :class="probeResult.ok ? 'ok' : 'err'">
      <strong>{{ probeResult.ok ? '体检通过' : '体检未通过' }}：</strong>
      <span>{{ probeResult.detail }}</span>
    </div>

    <div class="app-card cfg-card" v-loading="loading">
      <el-form label-position="top">
        <el-tabs v-model="activeTab" @tab-change="probeResult = null">
          <el-tab-pane label="ASR 语音识别" name="asr">
            <div class="cfg-grid">
              <el-form-item label="识别引擎">
                <el-select v-model="drafts.asr.provider" style="width: 100%">
                  <el-option label="阿里云 NLS (aliyun)" value="aliyun" />
                  <el-option label="腾讯云 ASR (tencent)" value="tencent" />
                  <el-option label="本地 SenseVoice (sensevoice)" value="sensevoice" />
                  <el-option label="本地 FireRed (firered)" value="firered" />
                </el-select>
              </el-form-item>
              <el-form-item label="采样率 (Hz)">
                <el-input-number v-model="drafts.asr.sampleRate" :step="8000" :min="8000" :max="16000" style="width: 100%" />
              </el-form-item>

              <template v-if="drafts.asr.provider === 'aliyun'">
                <el-form-item label="阿里云 NLS 地址">
                  <el-input v-model="drafts.asr.aliyunNlsUrl" placeholder="wss://nls-gateway-cn-shanghai.aliyuncs.com/ws/v1" />
                </el-form-item>
                <el-form-item label="阿里云 AppKey">
                  <el-input v-model="drafts.asr.aliyunAppKey" />
                </el-form-item>
                <el-form-item label="AccessKeyId（24h 自动续期，加密存储）">
                  <el-input v-model="drafts.asr.aliyunAccessKeyId" type="password" show-password placeholder="推荐填写 AK/SK 自动换 Token" />
                </el-form-item>
                <el-form-item label="AccessKeySecret（加密存储）">
                  <el-input v-model="drafts.asr.aliyunAccessKeySecret" type="password" show-password placeholder="留空或保持 ********" />
                </el-form-item>
                <el-form-item label="静态 NLS Token（未填 AK/SK 时生效）">
                  <el-input v-model="drafts.asr.aliyunNlsToken" type="password" show-password placeholder="留空或保持 ********" />
                </el-form-item>
              </template>

              <template v-else-if="drafts.asr.provider === 'tencent'">
                <el-form-item label="腾讯云 AppId">
                  <el-input v-model="drafts.asr.tencentAppId" placeholder="如 1300000001" />
                </el-form-item>
                <el-form-item label="识别引擎模型">
                  <el-select v-model="drafts.asr.tencentEngine" style="width: 100%" allow-create filterable>
                    <el-option label="8k 中文大模型 (8k_zh_large)" value="8k_zh_large" />
                    <el-option label="8k 中文通用 (8k_zh)" value="8k_zh" />
                  </el-select>
                </el-form-item>
                <el-form-item label="腾讯云 SecretId（加密存储）">
                  <el-input v-model="drafts.asr.tencentSecretId" type="password" show-password />
                </el-form-item>
                <el-form-item label="腾讯云 SecretKey（加密存储）">
                  <el-input v-model="drafts.asr.tencentSecretKey" type="password" show-password />
                </el-form-item>
                <el-form-item label="识别热词（逗号分隔）">
                  <el-input v-model="drafts.asr.hotwords" placeholder="如 学费,高三,升学规划" />
                </el-form-item>
              </template>

              <el-form-item v-else-if="drafts.asr.provider === 'sensevoice'" label="SenseVoice 内网地址">
                <el-input v-model="drafts.asr.sensevoiceUrl" placeholder="http://127.0.0.1:8200" />
              </el-form-item>

              <el-form-item v-else-if="drafts.asr.provider === 'firered'" label="FireRed 内网地址">
                <el-input v-model="drafts.asr.fireredUrl" placeholder="http://127.0.0.1:8210" />
              </el-form-item>

              <el-form-item label="VAD 能量门限">
                <el-input-number v-model="drafts.asr.vadEnergyThreshold" :min="50" :max="4000" style="width: 100%" />
              </el-form-item>
              <el-form-item label="断句静音阈值 (ms)">
                <el-input-number v-model="drafts.asr.vadSilenceMs" :min="200" :max="3000" style="width: 100%" />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="TTS 与克隆引擎" name="tts">
            <div class="cfg-grid">
              <el-form-item label="合成引擎">
                <el-select v-model="drafts.tts.provider" style="width: 100%">
                  <el-option label="阿里云 NLS" value="aliyun" />
                  <el-option label="千问 CosyVoice" value="qianwen" />
                </el-select>
              </el-form-item>
              <el-form-item label="默认系统音色">
                <el-input v-model="drafts.tts.defaultVoice" />
              </el-form-item>
              <el-form-item label="克隆引擎">
                <el-select v-model="drafts.tts.cloneEngine" style="width: 100%">
                  <el-option label="千问云端复刻 (qianwen)" value="qianwen" />
                  <el-option label="本地 Breeze 引擎 (local)" value="local" />
                </el-select>
              </el-form-item>
              <el-form-item label="千问 API Key（加密存储）">
                <el-input v-model="drafts.tts.qianwenApiKey" type="password" show-password />
              </el-form-item>
              <el-form-item label="千问接口地址">
                <el-input v-model="drafts.tts.qianwenBaseUrl" placeholder="https://dashscope.aliyuncs.com/api/v1" />
              </el-form-item>
              <el-form-item label="千问模型">
                <el-select v-model="drafts.tts.qianwenModel" style="width: 100%" allow-create filterable>
                  <el-option label="cosyvoice-v2（系统音色推荐）" value="cosyvoice-v2" />
                  <el-option label="cosyvoice-v3" value="cosyvoice-v3" />
                  <el-option label="cosyvoice-v3-plus" value="cosyvoice-v3-plus" />
                </el-select>
              </el-form-item>
              <el-form-item label="本地 Breeze 地址">
                <el-input v-model="drafts.tts.breezeUrl" placeholder="http://127.0.0.1:8300" />
              </el-form-item>
              <el-form-item label="克隆异常顶播音色">
                <el-input v-model="drafts.tts.cloneFallbackVoice" />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="LLM 大模型" name="llm">
            <div class="cfg-grid">
              <el-form-item label="OpenAI 兼容接口地址">
                <el-input v-model="drafts.llm.baseUrl" placeholder="https://api.deepseek.com/v1" />
              </el-form-item>
              <el-form-item label="API Key（加密存储）">
                <el-input v-model="drafts.llm.apiKey" type="password" show-password />
              </el-form-item>
              <el-form-item label="主对话模型">
                <el-input v-model="drafts.llm.model" />
              </el-form-item>
              <el-form-item label="意图路由专用模型">
                <el-input v-model="drafts.llm.routerModel" />
              </el-form-item>
              <el-form-item label="首句超时 (秒)">
                <el-input-number v-model="drafts.llm.firstSentenceTimeoutSec" :step="0.5" :min="0.5" :max="15" style="width: 100%" />
              </el-form-item>
              <el-form-item label="关闭思考链（推荐开启）">
                <el-switch v-model="drafts.llm.disableThinking" />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="BGE 语义服务" name="bge">
            <div class="cfg-grid">
              <el-form-item label="启用语义向量召回">
                <el-switch v-model="drafts.bge.enabled" />
              </el-form-item>
              <el-form-item label="BGE 服务地址">
                <el-input v-model="drafts.bge.url" placeholder="http://127.0.0.1:8100" />
              </el-form-item>
              <el-form-item label="X-API-Key（加密存储）">
                <el-input v-model="drafts.bge.apiKey" type="password" show-password />
              </el-form-item>
              <el-form-item label="直答阈值 (direct)">
                <el-input-number v-model="drafts.bge.directThreshold" :step="0.02" :min="0.5" :max="0.98" style="width: 100%" />
              </el-form-item>
              <el-form-item label="最小领先差值 (margin ≥ 0.06)">
                <el-input-number v-model="drafts.bge.margin" :step="0.01" :min="0.03" :max="0.3" style="width: 100%" />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="赤兔 CTI 与转接" name="cti">
            <div class="cti-section-head">
              <div class="cti-section-title">
                <span>CRM / 开放接口 (HTTP)</span>
                <InfoTip text="用于坐席已在 CRM 登录时的外呼发起 (/open/cti/dial) 与人工转接 (/open/cti/transfer)，自动使用 AES-256-CBC + HMAC-SHA256 签名。" />
              </div>
            </div>
            <div class="cfg-grid">
              <el-form-item label="启用赤兔 CTI 开放接口">
                <el-switch v-model="drafts.cti.enabled" />
              </el-form-item>
              <el-form-item label="赤兔 / CRM 开放接口地址">
                <el-input v-model="drafts.cti.baseUrl" placeholder="https://crm.example.com" />
              </el-form-item>
              <el-form-item label="CTI API Key（加密存储）">
                <el-input v-model="drafts.cti.apiKey" type="password" show-password />
              </el-form-item>
              <el-form-item label="CTI API Secret（加密存储）">
                <el-input v-model="drafts.cti.apiSecret" type="password" show-password />
              </el-form-item>
              <el-form-item label="外呼发起路径 (dialPath)">
                <el-input v-model="drafts.cti.dialPath" placeholder="/open/cti/dial" />
              </el-form-item>
              <el-form-item label="转接接口路径 (transferPath)">
                <el-input v-model="drafts.cti.transferPath" placeholder="/open/cti/transfer" />
              </el-form-item>
              <el-form-item label="默认转接目标">
                <el-input v-model="drafts.cti.defaultTransferTarget" placeholder="坐席号或 11 位手机号" />
              </el-form-item>
              <el-form-item label="转接后自动挂本腿">
                <el-switch v-model="drafts.cti.hangupAfterTransfer" />
              </el-form-item>
            </div>

            <div class="cti-divider" />

            <div class="cti-section-head">
              <div class="cti-section-title">
                <span>赤兔原生 CTI WebSocket (:8097)</span>
                <InfoTip text="双模式无冲突接入：① 监控代挂断模式（推荐，适配 CRM 已登录坐席）：登录 1 个独立监控坐席 B，订阅 588 事件并用 203 远程挂断，不顶 CRM；② 独立 AI 坐席直连模式：使用未登 CRM 的专用 AI 坐席直发 200 外呼、203 挂断、215 转接。遇到 4500/33/34 顶号冲突时自动停止重连。" />
              </div>
              <div class="cti-status-strip">
                <el-tag
                  size="small"
                  :type="ctiNativeConflict ? 'danger' : (ctiNativeWarning ? 'warning' : (ctiStatus?.loggedInCount ? 'success' : 'info'))"
                >
                  {{ ctiNativeConflict ? '存在顶号冲突' : (ctiNativeWarning ? '连接异常' : (ctiStatus?.enabled ? `在线 ${ctiStatus.loggedInCount} 路` : '未启用')) }}
                </el-tag>
                <el-button class="cti-refresh-btn" size="small" text @click="refreshCtiStatus">刷新状态</el-button>
              </div>
            </div>

            <div v-if="ctiNativeConflict || ctiNativeWarning" class="probe-banner err" style="margin-bottom: 10px">
              {{ ctiNativeConflict || ctiNativeWarning }}
            </div>

            <div class="cfg-grid">
              <el-form-item label="启用原生 CTI WebSocket">
                <el-switch v-model="drafts.cti.nativeWsEnabled" />
              </el-form-item>
              <el-form-item label="接入模式">
                <el-select v-model="drafts.cti.nativeWsMode" style="width: 100%" placeholder="选择接入模式">
                  <el-option label="监控代挂断（推荐 · 不顶 CRM）" value="monitor_hangup" />
                  <el-option label="独立 AI 坐席直连（拨号/挂断/转接）" value="dedicated_ai" />
                </el-select>
              </el-form-item>
              <el-form-item label="原生 CTI WS 地址">
                <el-input v-model="drafts.cti.nativeWsUrl" placeholder="ws://10.0.0.10:8097/websocket" />
              </el-form-item>
              <el-form-item label="资源组编号 (cti-tenant-id)">
                <el-input v-model="drafts.cti.nativeTenantId" placeholder="留空自动从坐席号前缀解析，如 10004" />
              </el-form-item>
              <el-form-item v-if="(drafts.cti.nativeWsMode || 'monitor_hangup') === 'monitor_hangup'" label="独立监控坐席号 (坐席 B)">
                <el-input v-model="drafts.cti.monitorSeatDn" placeholder="不可与 CRM 坐席重复，如 10004_9900" />
              </el-form-item>
              <el-form-item v-if="(drafts.cti.nativeWsMode || 'monitor_hangup') === 'monitor_hangup'" label="监控分机号（选填）">
                <el-input v-model="drafts.cti.monitorExtension" placeholder="留空自动取坐席号后缀，如 9900" />
              </el-form-item>
              <el-form-item v-if="(drafts.cti.nativeWsMode || 'monitor_hangup') === 'monitor_hangup'" label="被监控 CRM 坐席（选填）">
                <el-input v-model="drafts.cti.monitorTargetSeats" placeholder="逗号分隔，留空自动监控全部已启用实线坐席" />
              </el-form-item>
              <el-form-item label="签入队列号（选填）">
                <el-input v-model="drafts.cti.nativeQueues" placeholder="逗号分隔，如 10004_8000" />
              </el-form-item>
              <el-form-item v-if="drafts.cti.nativeWsMode === 'dedicated_ai'" label="指定外呼主叫号码（选填）">
                <el-input v-model="drafts.cti.nativeCallerIdNumber" placeholder="留空使用线路默认主叫" />
              </el-form-item>
              <el-form-item v-if="drafts.cti.nativeWsMode === 'dedicated_ai'" label="原生转接模式 (isHold)">
                <el-select v-model="drafts.cti.nativeTransferIsHold" style="width: 100%">
                  <el-option label="2 · 转接成功自动挂断，失败恢复（推荐）" value="2" />
                  <el-option label="0 · 转接后立即挂断本腿" value="0" />
                  <el-option label="1 · 第三方挂断后转回坐席" value="1" />
                </el-select>
              </el-form-item>
              <el-form-item label="赤兔 6.0.x 录音查询地址 (8098)">
                <el-input v-model="drafts.cti.recordQueryBaseUrl" placeholder="留空自动从 CTI 地址推导 http://{cti.ip}:8098" />
              </el-form-item>
              <el-form-item label="赤兔录音播放基址 (8181)">
                <el-input v-model="drafts.cti.recordAudioBaseUrl" placeholder="留空自动从 CTI 地址推导 http://{cti.ip}:8181" />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="Webhook 推送" name="webhook">
            <div class="cfg-grid">
              <el-form-item label="启用出站 Webhook">
                <el-switch v-model="drafts.webhook.enabled" />
              </el-form-item>
              <el-form-item label="推送中间转写 (partial)">
                <el-switch v-model="drafts.webhook.notifyPartials" />
              </el-form-item>
              <el-form-item label="主回调 URL">
                <el-input v-model="drafts.webhook.webhookUrl" placeholder="https://your-crm.example/webhook" />
              </el-form-item>
              <el-form-item label="备用回调 URL">
                <el-input v-model="drafts.webhook.webhookUrl2" />
              </el-form-item>
              <el-form-item label="签名密钥 Auth Token（加密存储）">
                <el-input v-model="drafts.webhook.authToken" type="password" show-password />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="MCP 代理" name="mcp">
            <div class="cfg-grid">
              <el-form-item label="启用 MCP 外部控制端口">
                <el-switch v-model="drafts.mcp.enabled" />
              </el-form-item>
              <el-form-item label="监听地址">
                <el-input v-model="drafts.mcp.host" />
              </el-form-item>
              <el-form-item label="监听端口">
                <el-input-number v-model="drafts.mcp.port" :min="1024" :max="65535" style="width: 100%" />
              </el-form-item>
              <el-form-item label="MCP Bearer Token（加密存储）">
                <el-input v-model="drafts.mcp.authToken" type="password" show-password />
              </el-form-item>
            </div>
          </el-tab-pane>

          <el-tab-pane label="全局 SIP 默认" name="sip">
            <div class="cfg-grid">
              <el-form-item label="默认 SIP 服务器">
                <el-input v-model="drafts.sip.serverHost" />
              </el-form-item>
              <el-form-item label="默认 SIP 端口">
                <el-input-number v-model="drafts.sip.serverPort" :min="1" :max="65535" style="width: 100%" />
              </el-form-item>
              <el-form-item label="音频编码">
                <el-select v-model="drafts.sip.codec" style="width: 100%">
                  <el-option label="G.711 u-law (pcmu)" value="pcmu" />
                  <el-option label="G.711 A-law (pcma)" value="pcma" />
                </el-select>
              </el-form-item>
              <el-form-item label="RTP 起始端口">
                <el-input-number v-model="drafts.sip.rtpPortStart" :min="10000" :max="60000" style="width: 100%" />
              </el-form-item>
              <el-form-item label="RTP 结束端口">
                <el-input-number v-model="drafts.sip.rtpPortEnd" :min="10000" :max="65000" style="width: 100%" />
              </el-form-item>
              <el-form-item label="自动探测公网 IP">
                <el-switch v-model="drafts.sip.autoAdvertise" />
              </el-form-item>
            </div>
          </el-tab-pane>
        </el-tabs>
      </el-form>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { adminApi } from '@/api/admin'
import InfoTip from '@/components/InfoTip.vue'

type SectionKey = 'asr' | 'tts' | 'llm' | 'bge' | 'cti' | 'webhook' | 'mcp' | 'sip'
const activeTab = ref<SectionKey>('asr')
const loading = ref(false)
const saving = ref(false)
const probing = ref(false)
const probeResult = ref<{ ok: boolean; detail: string } | null>(null)
const ctiStatus = ref<Awaited<ReturnType<typeof adminApi.getCtiStatus>> | null>(null)

const ctiNativeConflict = computed(() => {
  const s = ctiStatus.value
  if (!s) return ''
  const halted = s.sessions?.find((x) => x.conflictHalted)
  return halted ? `坐席 ${halted.seatDn}：${halted.status}` : ''
})

const ctiNativeWarning = computed(() => {
  const s = ctiStatus.value
  if (!s || !s.enabled || ctiNativeConflict.value) return ''
  if (s.lastError) return s.lastError
  if (s.loggedInCount === 0 && s.sessions?.length) {
    const first = s.sessions[0]
    return `坐席 ${first.seatDn}：${first.status}`
  }
  return ''
})

const drafts = reactive<Record<SectionKey, Record<string, any>>>({
  asr: {},
  tts: {},
  llm: {},
  bge: {},
  cti: {},
  webhook: {},
  mcp: {},
  sip: {}
})

const canProbe = computed(() => ['asr', 'tts', 'llm', 'bge', 'cti'].includes(activeTab.value))

async function refreshCtiStatus() {
  try {
    ctiStatus.value = await adminApi.getCtiStatus()
  } catch {
    // ignore transient fetch errors
  }
}

async function loadAll() {
  loading.value = true
  try {
    const all = await adminApi.getAllConfigs()
    for (const key of Object.keys(drafts) as SectionKey[]) {
      if (all[key]?.values) {
        drafts[key] = { ...all[key].values }
      }
    }
    if (!drafts.cti.nativeWsMode) drafts.cti.nativeWsMode = 'monitor_hangup'
    if (!drafts.cti.nativeTransferIsHold) drafts.cti.nativeTransferIsHold = '2'
    await refreshCtiStatus()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function saveCurrent() {
  saving.value = true
  try {
    const res = await adminApi.updateConfig(activeTab.value, drafts[activeTab.value])
    drafts[activeTab.value] = { ...res.values }
    probeResult.value = null
    if (activeTab.value === 'cti') {
      await refreshCtiStatus()
      window.setTimeout(() => { void refreshCtiStatus() }, 900)
    }
    const synced = res.runtimeSync?.synced
    ElMessage.success(synced ? '配置已加密保存并热同步至语音引擎' : '配置已加密保存（语音引擎连接后将自动同步）')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function runProbe() {
  probing.value = true
  probeResult.value = null
  try {
    const target = activeTab.value === 'tts' ? 'clone' : activeTab.value
    const res = await adminApi.probeHealth(target, drafts[activeTab.value])
    probeResult.value = { ok: res.ok, detail: res.detail }
  } catch (e) {
    probeResult.value = { ok: false, detail: (e as Error).message }
  } finally {
    probing.value = false
  }
}

onMounted(loadAll)
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.cfg-card { padding: 14px 18px; }
.cfg-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 18px; padding-top: 8px; }
.probe-banner { padding: 10px 14px; border-radius: 10px; font-size: 13px; border: 1px solid var(--app-border); }
.probe-banner.ok { background: rgba(16, 185, 129, 0.12); color: var(--app-success); border-color: rgba(16, 185, 129, 0.35); }
.probe-banner.err { background: rgba(239, 68, 68, 0.1); color: var(--app-danger); border-color: rgba(239, 68, 68, 0.35); }
.cti-divider { height: 1px; background: var(--app-border); margin: 14px 0 12px; }
.cti-section-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px; }
.cti-section-title { display: flex; align-items: center; gap: 6px; font-size: 13.5px; font-weight: 600; color: var(--app-text); }
.cti-status-strip { display: flex; align-items: center; gap: 6px; }
@media (max-width: 767px) {
  .cfg-grid { grid-template-columns: 1fr; }
  .header-actions :deep(.el-button),
  .cti-refresh-btn,
  .cfg-card :deep(.el-input__wrapper),
  .cfg-card :deep(.el-select__wrapper) { min-height: 40px; }
}
</style>
