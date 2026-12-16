<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">天盾拦截配置</h1>
        <InfoTip text="系统管理员维护全平台天盾系统词库、全局黑名单写入策略与有效天数，变更后自动热同步至语音执行面 L0 拦截层。" />
      </div>
      <div class="header-actions">
        <el-button @click="loadShield" :loading="loading">刷新</el-button>
        <el-button type="primary" @click="openCreateCat">新增系统词库</el-button>
      </div>
    </div>

    <!-- 系统词库分类 -->
    <section class="app-card block-card" v-loading="loading">
      <div class="block-head">
        <div class="head-left">
          <strong>系统词库分类</strong>
          <el-tag size="small" type="success" class="tabular">已启用 {{ enabledCount }} / {{ categories.length }}</el-tag>
        </div>
      </div>

      <div class="cat-list">
        <div v-for="cat in categories" :key="cat.id" class="cat-card" :class="{ active: cat.enabled }">
          <div class="cat-top">
            <div class="cat-left">
              <el-switch :model-value="cat.enabled" @change="toggleCat(cat, Boolean($event))" />
              <strong>{{ cat.name }}</strong>
              <el-tag size="small" type="info" class="tabular">{{ cat.words.length }} 词</el-tag>
              <el-tag v-if="cat.joinGlobalPool" size="small" type="warning">命中入全局黑名单 · {{ cat.matchValidDays }}天</el-tag>
            </div>
            <div class="cat-ops">
              <el-button class="touch-btn" size="small" type="primary" plain @click="openEditCat(cat)">编辑策略与词条</el-button>
              <el-button class="touch-btn" size="small" type="danger" plain @click="deleteCat(cat)">删除</el-button>
            </div>
          </div>
          <div class="words-wrap">
            <span v-for="w in cat.words" :key="w" class="word-chip">{{ w }}</span>
            <span v-if="!cat.words.length" class="muted">暂无词条</span>
          </div>
        </div>
      </div>
    </section>

    <!-- 专属拦截词与自动加黑 -->
    <section class="app-card block-card">
      <div class="block-head">
        <div class="head-left">
          <strong>专属拦截关键词</strong>
          <el-tag size="small" type="info" class="tabular">{{ customWords.length }} 词</el-tag>
        </div>
        <div class="head-right">
          <el-checkbox v-model="autoBlacklistEnabled" @change="saveCustom">命中后自动写入黑名单</el-checkbox>
          <el-button size="small" type="primary" :loading="savingCustom" @click="saveCustom">保存专属词</el-button>
        </div>
      </div>
      <el-input
        v-model="customWordsText"
        type="textarea"
        :rows="3"
        placeholder="多个词条以英文逗号或换行分隔，如：同行调研,中介推销"
      />
    </section>

    <!-- 新增 / 编辑系统词库弹窗 -->
    <el-dialog v-model="catDialog" :title="editingCatId ? '编辑系统词库' : '新增系统词库'" width="min(560px, 94vw)" destroy-on-close>
      <el-form label-position="top" :model="catForm">
        <el-form-item label="分类名称" required>
          <el-input v-model="catForm.name" placeholder="如 运营商留言 / AI 助理" />
        </el-form-item>
        <el-form-item label="简短说明">
          <el-input v-model="catForm.summary" placeholder="选填，一句话描述拦截场景" />
        </el-form-item>
        <div class="form-grid-2">
          <el-form-item label="命中后写入全局黑名单池">
            <el-switch v-model="catForm.joinGlobalPool" />
          </el-form-item>
          <el-form-item label="黑名单有效天数">
            <el-input-number v-model="catForm.matchValidDays" :min="1" :max="3650" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item label="拦截词条（英文逗号或换行分隔）" required>
          <el-input v-model="catForm.wordsText" type="textarea" :rows="5" placeholder="每行或逗号分隔一个关键词" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="catDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingCat" @click="submitCat">保存并热同步</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { adminApi } from '@/api/admin'
import InfoTip from '@/components/InfoTip.vue'
import type { ShieldCategoryApi } from '@/types/domain'

const loading = ref(false)
const savingCat = ref(false)
const savingCustom = ref(false)
const categories = ref<ShieldCategoryApi[]>([])
const customWords = ref<string[]>([])
const customWordsText = ref('')
const autoBlacklistEnabled = ref(true)

const catDialog = ref(false)
const editingCatId = ref<number | null>(null)
const catForm = reactive({
  name: '',
  summary: '',
  enabled: true,
  joinGlobalPool: true,
  matchValidDays: 30,
  wordsText: ''
})

