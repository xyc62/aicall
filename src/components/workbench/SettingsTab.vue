<template>
  <div class="set-split">
    <aside class="app-card set-nav">
      <button type="button" class="nav-btn" :class="{ active: sub === 'general' }" @click="sub = 'general'">通用设置</button>
      <button type="button" class="nav-btn" :class="{ active: sub === 'asr' }" @click="sub = 'asr'">语音识别</button>
      <button type="button" class="nav-btn" :class="{ active: sub === 'learn' }" @click="sub = 'learn'">问题学习</button>
    </aside>

    <div class="app-card set-main">
      <!-- 通用设置 -->
      <template v-if="sub === 'general'">
        <section class="sec-box">
          <h3>1 · Bot 基础信息</h3>
          <div class="grid-2">
            <div><label class="lbl">话术名称</label><el-input v-model="script.name" /></div>
            <div>
              <label class="lbl">所属行业</label>
              <el-select v-model="script.industry" style="width: 100%">
                <el-option v-for="i in Object.keys(INDUSTRIES)" :key="i" :label="i" :value="i" />
              </el-select>
            </div>
          </div>
          <div><label class="lbl">话术描述</label><el-input v-model="script.desc" type="textarea" :rows="2" /></div>
        </section>

        <section class="sec-box">
          <h3>2 · Bot 对话时序策略</h3>
          <div class="grid-2">
            <div><label class="lbl">发起呼叫超时（秒）</label><el-input-number v-model="S.callTimeout" :min="15" :max="120" style="width: 100%" /></div>
            <div><label class="lbl">客户不回答间隔（秒）</label><el-input-number v-model="S.silenceInterval" :min="3" :max="20" style="width: 100%" /></div>
            <div><label class="lbl">外呼最大通话时长（分钟）</label><el-input-number v-model="S.maxCallMin" :min="1" :max="30" style="width: 100%" /></div>
            <div><label class="lbl">转人工超时等待（秒）</label><el-input-number v-model="S.transferTimeout" :min="0" :max="60" style="width: 100%" /></div>
          </div>
          <div class="chk-row">
            <el-checkbox :model-value="S.cacheAccel === 'on'" @change="onCacheAccelChange">话术缓存加速</el-checkbox>
            <el-checkbox v-model="S.assistantHangup">助手检测后挂机</el-checkbox>
            <el-checkbox v-model="S.enhancedDetect">增强检测</el-checkbox>
          </div>
        </section>

        <section class="sec-box">
          <h3>3 · 通话背景音（FreeSWITCH）</h3>
          <div class="grid-2">
            <div>
              <label class="lbl">背景音色</label>
              <el-select v-model="S.backVoice" style="width: 100%">
                <el-option label="办公室轻度环境音（FreeSWITCH）" value="办公室轻度环境音（FreeSWITCH）" />
                <el-option label="呼叫中心标准底噪" value="呼叫中心标准底噪" />
                <el-option label="无背景音" value="无背景音" />
              </el-select>
            </div>
            <div>
              <label class="lbl">背景音音量</label>
              <el-radio-group v-model="S.backVolume" size="small">
                <el-radio-button v-for="v in [-2, -1, 0, 1, 2]" :key="v" :value="v">{{ v > 0 ? `+${v}` : v }}</el-radio-button>
              </el-radio-group>
            </div>
          </div>
        </section>

        <div><el-button type="primary" @click="save('通用设置已保存')">保存设置</el-button></div>
      </template>

      <!-- 语音识别 -->
      <template v-else-if="sub === 'asr'">
        <section class="sec-box">
          <h3>1 · ASR 语音识别配置</h3>
          <div class="grid-2">
            <div>
              <label class="lbl">全局 Bot 反应速度</label>
              <el-select v-model="S.globalSpeed" style="width: 100%">
                <el-option v-for="sp in RESPONSE_SPEEDS" :key="sp.value" :label="sp.label" :value="sp.value" />
              </el-select>
            </div>
            <div>
              <label class="lbl">机器人说第几句开启 ASR</label>
              <el-select v-model="S.asrStartSentence" style="width: 100%">
                <el-option :value="1" label="第一句" />
                <el-option :value="2" label="第二句" />
                <el-option :value="3" label="第三句" />
                <el-option :value="0" label="永不" />
              </el-select>
            </div>
            <div>
              <label class="lbl">关键字匹配模式</label>
              <el-select v-model="S.keywordMode" style="width: 100%">
                <el-option label="中文模式" value="zh" />
                <el-option label="英文模式" value="en" />
              </el-select>
            </div>
            <div>
              <label class="lbl">噪音降噪等级（0-5）</label>
              <el-input-number v-model="S.denoiseLevel" :min="0" :max="5" style="width: 100%" />
            </div>
          </div>
          <div class="chk-row">
            <el-checkbox v-model="S.neuralDenoise">高级神经网络降噪</el-checkbox>
            <el-checkbox :model-value="S.tvHangup === 'on'" @change="onTvHangupChange">检测背景电视音直接挂机</el-checkbox>
          </div>
          <div>
            <label class="lbl">专属热词库（{{ S.hotwords.length }} / 256）</label>
            <div class="hotword-wrap">
              <el-tag v-for="(w, i) in S.hotwords" :key="w" closable @close="S.hotwords.splice(i, 1)">{{ w }}</el-tag>
              <el-input
                v-model="newHotword"
                size="small"
                placeholder="回车添加热词"
                style="width: 130px"
                @keyup.enter="addHotword"
              />
            </div>
          </div>
        </section>

        <section class="sec-box">
          <h3>2 · 专业版打断策略</h3>
          <el-checkbox v-model="S.waitUserFirst">接通后等待用户先说话后再开场</el-checkbox>
          <div style="display: flex; align-items: center; gap: 10px">
            <span class="lbl" style="margin: 0">肯定分支打断</span>
            <el-select v-model="S.acceptInterrupt" style="width: 160px">
              <el-option label="可打断" value="allow" />
              <el-option label="不可打断" value="deny" />
            </el-select>
          </div>
        </section>

        <div><el-button type="primary" @click="save('语音识别与打断策略已保存')">保存设置</el-button></div>
      </template>

      <!-- 问题学习 -->
      <template v-else>
        <div class="learn-head">
          <h3 style="margin: 0">待学习客户问句</h3>
          <InfoTip text="自动沉淀通话中未命中主流程及知识库的高频客户问法，可一键归类至知识库。" />
        </div>
        <el-table :data="learnItems" stripe style="width: 100%">
          <el-table-column prop="text" label="待学习问句" min-width="240" />
          <el-table-column prop="source" label="来源任务" width="180" />
          <el-table-column prop="time" label="记录时间" width="150" />
          <el-table-column label="状态" width="90">
            <template #default><el-tag type="warning" size="small">待学习</el-tag></template>
          </el-table-column>
          <el-table-column label="操作" width="120">
            <template #default="{ row }">
              <el-button size="small" type="primary" plain @click="ElMessage.success(`「${row.text}」已转入知识库草稿`)">
                加入知识库
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { INDUSTRIES, RESPONSE_SPEEDS } from '@/data/seed'
import { useAiCallStore } from '@/stores/aicall'
import InfoTip from '@/components/InfoTip.vue'

