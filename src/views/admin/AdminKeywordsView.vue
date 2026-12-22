<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="ph-left">
        <div class="page-title-row">
          <h1 class="page-title">系统关键词</h1>
          <InfoTip :text="TIP.page" />
        </div>
        <div v-if="saved && !loadError" class="meta-row">
          <el-tag size="small" :type="draft?.enabled ? 'success' : 'warning'">
            {{ draft?.enabled ? '已生效' : '已停用' }}
          </el-tag>
          <span v-if="saved.updatedAt" class="meta-text">
            上次保存 <b>{{ saved.updatedBy || '—' }}</b> · <time class="tabular">{{ formatTime(saved.updatedAt) }}</time>
          </span>
          <el-tag v-if="dirty" size="small" effect="plain" type="primary">未保存</el-tag>
        </div>
      </div>
      <div class="ph-right">
        <div class="switch-group">
          <span>全平台生效</span>
          <el-switch v-model="enabledOn" :disabled="!draft || saving" />
        </div>
        <el-button class="desktop-only" :disabled="!dirty" :loading="saving" @click="discard">放弃修改</el-button>
        <el-button class="desktop-only" type="primary" :disabled="!draft || !dirty" :loading="saving" @click="save">
          保存并同步
        </el-button>
      </div>
    </div>

    <div v-if="loading" class="kpi-grid" aria-busy="true">
      <div v-for="n in 4" :key="n" class="app-card kpi-card">
        <el-skeleton animated>
          <template #template>
            <el-skeleton-item variant="text" style="width: 64px; height: 16px" />
            <el-skeleton-item variant="text" style="width: 76px; height: 32px; margin-top: 6px" />
            <el-skeleton-item variant="text" style="width: 104px; height: 14px; margin-top: 6px" />
          </template>
        </el-skeleton>
      </div>
    </div>

    <div v-else-if="loadError || !draft" class="app-card error-card" role="alert">
      <el-icon class="error-icon"><Warning /></el-icon>
      <div class="error-text">
        <b>系统关键词加载失败</b>
        <p>{{ loadError || '暂无数据' }}</p>
      </div>
      <el-button type="primary" class="touch-btn" @click="load">重试</el-button>
    </div>

    <template v-else>
      <div class="kpi-grid">
        <div v-for="c in DISPLAY" :key="c.key" class="app-card kpi-card">
          <button type="button" class="kpi-btn" @click="locate(c.key)">
            <span class="kpi-label"><span class="cat-dot" :class="c.key" />{{ c.label }}</span>
            <span class="kpi-value tabular">{{ draft[c.key].length }}<small>词</small></span>
            <span class="kpi-foot">匹配顺序 {{ priorityOf(c.key) }}{{ priorityOf(c.key) === 1 ? ' · 最先' : '' }}</span>
          </button>
        </div>
        <div class="app-card kpi-card">
          <div class="kpi-label">继承分支<InfoTip :text="TIP.scope" /></div>
          <div class="kpi-value tabular">{{ impact?.inheritingBranches ?? '–' }}<small>个</small></div>
          <div class="kpi-foot">
            {{ impact ? `覆盖 ${impact.scriptCount} 个话术 · ${impact.detachedBranches} 个分支已转为自定义` : '' }}
          </div>
        </div>
      </div>

      <section class="app-card main-card">
        <div class="main-head">
          <div class="main-title">词表<InfoTip :text="TIP.words" /></div>
          <button
            type="button"
            class="v-state"
            :class="review.state"
            :disabled="!review.rows.length"
            :aria-expanded="detailsOpen"
            @click="detailsOpen = !detailsOpen"
          >
            <el-icon><component :is="review.icon" /></el-icon>
            <span>{{ review.text }}</span>
            <el-icon v-if="review.rows.length" class="chev" :class="{ open: detailsOpen }"><ArrowDown /></el-icon>
          </button>
        </div>

        <el-alert
          v-if="!draft.enabled"
          type="warning"
          :closable="false"
          show-icon
          title="系统关键词已停用，全平台分支仅匹配节点自有词"
        />
        <el-alert
          v-else-if="!totalWords"
          type="info"
          :closable="false"
          show-icon
          title="三张词表都是空的，继承分支当前只匹配节点自有词"
        />

        <div class="tester">
          <label class="tester-label" for="keyword-tester">试一句</label>
          <div class="tester-field">
            <input
              id="keyword-tester"
              v-model="testText"
              class="text-input"
              type="text"
              maxlength="120"
              placeholder="输入客户原话，回车校验"
              autocomplete="off"
              @keydown.enter.prevent="runTest"
              @input="testResult = undefined"
            />
            <el-button class="touch-btn" @click="runTest">校验</el-button>
          </div>
          <div class="tester-result">
            <template v-if="testResult === 'off'">
              <el-tag type="warning" size="small">系统关键词已停用</el-tag>
            </template>
            <template v-else-if="testResult === null">
              <el-tag type="info" size="small">未命中任何系统词</el-tag>
            </template>
            <template v-else-if="testResult">
              <el-tag :type="TAG_TYPE[testResult.category]" size="small">{{ labelOf(testResult.category) }}</el-tag>
              <span class="hit-word">命中「{{ testResult.word }}」</span>
            </template>
          </div>
        </div>

        <div class="cat-tabs" role="tablist" aria-label="词表切换">
          <button
            v-for="c in DISPLAY"
            :key="c.key"
            type="button"
            role="tab"
            class="cat-tab"
            :class="[c.key, { on: activeCat === c.key }]"
            :aria-selected="activeCat === c.key"
            @click="activeCat = c.key"
          >
            {{ c.label }}<span class="tabular">{{ draft[c.key].length }}</span>
            <i v-if="issueCount(c.key)" class="tab-dot" />
          </button>
        </div>

        <div class="cat-grid">
          <article
            v-for="c in DISPLAY"
            :key="c.key"
            class="cat-card"
            :class="[c.key, { active: activeCat === c.key }]"
            :data-cat="c.key"
          >
            <header class="cat-head">
              <span class="cat-dot" :class="c.key" />
              <span>{{ c.label }}</span>
              <InfoTip :text="TIP[c.key]" />
              <span class="cat-count tabular">
                {{ draft[c.key].length }}<small>/ {{ KEYWORD_LIMITS.perCategory }}</small>
              </span>
            </header>
            <div class="cat-body">
              <div v-if="draft[c.key].length" class="chips">
                <span
                  v-for="w in draft[c.key]"
                  :key="w"
                  class="chip"
                  :class="{
                    err: isInvalid(w),
                    rel: related.has(c.key + '|' + w),
                    hl: highlight && highlight.category === c.key && highlight.word === w
                  }"
                >
                  <!-- A word that overlaps a word in another list explains the orange border when clicked -->
                  <el-popover
                    v-if="notesByWord.get(c.key + '|' + w)"
                    placement="top-start"
                    :width="264"
                    trigger="click"
                  >
                    <template #reference>
                      <button type="button" class="chip-word link" :aria-label="`「${w}」与其他词表的关系`">
                        {{ w }}
                      </button>
                    </template>
                    <div class="chip-tip">
                      <p v-for="msg in notesByWord.get(c.key + '|' + w)" :key="msg">{{ msg }}</p>
                      <p class="chip-tip-foot">仅提示，不影响保存</p>
                    </div>
                  </el-popover>
                  <span v-else class="chip-word">{{ w }}</span>
                  <button
                    type="button"
                    class="chip-x"
                    :aria-label="`删除「${w}」`"
                    :title="isInvalid(w) ? '系统词需为 2–120 字' : '删除'"
                    @click="removeWord(c.key, w)"
                  >
                    <el-icon><Close /></el-icon>
                  </button>
                </span>
              </div>
              <div v-else class="cat-empty">
                <span>暂无{{ c.label }}词</span>
                <el-button size="small" class="touch-btn" @click="loadInitial(c.key)">载入初始词表</el-button>
              </div>
              <div class="add-row">
                <el-icon class="add-icon"><Plus /></el-icon>
                <input
                  v-model="addInputs[c.key]"
                  class="add-input"
                  type="text"
                  maxlength="120"
                  :placeholder="`添加${c.label}词，回车确认`"
                  :aria-label="`添加${c.label}词`"
                  autocomplete="off"
                  @keydown.enter.prevent="addWords(c.key)"
                />
              </div>
            </div>
          </article>
        </div>

        <div v-if="detailsOpen && review.rows.length" class="v-details">
          <div v-for="row in review.rows" :key="row.key" class="v-row" :class="row.cls">
            <el-icon class="v-icon"><component :is="row.icon" /></el-icon>
            <el-tag v-if="row.leadTag" size="small" :type="TAG_TYPE[row.leadTag]">{{ labelOf(row.leadTag) }}</el-tag>
            <span class="v-text">
              {{ row.text }}<b v-if="row.bold">「{{ row.bold }}」</b>{{ row.mid }}
              <template v-for="(t, i) in row.tags" :key="i">
                <el-tag size="small" :type="TAG_TYPE[t]" class="inline-tag">{{ labelOf(t) }}</el-tag>
                <span v-if="i < row.tags.length - 1">与</span>
              </template>
              <span v-if="row.trail">「{{ row.trail }}」</span>
            </span>
            <span class="v-tail">
              <span v-if="row.note" class="v-note">{{ row.note }}</span>
              <el-button v-if="row.action" size="small" class="touch-btn" @click="row.action()">
                {{ row.actionLabel }}
              </el-button>
            </span>
          </div>
        </div>

        <div class="main-foot">
          <el-button text type="primary" class="touch-btn" @click="confirmReset">
            <el-icon class="btn-icon"><RefreshLeft /></el-icon>重置为初始词表
          </el-button>
          <span class="foot-note">共 <b class="tabular">{{ totalWords }}</b> 个系统词</span>
        </div>
      </section>
    </template>

    <div v-if="draft && dirty" class="savebar">
      <span><b class="tabular">{{ changeCount }}</b> 处修改未保存</span>
      <span class="spacer" />
      <el-button class="touch-btn" :loading="saving" @click="discard">放弃</el-button>
      <el-button class="touch-btn" type="primary" :loading="saving" @click="save">保存并同步</el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, type Component } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  ArrowDown,
  CircleCheck,
  CircleClose,
  Close,
  InfoFilled,
  Plus,
  RefreshLeft,
  Warning
} from '@element-plus/icons-vue'
import { adminApi } from '@/api/admin'
import InfoTip from '@/components/InfoTip.vue'
import { useSystemKeywords } from '@/composables/useSystemKeywords'
import {
  KEYWORD_CATEGORIES,
  KEYWORD_LIMITS,
  matchSystemKeywords,
  reviewLibrary,
  splitWords
} from '@/utils/branchMatch'
import type { KeywordCategory, SystemKeywordImpact, SystemKeywordLibrary, SystemKeywordView } from '@/types/domain'

