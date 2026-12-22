<template>
  <el-dialog
    :model-value="visible"
    title="修改分支"
    width="min(560px, 94vw)"
    :top="appStore.isMobile ? '5vh' : '15vh'"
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

      <div v-if="isIntent" class="inherit-box">
        <div class="inherit-top">
          <el-checkbox v-model="inheritOn">继承系统关键词</el-checkbox>
          <InfoTip text="继承后本分支匹配「系统词 + 本节点补充词」，管理员调整系统词会自动生效。如需删改系统词，请转为自定义。" />
          <el-skeleton-item v-if="systemLoading && !library" variant="text" style="width: 64px; height: 20px" />
          <el-tag v-else-if="inheritOn && systemWords.length" size="small" type="primary" class="tabular">
            系统 {{ systemWords.length }}
          </el-tag>
          <div class="spacer" />
          <el-button v-if="inheritOn" size="small" text type="primary" :disabled="!library" @click="detach">转为自定义</el-button>
          <el-button v-else size="small" plain :disabled="!systemWords.length" @click="fillSystem">填入系统关键词</el-button>
        </div>
        <template v-if="inheritOn">
          <div v-if="systemFailed" class="sys-note warn">
            <span>{{ library ? '系统关键词刷新失败，当前显示的是上一次加载的词表' : '系统关键词加载失败，匹配校验暂时只看本节点关键词' }}</span>
            <el-button text size="small" type="primary" @click="loadSystem(true)">重试</el-button>
          </div>
          <div v-else-if="library && !library.enabled" class="sys-note warn">
            系统关键词已停用，本分支当前只匹配下方关键词
          </div>
          <div v-else-if="library" class="sys-chips">
            <span v-for="w in shownSystemWords" :key="w" class="sys-chip">{{ w }}</span>
            <el-button
              v-if="!sysExpanded && systemWords.length > CHIP_PREVIEW"
              text
              size="small"
              @click="sysExpanded = true"
            >
              +{{ systemWords.length - CHIP_PREVIEW }}
            </el-button>
            <span v-if="!systemWords.length" class="sys-empty">管理员尚未配置{{ categoryLabel }}系统词，可在下方填写本节点关键词</span>
          </div>
        </template>
      </div>

      <el-form-item :required="!inheritOn">
        <template #label>
          <div class="kw-label-bar">
            <span>{{ inheritOn ? '本节点补充关键词（英文逗号分隔，支持正则）' : '关键词（英文逗号分隔，支持正则）' }}</span>
            <div class="kw-actions">
              <el-button size="small" @click="copyKeywords">复制全部</el-button>
              <el-button size="small" @click="draft.keys = ''">清空</el-button>
            </div>
          </div>
        </template>
        <el-input v-model="draft.keys" type="textarea" :rows="3" :placeholder="isUnknownBranch ? '未识别兜底分支无需配置关键词' : ''" />
        <template v-if="!isUnknownBranch">
          <div class="kw-test-row">
            <el-input v-model="testText" placeholder="输入客户语句即时验证关键词命中..." clearable @keyup.enter="runMatchTest" />
            <el-button type="primary" plain @click="runMatchTest">匹配校验</el-button>
          </div>
          <div v-if="testResult" class="kw-test-res">
            <el-tag v-if="testResult.hit" type="success" size="small">
              命中{{ testResult.source === 'system' ? '系统词' : inheritOn ? '补充词' : '关键词' }}「{{ testResult.word }}」
            </el-tag>
            <el-tag v-else-if="testResult.shadowedBy" type="warning" size="small">
              将被「{{ testResult.shadowedBy }}」分支优先命中「{{ testResult.word }}」
            </el-tag>
            <el-tag v-else type="danger" size="small">未命中当前分支关键词</el-tag>
          </div>
        </template>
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
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import InfoTip from '@/components/InfoTip.vue'
import { useSystemKeywords } from '@/composables/useSystemKeywords'
import { useAppStore } from '@/stores/app'
import {
  categoryOf,
  KEYWORD_CATEGORIES,
  matchBranch,
  mergeKeywords
} from '@/utils/branchMatch'
import type { BranchAttr, FlowBranch, FlowNodeItem } from '@/types/domain'

const props = defineProps<{
  visible: boolean
  branch: FlowBranch | null
  candidateNodes: FlowNodeItem[]
  /** Every branch of the node being edited: the match test has to know what would be asked first */
  nodeBranches: FlowBranch[]
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'save', updated: FlowBranch): void
}>()