const enabledCount = computed(() => categories.value.filter(c => c.enabled).length)

function splitWords(raw: string): string[] {
  return Array.from(new Set(raw.split(/[\r\n,，;；]+/).map(s => s.trim()).filter(Boolean)))
}

async function loadShield() {
  loading.value = true
  try {
    const res = await adminApi.getShieldConfig()
    categories.value = res.sysCategories || []
    customWords.value = res.customWords || []
    customWordsText.value = customWords.value.join('\n')
    autoBlacklistEnabled.value = Boolean(res.autoBlacklistEnabled)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function toggleCat(cat: ShieldCategoryApi, val: boolean) {
  try {
    await adminApi.toggleShieldCategory(cat.id, val)
    cat.enabled = val
    ElMessage.success(`词库「${cat.name}」已${val ? '启用' : '停用'}并同步`)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

function openCreateCat() {
  editingCatId.value = null
  Object.assign(catForm, {
    name: '',
    summary: '',
    enabled: true,
    joinGlobalPool: true,
    matchValidDays: 30,
    wordsText: ''
  })
  catDialog.value = true
}

function openEditCat(cat: ShieldCategoryApi) {
  editingCatId.value = cat.id
  Object.assign(catForm, {
    name: cat.name,
    summary: cat.summary,
    enabled: cat.enabled,
    joinGlobalPool: cat.joinGlobalPool,
    matchValidDays: cat.matchValidDays,
    wordsText: cat.words.join('\n')
  })
  catDialog.value = true
}

async function submitCat() {
  const words = splitWords(catForm.wordsText)
  if (!catForm.name.trim()) {
    ElMessage.warning('请填写分类名称')
    return
  }
  savingCat.value = true
  try {
    const body = {
      name: catForm.name.trim(),
      summary: catForm.summary.trim(),
      enabled: catForm.enabled,
      joinGlobalPool: catForm.joinGlobalPool,
      matchValidDays: catForm.matchValidDays,
      words
    }
    if (editingCatId.value) {
      await adminApi.updateShieldCategory(editingCatId.value, body)
      ElMessage.success('系统词库已更新并热同步至语音引擎')
    } else {
      await adminApi.createShieldCategory(body)
      ElMessage.success('系统词库已创建并热同步至语音引擎')
    }
    catDialog.value = false
    await loadShield()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingCat.value = false
  }
}

async function deleteCat(cat: ShieldCategoryApi) {
  try {
    await ElMessageBox.confirm(`确认删除系统词库「${cat.name}」？删除后即时停止该类拦截。`, '删除确认', { type: 'warning' })
    await adminApi.deleteShieldCategory(cat.id)
    ElMessage.success('已删除系统词库')
    await loadShield()
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error((e as Error).message)
    }
  }
}

async function saveCustom() {
  savingCustom.value = true
  try {
    const words = splitWords(customWordsText.value)
    const res = await adminApi.saveShieldCustomWords(words, autoBlacklistEnabled.value)
    customWords.value = res.customWords
    customWordsText.value = res.customWords.join('\n')
    ElMessage.success('专属拦截词已保存并热同步')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingCustom.value = false
  }
}

onMounted(loadShield)
</script>

<style scoped>
.page-wrap { display: flex; flex-direction: column; gap: 14px; }
.page-header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.page-title-row { display: flex; align-items: center; gap: 8px; }
.page-title { margin: 0; font-size: 18px; font-weight: 700; }
.header-actions { display: flex; gap: 8px; }
.block-card { padding: 16px; display: flex; flex-direction: column; gap: 12px; }
.block-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.head-left, .head-right { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.cat-list { display: flex; flex-direction: column; gap: 10px; }
.cat-card { border: 1px solid var(--app-border); border-radius: 10px; padding: 12px 14px; display: flex; flex-direction: column; gap: 10px; }
.cat-card.active { border-color: rgba(22, 119, 255, 0.35); }
.cat-top { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.cat-left, .cat-ops { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.words-wrap { display: flex; flex-wrap: wrap; gap: 6px; }
.word-chip { padding: 3px 9px; border-radius: 6px; font-size: 12px; background: var(--app-surface-subtle); border: 1px solid var(--app-border); }
.muted { color: var(--app-text-muted); font-size: 12px; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
@media (max-width: 767px) {
  .form-grid-2 { grid-template-columns: 1fr; }
  .touch-btn { min-height: 36px; padding: 6px 12px; }
}
</style>