/** Shown as people read them, 肯定 first; the order they are matched in comes from KEYWORD_CATEGORIES. */
const DISPLAY: ReadonlyArray<{ key: KeywordCategory; label: string }> = [
  { key: 'accept', label: '肯定' },
  { key: 'deny', label: '否定' },
  { key: 'refuse', label: '拒绝' }
]
const TAG_TYPE: Record<KeywordCategory, 'primary' | 'warning' | 'danger'> = {
  accept: 'primary',
  deny: 'warning',
  refuse: 'danger'
}
const TIP: Record<string, string> = {
  page: '全平台话术的系统分支（肯定 / 否定 / 拒绝）默认继承这三张词表，节点可补充自有词或转为自定义。保存后热同步至语音执行面，下一轮对话生效。',
  scope: '统计全平台最新版本话术中，继承系统关键词的系统分支数量。',
  words:
    '仅支持字面词，每词 2–120 字，每类最多 300 词。同一句客户原话按「拒绝 > 否定 > 肯定」的顺序匹配，自定义分支与知识库优先级更高。紧挨「不」之后的词不算命中，「有没有」「是不是」这类正反问句也不算否定。橙色边框的词与其他词表里的词重复或互相包含，点词可看说明。',
  accept: '客户表示同意、认可时常说的话。',
  deny: '客户否认事实时常说的话。「有没有优惠」这类提问不算否定。',
  refuse: '客户明确拒绝时常说的话。同时命中时最先判定，优先于否定与肯定。'
}