const CHIP_PREVIEW = 10
const attrs: BranchAttr[] = ['肯定', '否定', '拒绝', '默认']
const appStore = useAppStore()
const draft = ref<FlowBranch | null>(null)
const testText = ref('')
const testResult = ref<{ hit: boolean; source?: 'node' | 'system'; word?: string; shadowedBy?: string } | null>(null)
const sysExpanded = ref(false)

const { library, loading: systemLoading, failed: systemFailed, load: loadSystem } = useSystemKeywords()

watch(
  () => props.branch,
  val => {
    draft.value = val ? { ...val } : null
    testText.value = ''
    testResult.value = null
    sysExpanded.value = false
  },
  { immediate: true }
)

const isUnknownBranch = computed(() => draft.value?.sysName === 'SYS_UNKNOW')
const isIntent = computed(() => (draft.value ? categoryOf(draft.value) !== null : false))
const category = computed(() => (draft.value ? categoryOf(draft.value) : null))
const categoryLabel = computed(
  () => KEYWORD_CATEGORIES.find(c => c.key === category.value)?.label ?? ''
)
// The editor's own choice, kept apart from whether the library is switched on at the moment
const inheritOn = computed({
  get: () => isIntent.value && draft.value?.useSysKeys !== false,
  set: (on: boolean) => {
    if (draft.value) draft.value.useSysKeys = on
  }
})
const systemWords = computed(() => (category.value && library.value ? library.value[category.value] : []))
const shownSystemWords = computed(() =>
  sysExpanded.value ? systemWords.value : systemWords.value.slice(0, CHIP_PREVIEW)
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

function detach() {
  if (!draft.value) return
  const merged = mergeKeywords(draft.value.keys, systemWords.value)
  draft.value.useSysKeys = false
  draft.value.keys = merged.keys
  if (!systemWords.value.length) {
    ElMessage.success('当前没有系统词，已转为自定义')
  } else {
    ElMessage.success(merged.added ? `已复制 ${merged.added} 个系统词，可自由修改` : '系统词已在关键词中，可自由修改')
  }
}

function fillSystem() {
  if (!draft.value) return
  const merged = mergeKeywords(draft.value.keys, systemWords.value)
  draft.value.keys = merged.keys
  ElMessage.success(`已填入 ${merged.added} 个系统词`)
}

function runMatchTest() {
  if (!draft.value || !testText.value.trim()) {
    testResult.value = null
    return
  }
  const text = testText.value.trim()
  const edited = { ...draft.value, title: draft.value.title.trim() }
  const others = props.nodeBranches.filter(b => b.id !== edited.id)
  const hit = matchBranch([...others, edited], text, library.value)
  if (!hit) {
    testResult.value = { hit: false }
  } else if (hit.branch.id !== edited.id) {
    testResult.value = { hit: false, shadowedBy: hit.branch.title, word: hit.word }
  } else {
    testResult.value = { hit: true, source: hit.source, word: hit.word }
  }
}

function handleSave() {
  if (!draft.value) return
  if (!draft.value.title.trim()) {
    ElMessage.warning('请填写分支名称')
    return
  }
  if (!isUnknownBranch.value && !inheritOn.value && !(draft.value.keys || '').trim()) {
    ElMessage.warning('请填写至少一个关键词，或勾选「继承系统关键词」')
    return
  }
  const saved: FlowBranch = { ...draft.value, title: draft.value.title.trim(), keys: (draft.value.keys || '').trim() }
  if (isIntent.value) saved.useSysKeys = inheritOn.value
  emit('save', saved)
}
</script>

<style scoped>
.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.inherit-box {
  margin: 0 0 18px;
  padding: 10px 12px;
  border: 1px solid var(--app-border);
  border-radius: 10px;
  background: var(--app-surface-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.inherit-top {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.inherit-top .spacer {
  flex: 1;
}
.sys-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.sys-chip {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 12px;
  color: var(--app-primary);
  background: var(--app-primary-soft);
  border: 1px solid var(--app-primary-border);
}
.sys-empty {
  font-size: 12px;
  color: var(--app-text-muted);
}
.sys-note {
  font-size: 12px;
  border-radius: 8px;
  padding: 7px 10px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.sys-note.warn {
  color: var(--app-warning);
  background: var(--app-warning-soft);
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
  .kw-label-bar {
    flex-wrap: wrap;
  }
  .kw-test-row .el-button,
  .kw-actions .el-button,
  .inherit-top .el-button {
    min-height: 40px;
  }
  /* the link wraps onto its own line on a phone; keep it on the right where it sits on wider screens */
  .inherit-top .el-button {
    margin-left: auto;
  }
}
</style>