const props = defineProps<{ scriptId: number }>()
const aiStore = useAiCallStore()
const sub = ref<'general' | 'asr' | 'learn'>('general')
const newHotword = ref('')

const script = computed(() => aiStore.getScriptById(props.scriptId))
const S = computed(() => aiStore.scriptSettings)

const learnItems = [
  { text: '你们这个强基计划和综合评价有什么区别', source: '华东高三春季升学邀约', time: '2026-12-14 16:40' },
  { text: '艺考生文化课冲刺班什么时候开课', source: '华东高三春季升学邀约', time: '2026-12-14 15:18' }
]

function onCacheAccelChange(val: string | number | boolean) {
  S.value.cacheAccel = val ? 'on' : 'off'
}

function onTvHangupChange(val: string | number | boolean) {
  S.value.tvHangup = val ? 'on' : 'off'
}

function addHotword() {
  const val = newHotword.value.trim()
  if (!val) return
  if (!S.value.hotwords.includes(val)) S.value.hotwords.push(val)
  newHotword.value = ''
}

function save(msg: string) {
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(msg)
}
</script>

<style scoped>
.set-split {
  display: grid;
  grid-template-columns: 196px minmax(0, 1fr);
  gap: 16px;
  padding: 16px;
  align-items: start;
}
.set-nav {
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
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
.set-main {
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.sec-box {
  padding: 14px;
  border-radius: 10px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.sec-box h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 700;
}
.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.lbl {
  display: block;
  font-size: 12px;
  color: var(--app-text-secondary);
  margin-bottom: 5px;
}
.chk-row,
.hotword-wrap,
.learn-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
@media (max-width: 900px) {
  .set-split { grid-template-columns: 1fr; padding: 12px; }
  .set-nav { flex-direction: row; overflow-x: auto; }
  .nav-btn { width: auto; white-space: nowrap; }
  .grid-2 { grid-template-columns: 1fr; }
}
</style>