interface Library extends SystemKeywordLibrary {
  updatedBy: string
  updatedAt: string | null
}
interface ReviewRow {
  key: string
  cls: 'err' | 'warn' | 'info'
  icon: Component
  /** The lists the row is about; drives the dot on the mobile tabs */
  cats: KeywordCategory[]
  leadTag?: KeywordCategory
  text: string
  bold?: string
  mid?: string
  tags: KeywordCategory[]
  trail?: string
  note?: string
  actionLabel?: string
  action?: () => void
}

const loading = ref(true)
const saving = ref(false)
const loadError = ref('')
const saved = ref<Library | null>(null)
const draft = ref<Library | null>(null)
const impact = ref<SystemKeywordImpact | null>(null)
const defaults = ref<Record<KeywordCategory, string[]> | null>(null)
const detailsOpen = ref(false)
const activeCat = ref<KeywordCategory>('accept')
const testText = ref('')
const testResult = ref<{ category: KeywordCategory; word: string } | null | 'off' | undefined>(undefined)
const highlight = ref<{ category: KeywordCategory; word: string } | null>(null)
const addInputs = reactive<Record<KeywordCategory, string>>({ accept: '', deny: '', refuse: '' })

const { forget } = useSystemKeywords()

const dirty = computed(
  () =>
    saved.value === null ||
    draft.value === null ||
    draft.value.enabled !== saved.value.enabled ||
    DISPLAY.some(c => draft.value![c.key].join('\u0001') !== saved.value![c.key].join('\u0001'))
)
const changeCount = computed(() => {
  if (!saved.value || !draft.value) return 0
  let n = draft.value.enabled !== saved.value.enabled ? 1 : 0
  for (const c of DISPLAY) {
    const a = new Set(draft.value[c.key])
    const b = new Set(saved.value[c.key])
    for (const w of a) if (!b.has(w)) n++
    for (const w of b) if (!a.has(w)) n++
  }
  return n
})
const totalWords = computed(() => (draft.value ? DISPLAY.reduce((n, c) => n + draft.value![c.key].length, 0) : 0))
/** Per word, the rows that pair it with a word in another list; these are the ones that get the orange border. */
const notesByWord = computed(() => {
  const map = new Map<string, string[]>()
  if (draft.value) {
    for (const n of reviewLibrary(draft.value)) {
      for (const key of [n.category + '|' + n.word, n.other + '|' + n.otherWord]) {
        map.set(key, [...(map.get(key) || []), n.message])
      }
    }
  }
  return map
})
const related = computed(() => new Set(notesByWord.value.keys()))

