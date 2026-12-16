<template>
  <el-dialog
    :model-value="visible"
    title="修改分支"
    width="min(560px, 94vw)"
    destroy-on-close
    @close="emit('close')"
  >
    <el-form v-if="draft" label-position="top" size="default">
      <div class="grid-2">
        <el-form-item label="分支名称" required>
          <el-input v-model="draft.title" />
        </el-form-item>
        <el-form-item label="分支属性" required>
          <el-select v-model="draft.attr" style="width: 100%">
            <el-option v-for="a in attrs" :key="a" :label="a" :value="a" />
          </el-select>
        </el-form-item>
      </div>

      <el-form-item label="连线目标节点">
        <el-select v-model="draft.targetNodeId" clearable :value-on-clear="null" placeholder="暂不连接目标节点" style="width: 100%">
          <el-option
            v-for="n in candidateNodes"
            :key="n.id"
            :label="`${n.name} (${n.nodeType === 301 ? '跳转节点' : '流程节点'})`"
            :value="n.id"
          />
        </el-select>
      </el-form-item>

      <el-form-item required>
        <template #label>
          <div class="kw-label-bar">
            <span>关键词（英文逗号分隔，支持正则）</span>
            <div class="kw-actions">
              <el-button size="small" @click="copyKeywords">复制全部</el-button>
              <el-button size="small" @click="draft.keys = ''">清空</el-button>
            </div>
          </div>
        </template>
        <el-input v-model="draft.keys" type="textarea" :rows="3" />
        <div class="kw-test-row">
          <el-input v-model="testText" placeholder="输入客户语句即时验证关键词命中..." clearable />
          <el-button type="primary" plain @click="runMatchTest">匹配校验</el-button>
        </div>
        <div v-if="testResult" class="kw-test-res">
          <el-tag :type="testResult.hit ? 'success' : 'danger'" size="small">
            {{ testResult.hit ? `命中规则：${testResult.rule}` : '未命中当前分支关键词' }}
          </el-tag>
        </div>
      </el-form-item>

      <el-form-item label="客户问法（回车分隔，上限 5000 字）">
        <el-input v-model="draft.ask" type="textarea" :rows="3" maxlength="5000" show-word-limit />
      </el-form-item>

      <el-form-item label="得分（质检 / 考试场景）">
        <el-input-number v-model="draft.score" :min="0" :max="100" />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="emit('close')">取消</el-button>
      <el-button type="primary" @click="handleSave">确定</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { BranchAttr, FlowBranch, FlowNodeItem } from '@/types/domain'

const props = defineProps<{
  visible: boolean
  branch: FlowBranch | null
  candidateNodes: FlowNodeItem[]
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'save', updated: FlowBranch): void
}>()

const attrs: BranchAttr[] = ['肯定', '否定', '拒绝', '默认']
const draft = ref<FlowBranch | null>(null)
const testText = ref('')
const testResult = ref<{ hit: boolean; rule?: string } | null>(null)

watch(
  () => props.branch,
  val => {
    draft.value = val ? { ...val } : null
    testText.value = ''
    testResult.value = null
  },
  { immediate: true }
)

function copyKeywords() {
  if (!draft.value) return
  if (!navigator.clipboard?.writeText) {
    ElMessage.warning('当前浏览器不支持自动复制，请手动选择复制')
    return
  }
  navigator.clipboard
    .writeText(draft.value.keys)
    .then(() => ElMessage.success('已复制全部分支关键词'))
    .catch(() => ElMessage.warning('复制失败，请手动复制'))
}

function runMatchTest() {
  if (!draft.value || !testText.value.trim()) {
    testResult.value = null
    return
  }
  const input = testText.value.trim()
  const list = draft.value.keys
    .split(',')
    .map(s => s.trim())
    .filter(Boolean)
  const matched = list.find(rule => {
    try {
      return new RegExp(rule).test(input)
    } catch {
      return input.includes(rule)
    }
  })
  testResult.value = matched ? { hit: true, rule: matched } : { hit: false }
}

function handleSave() {
  if (!draft.value) return
  if (!draft.value.title.trim()) {
    ElMessage.warning('请填写分支名称')
    return
  }
  if (!draft.value.keys.trim()) {
    ElMessage.warning('请填写至少一个关键词')
    return
  }
  emit('save', { ...draft.value, title: draft.value.title.trim(), keys: draft.value.keys.trim() })
}
</script>

<style scoped>
.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.kw-label-bar {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.kw-actions {
  display: flex;
  gap: 6px;
}
.kw-test-row {
  width: 100%;
  display: flex;
  gap: 8px;
  margin-top: 8px;
}
.kw-test-res {
  margin-top: 6px;
}
@media (max-width: 767px) {
  .grid-2 {
    grid-template-columns: 1fr;
  }
}
</style>
