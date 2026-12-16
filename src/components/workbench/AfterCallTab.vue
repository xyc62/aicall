<template>
  <div class="page-wrap" style="max-width: 980px">
    <div class="page-header">
      <div class="page-title-row">
        <h2 style="margin: 0; font-size: 16px; font-weight: 700">意向等级判定规则</h2>
        <InfoTip text="按从上到下顺序短路匹配，命中第一条规则即停止；所有规则均不满足时使用下方默认兜底意向等级。" />
      </div>
      <div class="btn-row">
        <el-button size="small" @click="restoreDefaultRules">恢复默认规则</el-button>
        <el-button size="small" type="primary" @click="addRule">+ 添加规则</el-button>
      </div>
    </div>

    <div class="app-card fallback-bar">
      <span>兜底意向等级（全部规则未命中时生效）</span>
      <el-select
        v-model="aiStore.scriptSettings.defaultGrade"
        style="width: 200px"
        @change="onFallbackChange"
      >
        <el-option v-for="g in GRADES" :key="g" :label="g" :value="g" />
      </el-select>
    </div>

    <div class="rule-list">
      <div v-for="(r, idx) in aiStore.afterCallRules" :key="r.id" class="app-card rule-card">
        <div class="rule-left">
          <el-tag type="info" size="small" class="tabular">#{{ idx + 1 }}</el-tag>
          <el-tag :type="gradeTagType(r.grade)" size="small">{{ r.grade }}</el-tag>
          <div class="cond-wrap">
            <template v-for="(c, ci) in r.conditions" :key="ci">
              <span v-if="ci > 0" class="and-sep">且</span>
              <el-tag type="info" effect="plain" size="small">{{ c.field }} {{ c.op }} {{ c.value }}</el-tag>
            </template>
          </div>
        </div>
        <div class="rule-right">
          <span class="hit-text tabular">命中 {{ r.hits }} 次</span>
          <el-button size="small" :disabled="idx === 0" @click="moveRule(idx, -1)">↑</el-button>
          <el-button size="small" :disabled="idx === aiStore.afterCallRules.length - 1" @click="moveRule(idx, 1)">↓</el-button>
          <el-button size="small" type="primary" plain @click="openEdit(r)">编辑</el-button>
          <el-button size="small" type="danger" plain @click="deleteRule(r.id)">删除</el-button>
        </div>
      </div>
    </div>

    <el-dialog
      :model-value="draft !== null"
      title="配置意向判定规则"
      width="min(580px, 94vw)"
      destroy-on-close
      @close="draft = null"
    >
      <div v-if="draft" class="dlg-body">
        <el-form label-position="top">
          <el-form-item label="命中后设置意向等级">
            <el-select v-model="draft.grade" style="width: 100%">
              <el-option v-for="g in GRADES" :key="g" :label="g" :value="g" />
            </el-select>
          </el-form-item>
          <el-form-item label="同时满足下列条件（AND 组合）">
            <div class="cond-editor">
              <div v-for="(c, i) in draft.conditions" :key="i" class="cond-row">
                <el-select v-model="c.field">
                  <el-option v-for="f in RULE_FIELDS" :key="f" :label="f" :value="f" />
                </el-select>
                <el-select v-model="c.op">
                  <el-option v-for="op in RULE_OPERATORS" :key="op" :label="op" :value="op" />
                </el-select>
                <el-input v-model="c.value" />
                <el-button v-if="draft.conditions.length > 1" type="danger" text @click="draft.conditions.splice(i, 1)">删</el-button>
              </div>
              <el-button size="small" type="primary" plain @click="draft.conditions.push({ field: '对话轮次', op: '>=', value: '2' })">
                + 添加条件
              </el-button>
            </div>
          </el-form-item>
        </el-form>
      </div>
      <template #footer>
        <el-button @click="draft = null">取消</el-button>
        <el-button type="primary" @click="saveRule">确认</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { createInitialAfterCallRules, GRADES, RULE_FIELDS, RULE_OPERATORS } from '@/data/seed'
import { useAiCallStore } from '@/stores/aicall'
import InfoTip from '@/components/InfoTip.vue'
import type { AfterCallRule } from '@/types/domain'

const props = defineProps<{ scriptId: number }>()
const aiStore = useAiCallStore()
const draft = ref<AfterCallRule | null>(null)

function gradeTagType(grade: string) {
  if (grade.startsWith('A')) return 'success'
  if (grade.startsWith('B')) return 'primary'
  if (grade.startsWith('D') || grade.startsWith('F')) return 'danger'
  return 'warning'
}

function onFallbackChange() {
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('兜底意向等级已更新')
}

function restoreDefaultRules() {
  aiStore.afterCallRules = createInitialAfterCallRules()
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('已恢复系统默认意向判定规则')
}

function addRule() {
  const maxId = aiStore.afterCallRules.reduce((m, r) => Math.max(m, r.id), 0)
  draft.value = {
    id: maxId + 1,
    grade: 'B类(一般)',
    hits: 0,
    conditions: [{ field: '通话时长', op: '>=', value: '30' }]
  }
}

function openEdit(r: AfterCallRule) {
  draft.value = JSON.parse(JSON.stringify(r))
}

function moveRule(idx: number, dir: -1 | 1) {
  const t = idx + dir
  if (t < 0 || t >= aiStore.afterCallRules.length) return
  const arr = aiStore.afterCallRules
  ;[arr[idx], arr[t]] = [arr[t], arr[idx]]
  aiStore.markScriptNeedsReload(props.scriptId)
}

function deleteRule(id: number) {
  aiStore.afterCallRules = aiStore.afterCallRules.filter(r => r.id !== id)
  aiStore.markScriptNeedsReload(props.scriptId)
}

function saveRule() {
  if (!draft.value) return
  const idx = aiStore.afterCallRules.findIndex(r => r.id === draft.value!.id)
  if (idx !== -1) {
    aiStore.afterCallRules[idx] = draft.value
  } else {
    aiStore.afterCallRules.push(draft.value)
  }
  draft.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('意向规则已更新')
}
</script>

<style scoped>
.btn-row { display: flex; gap: 8px; flex-wrap: wrap; }
.fallback-bar {
  padding: 12px 16px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 13px;
  font-weight: 500;
}
.rule-list { display: flex; flex-direction: column; gap: 10px; }
.rule-card {
  padding: 14px 16px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.rule-left,
.rule-right,
.cond-wrap {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.and-sep {
  color: var(--app-primary);
  font-weight: 700;
  font-size: 12px;
}
.hit-text {
  font-size: 12px;
  color: var(--app-text-muted);
}
.cond-editor {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.cond-row {
  display: grid;
  grid-template-columns: 1.2fr 0.9fr 1.1fr auto;
  gap: 6px;
}
@media (max-width: 767px) {
  .cond-row { grid-template-columns: 1fr; }
}
</style>