const review = computed(() => {
  const rows: ReviewRow[] = []
  if (draft.value) {
    const d = draft.value
    for (const c of DISPLAY) {
      const list = d[c.key]
      if (list.length > KEYWORD_LIMITS.perCategory) {
        rows.push({
          key: `many-${c.key}`,
          cls: 'err',
          icon: CircleClose,
          cats: [c.key],
          text: `${c.label}词表共 ${list.length} 个，超过上限 ${KEYWORD_LIMITS.perCategory}，请删减`,
          tags: []
        })
      }
      for (const w of list) {
        if (w.length < KEYWORD_LIMITS.minLength || w.length > KEYWORD_LIMITS.maxLength) {
          rows.push({
            key: `len-${c.key}-${w}`,
            cls: 'err',
            icon: CircleClose,
            cats: [c.key],
            text: '',
            bold: w,
            tags: [c.key],
            note: w.length < KEYWORD_LIMITS.minLength ? '不足 2 个字，单字词请在节点补充词中配置' : '超过 120 字',
            actionLabel: '删除',
            action: () => removeWord(c.key, w)
          })
        }
      }
    }
    for (const n of reviewLibrary(d)) {
      const loser: KeywordCategory = n.winner === n.category ? n.other : n.category
      rows.push(
        n.type === 'duplicate'
          ? {
              key: `dup-${n.category}-${n.word}`,
              cls: 'warn',
              icon: Warning,
              cats: [n.category, n.other],
              text: '',
              bold: n.word,
              mid: '同时存在于',
              tags: [n.winner, loser],
              note: `仅按${n.winnerLabel}命中`,
              actionLabel: `从${loser === n.category ? n.categoryLabel : n.otherLabel}移除`,
              action: () => removeWord(loser, n.word)
            }
          : {
              key: `con-${n.category}-${n.word}`,
              cls: 'info',
              icon: InfoFilled,
              cats: [n.category, n.other],
              leadTag: n.category,
              text: '',
              bold: n.word,
              mid: '包含于',
              tags: [n.other],
              trail: n.otherWord,
              note: `按${n.winnerLabel}优先命中`,
              actionLabel: '定位',
              action: () => locate(n.category, n.word)
            }
      )
    }
  }
  const errors = rows.filter(r => r.cls === 'err').length
  const warns = rows.filter(r => r.cls === 'warn').length
  const infos = rows.filter(r => r.cls === 'info').length
  return {
    rows,
    errors,
    warns,
    infos,
    state: errors ? 'err' : warns ? 'warn' : infos ? 'info' : 'ok',
    icon: errors ? CircleClose : warns ? Warning : infos ? InfoFilled : CircleCheck,
    text: errors
      ? `${errors} 项错误`
      : warns
        ? `${warns} 项重复词`
        : infos
          ? `校验通过 · ${infos} 项跨类包含`
          : '校验通过'
  }
})

const enabledOn = computed({
  get: () => draft.value?.enabled ?? true,
  set: async (on: boolean) => {
    if (!draft.value) return
    if (on) {
      draft.value.enabled = true
      return
    }
    const inheriting = impact.value?.inheritingBranches ?? 0
    try {
      await ElMessageBox.confirm(
        `停用后，全平台 ${inheriting} 个继承分支将只匹配节点自有词，直到重新启用。`,
        '停用系统关键词',
        { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' }
      )
      draft.value.enabled = false
    } catch {
      // Bound through a computed, so the switch still shows the unchanged draft
    }
  }
})

function labelOf(key: KeywordCategory): string {
  return DISPLAY.find(c => c.key === key)?.label ?? key
}

function priorityOf(key: KeywordCategory): number {
  return KEYWORD_CATEGORIES.findIndex(c => c.key === key) + 1
}

function formatTime(raw: string): string {
  return raw.replace('T', ' ').slice(0, 16)
}

function isInvalid(word: string): boolean {
  return word.length < KEYWORD_LIMITS.minLength || word.length > KEYWORD_LIMITS.maxLength
}

function issueCount(key: KeywordCategory): number {
  return review.value.rows.filter(r => r.cls !== 'info' && r.cats.includes(key)).length
}

function applyView(view: SystemKeywordView) {
  const library: Library = {
    enabled: view.enabled,
    accept: view.accept,
    deny: view.deny,
    refuse: view.refuse,
    updatedBy: view.updatedBy || '',
    updatedAt: view.updatedAt
  }
  saved.value = library
  draft.value = { ...library, accept: [...library.accept], deny: [...library.deny], refuse: [...library.refuse] }
  impact.value = view.impact
  defaults.value = view.defaults
  testResult.value = undefined
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    applyView(await adminApi.getDialogueKeywords())
  } catch (e) {
    loadError.value = (e as Error).message
  } finally {
    loading.value = false
  }
}

function libraryBody(d: Library): { enabled: boolean } & Record<KeywordCategory, string[]> {
  return { enabled: d.enabled, accept: d.accept, deny: d.deny, refuse: d.refuse }
}

async function save() {
  if (!draft.value || saving.value) return
  if (review.value.errors) {
    detailsOpen.value = true
    ElMessage.warning(`请先处理 ${review.value.errors} 项错误`)
    return
  }
  saving.value = true
  try {
    const view = await adminApi.updateDialogueKeywords(libraryBody(draft.value))
    applyView(view)
    forget()
    const sync = view.runtimeSync
    if (sync && sync.synced === false) {
      const reason = String(sync.reason || '执行面离线')
      ElMessage.warning(`已保存，但语音执行面未同步：${reason.length > 60 ? `${reason.slice(0, 60)}…` : reason}`)
    } else {
      ElMessage.success('系统关键词已保存并同步至语音执行面')
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

function discard() {
  if (!saved.value) return
  draft.value = { ...saved.value, accept: [...saved.value.accept], deny: [...saved.value.deny], refuse: [...saved.value.refuse] }
  testResult.value = undefined
  highlight.value = null
}

function removeWord(key: KeywordCategory, word: string) {
  if (!draft.value) return
  draft.value[key] = draft.value[key].filter(w => w !== word)
}

function addWords(key: KeywordCategory) {
  if (!draft.value) return
  const words = splitWords(addInputs[key])
  if (!words.length) return
  addInputs[key] = ''
  const list = draft.value[key]
  const rejected: string[] = []
  for (const w of words) {
    if (isInvalid(w)) rejected.push(w)
    else if (!list.includes(w)) list.push(w)
  }
  if (rejected.length) ElMessage.warning(`「${rejected.join('」「')}」需为 2–120 字，未添加`)
}

function loadInitial(key: KeywordCategory) {
  if (!draft.value || !defaults.value) return
  draft.value[key] = Array.from(new Set([...draft.value[key], ...defaults.value[key]]))
}

async function confirmReset() {
  if (!draft.value || !defaults.value) return
  try {
    await ElMessageBox.confirm('将三张词表替换为初始词表，保存后生效。', '重置为初始词表', {
      type: 'warning',
      confirmButtonText: '重置',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  for (const c of DISPLAY) {
    draft.value[c.key] = [...defaults.value[c.key]]
  }
  ElMessage.success('已填入初始词表，确认无误后保存')
}

function runTest() {
  highlight.value = null
  const text = testText.value.trim()
  if (!draft.value || !text) {
    testResult.value = undefined
    return
  }
  const hit = draft.value.enabled ? matchSystemKeywords(libraryBody(draft.value), text) : null
  testResult.value = draft.value.enabled ? hit : 'off'
  highlight.value = hit ? { category: hit.category, word: hit.word } : null
}

function locate(key: KeywordCategory, word?: string) {
  activeCat.value = key
  highlight.value = word ? { category: key, word } : null
  document.querySelector(`.cat-card[data-cat="${key}"]`)?.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
}

onMounted(load)
</script>

<style scoped>
.ph-left {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.meta-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.meta-text {
  font-size: 12px;
  color: var(--app-text-secondary);
}
.ph-right {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.switch-group {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin-right: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--app-text);
}
.spacer {
  flex: 1;
}

/* KPI */
.kpi-card {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.kpi-btn {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 0;
  border: none;
  background: transparent;
  color: inherit;
  text-align: left;
  cursor: pointer;
  min-height: 44px;
}
.kpi-label {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--app-text-muted);
}
.kpi-value {
  font-size: 26px;
  font-weight: 700;
  line-height: 1.2;
  color: var(--app-text);
}
.kpi-value small {
  font-size: 12px;
  font-weight: 500;
  margin-left: 4px;
  color: var(--app-text-muted);
}
.kpi-foot {
  font-size: 12px;
  color: var(--app-text-secondary);
}
.cat-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--app-text-muted);
}
.cat-dot.accept {
  background: var(--app-primary);
}
.cat-dot.deny {
  background: var(--app-warning);
}
.cat-dot.refuse {
  background: var(--app-danger);
}

/* Error */
.error-card {
  padding: 20px;
  display: flex;
  align-items: center;
  gap: 12px;
  color: var(--app-danger);
}
.error-text {
  flex: 1;
  color: var(--app-text);
}
.error-text p {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--app-text-secondary);
}

/* Main card */
.main-card {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.main-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.main-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  font-weight: 700;
  color: var(--app-text);
}
.v-state {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 12px;
  border-radius: 999px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  min-height: 32px;
}
.v-state:disabled {
  cursor: default;
}
.v-state.ok {
  color: var(--app-success);
  background: var(--app-success-soft);
  border-color: transparent;
}
.v-state.err {
  color: var(--app-danger);
  background: var(--app-danger-soft);
  border-color: transparent;
}
.v-state.warn {
  color: var(--app-warning);
  background: var(--app-warning-soft);
  border-color: transparent;
}
.v-state.info {
  color: var(--app-primary);
  background: var(--app-primary-soft);
  border-color: transparent;
}
.chev {
  transition: transform 0.15s;
}
.chev.open {
  transform: rotate(180deg);
}

/* Tester */
.tester {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.tester-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--app-text-secondary);
}
.tester-field {
  display: flex;
  gap: 8px;
}
.text-input,
.add-input {
  flex: 1;
  min-width: 0;
  height: 36px;
  padding: 0 12px;
  border: 1px solid var(--app-border-strong);
  border-radius: 8px;
  background: var(--app-surface);
  color: var(--app-text);
  font-size: 13px;
  outline: none;
}
.text-input:focus,
.add-input:focus {
  border-color: var(--app-primary);
}
.text-input::placeholder,
.add-input::placeholder {
  color: var(--app-text-muted);
}
.tester-result {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-height: 24px;
}
.hit-word {
  font-size: 13px;
  font-weight: 600;
  color: var(--app-text);
}

/* Category tabs: mobile only */
.cat-tabs {
  display: none;
}
.cat-tab {
  flex: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 40px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  color: var(--app-text-secondary);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}
.cat-tab:first-child {
  border-radius: 8px 0 0 8px;
}
.cat-tab:last-child {
  border-radius: 0 8px 8px 0;
}
.cat-tab + .cat-tab {
  border-left: none;
}
.cat-tab.on {
  background: var(--app-primary-soft);
  color: var(--app-primary);
}
.cat-tab.refuse.on {
  background: var(--app-danger-soft);
  color: var(--app-danger);
}
.cat-tab.deny.on {
  background: var(--app-warning-soft);
  color: var(--app-warning);
}
.tab-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--app-danger);
}

/* Category cards */
.cat-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}
.cat-card {
  border: 1px solid var(--app-border);
  border-radius: 10px;
  background: var(--app-surface-subtle);
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}
.cat-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 700;
  color: var(--app-text);
}
.cat-count {
  margin-left: auto;
  font-size: 13px;
  color: var(--app-text);
}
.cat-count small {
  font-size: 12px;
  font-weight: 500;
  color: var(--app-text-muted);
}
.cat-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  flex: 1;
}
.chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-content: flex-start;
}
.add-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: auto; /* lists differ in length: the three add rows still line up */
}
.chip {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px 4px 3px 10px;
  min-height: 36px;
  border-radius: 8px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  font-size: 13px;
  color: var(--app-text);
}
.chip.err {
  border-color: var(--app-danger);
  color: var(--app-danger);
}
.chip.rel {
  border-color: var(--app-warning);
}
.chip-word {
  white-space: nowrap;
}
/* The label of a flagged word is the click target for its explanation, and reads as ordinary chip text */
button.chip-word.link {
  border: none;
  background: transparent;
  padding: 0;
  font: inherit;
  line-height: inherit;
  color: inherit;
  cursor: pointer;
  text-decoration: underline dotted;
  text-decoration-color: var(--app-warning);
  text-underline-offset: 3px;
}
button.chip-word.link:focus-visible {
  outline: 2px solid var(--app-primary);
  outline-offset: 2px;
  border-radius: 3px;
}
.chip-tip {
  font-size: 12px;
  line-height: 1.55;
  color: var(--app-text-secondary);
}
.chip-tip p {
  margin: 0;
}
.chip-tip p + p {
  margin-top: 4px;
}
.chip-tip-foot {
  margin-top: 4px;
  color: var(--app-text-muted);
}
.chip.hl {
  border-color: var(--app-primary);
  background: var(--app-primary-soft);
  color: var(--app-primary);
}
.chip-x {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--app-text-muted);
  cursor: pointer;
}
.chip-x:hover {
  background: var(--app-surface-hover);
  color: var(--app-danger);
}
.cat-empty {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  color: var(--app-text-muted);
}
.add-icon {
  color: var(--app-text-muted);
  flex-shrink: 0;
}

/* Validation details */
.v-details {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
}
.v-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--app-text);
}
.v-icon {
  flex-shrink: 0;
}
.v-row.err .v-icon {
  color: var(--app-danger);
}
.v-row.warn .v-icon {
  color: var(--app-warning);
}
.v-row.info .v-icon {
  color: var(--app-primary);
}
.v-text {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  min-width: 0;
}
.inline-tag {
  margin: 0 2px;
}
.v-note {
  font-size: 12px;
  color: var(--app-text-muted);
}
.v-tail {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

/* Footer + mobile save bar */
.main-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 4px;
  border-top: 1px solid var(--app-border);
}
.btn-icon {
  margin-right: 4px;
}
.foot-note {
  font-size: 12px;
  color: var(--app-text-muted);
}
.savebar {
  display: none;
}

@media (max-width: 1024px) {
  .cat-grid {
    grid-template-columns: 1fr;
  }
  .cat-card {
    display: none;
  }
  .cat-card.active {
    display: flex;
  }
  .cat-tabs {
    display: flex;
  }
}
@media (max-width: 767px) {
  .touch-btn {
    min-height: 40px;
    padding: 8px 14px;
    margin: 0;
  }
  .text-input,
  .add-input {
    height: 40px;
    font-size: 14px;
  }
  .ph-right {
    width: 100%;
    justify-content: space-between;
  }
  .v-state {
    padding: 5px 10px;
  }
  .savebar {
    position: sticky;
    bottom: 0;
    z-index: 5;
    display: flex;
    align-items: center;
    gap: 8px;
    margin: 0 -12px -22px;
    padding: 10px 12px calc(10px + env(safe-area-inset-bottom, 0px));
    background: var(--app-surface);
    border-top: 1px solid var(--app-border);
    font-size: 13px;
    color: var(--app-text);
  }
  .savebar .el-button + .el-button {
    margin-left: 0;
  }
  .chip-x {
    position: relative;
    width: 36px;
    height: 36px;
  }
  /* the chip stays compact; only the touch target grows */
  .chip-x::after {
    content: '';
    position: absolute;
    inset: -6px;
  }
  .kpi-foot {
    line-height: 1.4;
  }
}
</style>
