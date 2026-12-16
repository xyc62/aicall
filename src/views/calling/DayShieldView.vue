<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">天盾拦截</h1>
        <InfoTip text="包含关键字拦截（系统词库 + 本账号专属词 + 自动加黑）与声纹拦截（识别已知 AI 助理音色并秒挂），全部设置对本账号所有话术生效。" />
      </div>
      <div class="role-switch">
        <el-tag :type="appStore.isAdmin ? 'warning' : 'info'" size="small">
          {{ appStore.isAdmin ? '管理员权限 · 可编辑全平台词库' : '企业坐席 · 系统词库只读' }}
        </el-tag>
      </div>
    </div>

    <div class="shield-layout">
      <!-- 左侧二级导航（移动端转为双列分段栏） -->
      <aside class="app-card shield-nav" role="navigation" aria-label="天盾拦截分类">
        <button
          type="button"
          class="shield-nav-item"
          :class="{ active: activeTab === 'keyword' }"
          @click="activeTab = 'keyword'"
        >
          <span class="shield-badge">词</span>
          <span>关键字拦截</span>
        </button>
        <button
          type="button"
          class="shield-nav-item"
          :class="{ active: activeTab === 'voiceprint' }"
          @click="activeTab = 'voiceprint'"
        >
          <span class="shield-badge">纹</span>
          <span>声纹拦截</span>
        </button>
      </aside>

      <!-- 关键字拦截 -->
      <div v-if="activeTab === 'keyword'" class="shield-main">
        <!-- 1. 启用系统词库 -->
        <section class="app-card step-card">
          <div class="step-head">
            <div class="step-title">
              <span class="step-num">1</span>
              <h2>启用系统词库</h2>
              <InfoTip text="勾选后，对应分类词库参与本账号全部话术通话检测，命中后立即挂机。未勾选可查看词条，但不会拦截。" />
            </div>
            <el-tag :type="enabledCount > 0 ? 'success' : 'warning'" size="small" class="tabular">
              {{ enabledCount > 0 ? `已启用 ${enabledCount} 类系统词库` : '未启用系统词库，仅检测专属关键词' }}
            </el-tag>
          </div>

          <div class="cat-list">
            <div v-for="cat in DS.sysCategories" :key="cat.id" class="cat-card" :class="{ active: cat.enabled }">
              <div class="cat-head" @click="cat.expanded = !cat.expanded">
                <div class="cat-left">
                  <div @click.stop>
                    <el-checkbox v-model="cat.enabled" @change="onCatToggle(cat)" />
                  </div>
                  <strong>{{ cat.name }}</strong>
                  <el-tag type="info" size="small" class="tabular">{{ cat.words.length }} 个词</el-tag>
                  <el-tag :type="cat.enabled ? 'success' : 'info'" size="small">{{ cat.enabled ? '拦截中' : '未启用' }}</el-tag>
                  <span class="cat-summary desktop-only">{{ cat.summary }}</span>
                </div>
                <div class="cat-right">
                  <div v-if="!cat.expanded" class="preview-chips desktop-only">
                    <span
                      v-for="w in cat.words.slice(0, 3)"
                      :key="w"
                      class="word-chip"
                      @click.stop="copyWord(w)"
                    >
                      {{ w }}
                    </span>
                    <span v-if="cat.words.length > 3" class="more-count">还有 {{ cat.words.length - 3 }} 个</span>
                  </div>
                  <el-button size="small" type="primary" plain @click.stop="cat.expanded = !cat.expanded">
                    {{ cat.expanded ? '收起' : '查看' }}
                  </el-button>
                </div>
              </div>

              <div v-if="cat.expanded" class="cat-body">
                <div v-if="DS.superAdminView" class="admin-strip">
                  <el-tag type="warning" size="small">超管 · 全平台策略</el-tag>
                  <el-checkbox v-model="cat.joinGlobalPool" @change="ElMessage.success('全局黑名单策略已更新')">
                    命中后写入全局黑名单
                  </el-checkbox>
                  <div class="days-inline">
                    <span>匹配有效天数</span>
                    <el-select v-model="cat.matchValidDays" size="small" style="width: 116px" @change="ElMessage.success('有效天数已更新')">
                      <el-option v-for="opt in VALID_DAY_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
                    </el-select>
                  </div>
                </div>

                <template v-if="DS.superAdminView && editingCatId === cat.id">
                  <el-input v-model="catEditDraft" type="textarea" :rows="6" />
                  <div class="edit-foot">
                    <el-button size="small" @click="editingCatId = null">取消</el-button>
                    <el-button size="small" type="primary" @click="saveSysCatWords(cat)">保存并生效</el-button>
                  </div>
                </template>
                <template v-else>
                  <div class="words-wrap">
                    <span v-for="w in cat.words" :key="w" class="word-chip" title="点击复制" @click="copyWord(w)">{{ w }}</span>
                  </div>
                  <div class="cat-foot">
                    <el-button size="small" @click="copyAllCat(cat)">复制全部 ({{ cat.words.length }})</el-button>
                    <el-button v-if="DS.superAdminView" size="small" type="primary" plain @click="openCatEdit(cat)">编辑词库</el-button>
                  </div>
                </template>
              </div>
            </div>
          </div>
        </section>

        <!-- 2. 本账号专属关键词 -->
        <section class="app-card step-card">
          <div class="step-head">
            <div class="step-title">
              <span class="step-num">2</span>
              <h2>本账号专属关键词</h2>
              <InfoTip text="系统词库未命中时继续匹配本账号专属词，支持英文逗号分隔及正则表达式；命中后立即挂机，且不会写入全平台全局库。" />
              <el-tag type="info" size="small" class="tabular">{{ DS.customWords.length }} 个词</el-tag>
            </div>
            <el-button v-if="!customEditing" size="small" type="primary" @click="openCustomEdit">编辑</el-button>
          </div>

          <template v-if="customEditing">
            <el-input
              v-model="customDraft"
              type="textarea"
              :rows="4"
              placeholder="多个关键词用英文逗号分隔，支持正则。例如：别再打了,不要再给我打电话"
            />
            <div class="edit-foot">
              <el-button size="small" @click="customEditing = false">取消</el-button>
              <el-button size="small" type="primary" @click="saveCustomWords">保存并生效</el-button>
            </div>
          </template>
          <template v-else>
            <div v-if="DS.customWords.length" class="words-wrap">
              <span v-for="w in DS.customWords" :key="w" class="word-chip" title="点击复制" @click="copyWord(w)">{{ w }}</span>
            </div>
            <div v-else class="empty-custom">还没有专属关键词</div>
          </template>
        </section>

        <!-- 3. 命中后加入本账号黑名单 -->
        <section class="app-card step-card">
          <div class="step-head">
            <div class="step-title">
              <span class="step-num">3</span>
              <h2>命中后加入本账号黑名单</h2>
              <InfoTip text="命中关键词时本次通话都会立即挂机；开启后同步将该号码写入本账号黑名单，有效期内不再拨打。" />
            </div>
            <el-tag :type="DS.joinBlacklist ? 'success' : 'info'" size="small">
              {{ DS.joinBlacklist ? '已开启自动加黑' : '仅挂机不加黑' }}
            </el-tag>
          </div>

          <div class="black-row">
            <el-checkbox v-model="DS.joinBlacklist" @change="onBlacklistToggle">
              命中后把号码加入本账号黑名单
            </el-checkbox>
            <div class="days-inline">
              <span>有效期</span>
              <el-select
                v-model="DS.blacklistDays"
                :disabled="!DS.joinBlacklist"
                style="width: 132px"
                @change="ElMessage.success('黑名单拦截有效期已更新并生效')"
              >
                <el-option v-for="opt in VALID_DAY_OPTIONS" :key="opt.value" :label="opt.label" :value="opt.value" />
              </el-select>
            </div>
          </div>
        </section>
      </div>

      <!-- 声纹拦截 -->
      <div v-else class="shield-main">
        <section class="app-card vp-switch-card">
          <div class="step-title">
            <h2>开启声纹拦截</h2>
            <el-tag :type="DS.voiceprintEnabled ? 'success' : 'info'" size="small">
              {{ DS.voiceprintEnabled ? '拦截中' : '已关闭' }}
            </el-tag>
            <InfoTip text="分析通话中对方音色，若匹配声纹库中已知的 AI 通话助理则立即挂断（需提前由人工对 AI 通话录音进行标注入库）。" />
          </div>
          <el-switch v-model="DS.voiceprintEnabled" @change="ElMessage.success(DS.voiceprintEnabled ? '声纹拦截已开启' : '声纹拦截已关闭')" />
        </section>

        <div v-if="DS.superAdminView" class="vp-filter-bar">
          <el-select v-model="vpAccount" clearable placeholder="全部生成账号" style="width: 190px">
            <el-option v-for="a in DS.voiceprintAccounts" :key="a.id" :label="a.label" :value="a.id" />
          </el-select>
          <el-input v-model="vpSearch" clearable placeholder="编号或对方号码..." style="width: 220px" />
        </div>

        <div class="app-card">
          <el-table :key="DS.superAdminView ? 'vp-admin' : 'vp-normal'" :data="filteredVoiceprints" stripe style="width: 100%" empty-text="暂无声纹">
            <el-table-column prop="id" label="编号" width="136" />
            <el-table-column label="入库时间" width="118">
              <template #default="{ row }">{{ row.createTime.slice(5, 16) }}</template>
            </el-table-column>
            <el-table-column v-if="DS.superAdminView" label="生成账号" width="120">
              <template #default="{ row }">
                <div>{{ row.markUsername }}</div>
                <div style="font-size: 11px; color: var(--app-text-muted)">{{ row.markRealName }}</div>
              </template>
            </el-table-column>
            <el-table-column v-if="DS.superAdminView" prop="phone" label="对方号码" width="126" />
            <el-table-column prop="callUuid" label="通话编号" min-width="124" />
            <el-table-column label="录音段数" width="90">
              <template #default="{ row }">
                <el-tag type="success" size="small" class="tabular">{{ row.segmentCount }} 段</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="命中次数" width="90">
              <template #default="{ row }">
                <el-tag :type="row.hitCount > 0 ? 'warning' : 'info'" size="small" class="tabular">{{ row.hitCount }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="最近命中" width="118">
              <template #default="{ row }">{{ row.lastHitTime ? row.lastHitTime.slice(5, 16) : '--' }}</template>
            </el-table-column>
            <el-table-column label="操作" width="138" fixed="right">
              <template #default="{ row }">
                <el-button size="small" type="primary" plain @click="audioTarget = row">试听</el-button>
                <el-button v-if="row.canDelete" size="small" type="danger" plain @click="deleteTarget = row">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>
    </div>

    <!-- 多段原始录音试听弹窗 -->
    <el-dialog :model-value="audioTarget !== null" title="原始录音" width="min(460px, 94vw)" @close="audioTarget = null">
      <div v-if="audioTarget" class="seg-list">
        <div class="seg-sub tabular">{{ audioTarget.phone }} · 共 {{ audioTarget.segments.length }} 段</div>
        <div v-for="seg in audioTarget.segments" :key="seg.sortNo" class="seg-card">
          <div class="seg-head">
            <strong>第 {{ seg.sortNo }} 段</strong>
            <el-tag type="info" size="small" class="tabular">{{ seg.durationLabel }}</el-tag>
          </div>
          <div class="seg-text">{{ seg.text }}</div>
          <el-button size="small" type="primary" plain @click="ElMessage.info(`正在播放 ${audioTarget.id} 第 ${seg.sortNo} 段录音`)">
            ▶ 播放音频
          </el-button>
        </div>
      </div>
    </el-dialog>

    <!-- 删除声纹不可逆确认弹窗 -->
    <el-dialog :model-value="deleteTarget !== null" title="删除声纹" width="min(400px, 94vw)" @close="deleteTarget = null">
      <div v-if="deleteTarget" class="del-confirm-body">
        <div class="del-title">确认删除声纹 {{ deleteTarget.id }}？</div>
        <div class="del-warn">删除后全系统不再使用这条声纹，且不可恢复。</div>
      </div>
      <template #footer>
        <el-button @click="deleteTarget = null">取消</el-button>
        <el-button type="danger" @click="confirmDeleteVp">确认删除</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watchEffect } from 'vue'
import { ElMessage } from 'element-plus'
import { adminApi } from '@/api/admin'
import { VALID_DAY_OPTIONS } from '@/data/seed'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import type { ShieldCategory, VoiceprintItem } from '@/types/domain'

const appStore = useAppStore()
const aiStore = useAiCallStore()
const DS = computed(() => aiStore.dayShield)

const activeTab = ref<'keyword' | 'voiceprint'>('keyword')
const customEditing = ref(false)
const customDraft = ref('')
const editingCatId = ref<string | null>(null)
const catEditDraft = ref('')

const vpAccount = ref('')
const vpSearch = ref('')
const audioTarget = ref<VoiceprintItem | null>(null)
const deleteTarget = ref<VoiceprintItem | null>(null)

watchEffect(() => {
  DS.value.superAdminView = appStore.isAdmin
  if (!appStore.isAdmin) {
    editingCatId.value = null
    vpAccount.value = ''
    vpSearch.value = ''
  }
})

async function syncShieldFromBackend() {
  try {
    const res = await adminApi.getShieldConfig()
    DS.value.sysCategories = (res.sysCategories || []).map(c => ({
      id: String(c.id),
      name: c.name,
      summary: c.summary,
      enabled: Boolean(c.enabled),
      expanded: false,
      joinGlobalPool: Boolean(c.joinGlobalPool),
      matchValidDays: c.matchValidDays ?? 30,
      words: Array.isArray(c.words) ? c.words : []
    }))
    DS.value.customWords = Array.isArray(res.customWords) ? res.customWords : []
    DS.value.joinBlacklist = Boolean(res.autoBlacklistEnabled)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载天盾配置失败')
  }
}

onMounted(syncShieldFromBackend)

const enabledCount = computed(() => DS.value.sysCategories.filter(c => c.enabled).length)

const filteredVoiceprints = computed(() =>
  DS.value.voiceprints.filter(v => {
    if (!DS.value.superAdminView) return true
    if (vpAccount.value && v.accountId !== vpAccount.value) return false
    if (vpSearch.value && !(v.id + v.phone + v.callUuid).toLowerCase().includes(vpSearch.value.trim().toLowerCase())) return false
    return true
  })
)

async function onCatToggle(cat: ShieldCategory) {
  try {
    await adminApi.toggleShieldCategory(Number(cat.id), cat.enabled)
    ElMessage.success(`系统词库「${cat.name}」已${cat.enabled ? '启用拦截' : '停用'}并热同步`)
  } catch (e: unknown) {
    cat.enabled = !cat.enabled
    ElMessage.error(e instanceof Error ? e.message : '切换失败')
  }
}

function copyWord(w: string) {
  navigator.clipboard?.writeText(w)
  ElMessage.success(`已复制词条「${w}」`)
}

function copyAllCat(cat: ShieldCategory) {
  navigator.clipboard?.writeText(cat.words.join(','))
  ElMessage.success(`已复制「${cat.name}」全部 ${cat.words.length} 个词条`)
}

function parseUniqueWords(raw: string): string[] {
  return Array.from(
    new Set(
      raw
        .split(/[\r\n,，;；]+/)
        .map(s => s.trim())
        .filter(Boolean)
    )
  )
}

function openCatEdit(cat: ShieldCategory) {
  catEditDraft.value = cat.words.join(',')
  editingCatId.value = cat.id
}

async function saveSysCatWords(cat: ShieldCategory) {
  const words = parseUniqueWords(catEditDraft.value)
  try {
    await adminApi.updateShieldCategory(Number(cat.id), {
      name: cat.name,
      summary: cat.summary,
      enabled: cat.enabled,
      joinGlobalPool: cat.joinGlobalPool,
      matchValidDays: cat.matchValidDays > 0 ? cat.matchValidDays : 30,
      words
    })
    cat.words = words
    editingCatId.value = null
    ElMessage.success(`系统词库「${cat.name}」已保存并热同步至语音引擎（${cat.words.length} 个词）`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存系统词库失败')
  }
}

function openCustomEdit() {
  customDraft.value = DS.value.customWords.join(',')
  customEditing.value = true
}

async function saveCustomWords() {
  const words = parseUniqueWords(customDraft.value)
  try {
    const res = await adminApi.saveShieldCustomWords(words, DS.value.joinBlacklist)
    DS.value.customWords = res.customWords
    customEditing.value = false
    ElMessage.success(`本账号专属关键词已保存并热同步（共 ${DS.value.customWords.length} 个词）`)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存专属关键词失败')
  }
}

async function onBlacklistToggle() {
  try {
    await adminApi.saveShieldCustomWords(DS.value.customWords, DS.value.joinBlacklist)
    ElMessage.success(DS.value.joinBlacklist ? '已开启：命中天盾词后自动加入黑名单' : '已关闭：命中天盾词仅挂机不加黑')
  } catch (e: unknown) {
    DS.value.joinBlacklist = !DS.value.joinBlacklist
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  }
}

function confirmDeleteVp() {
  if (!deleteTarget.value) return
  DS.value.voiceprints = DS.value.voiceprints.filter(v => v.id !== deleteTarget.value!.id)
  deleteTarget.value = null
  ElMessage.success('声纹记录已删除，全系统不再匹配该声纹')
}
</script>

<style scoped>
.role-switch {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--app-text-secondary);
}
.shield-layout {
  display: grid;
  grid-template-columns: 204px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.shield-nav {
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.shield-nav-item {
  width: 100%;
  min-height: 44px;
  padding: 8px 10px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--app-text-secondary);
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
}
.shield-nav-item:hover { background: var(--app-surface-hover); color: var(--app-text); }
.shield-nav-item.active { background: var(--app-primary-soft); color: var(--app-primary); font-weight: 600; }
.shield-badge {
  width: 26px;
  height: 26px;
  border-radius: 7px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
}
.shield-nav-item.active .shield-badge {
  background: var(--app-primary);
  color: #fff;
  border-color: var(--app-primary);
}
.shield-main {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}
.step-card {
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.step-head,
.vp-switch-card {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}
.vp-switch-card { padding: 16px 18px; }
.step-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.step-title h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 700;
}
.step-num {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--app-primary-soft);
  color: var(--app-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
}
.cat-list { display: flex; flex-direction: column; gap: 10px; }
.cat-card {
  border: 1px solid var(--app-border);
  border-radius: 10px;
  background: var(--app-surface-subtle);
  overflow: hidden;
}
.cat-card.active { border-color: var(--app-primary-border); }
.cat-head {
  padding: 12px 14px;
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  cursor: pointer;
}
.cat-head:hover { background: var(--app-surface-hover); }
.cat-left,
.cat-right,
.preview-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.cat-summary,
.more-count { font-size: 12px; color: var(--app-text-muted); }
.cat-body {
  padding: 12px 14px;
  border-top: 1px solid var(--app-border);
  background: var(--app-surface);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.admin-strip {
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--app-warning-soft);
  border: 1px solid rgba(217, 119, 6, 0.28);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  font-size: 12px;
}
.days-inline { display: inline-flex; align-items: center; gap: 8px; font-size: 12px; color: var(--app-text-secondary); }
.words-wrap { display: flex; flex-wrap: wrap; gap: 6px; }
.word-chip {
  padding: 3px 9px;
  border-radius: 6px;
  font-size: 12px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  color: var(--app-text-secondary);
  cursor: pointer;
}
.word-chip:hover {
  border-color: var(--app-primary);
  color: var(--app-primary);
  background: var(--app-primary-soft);
}
.cat-foot,
.edit-foot {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-top: 8px;
  border-top: 1px dashed var(--app-border);
}
.edit-foot { justify-content: flex-end; gap: 8px; border-top: none; padding-top: 0; }
.empty-custom {
  padding: 18px;
  text-align: center;
  color: var(--app-text-muted);
  font-size: 13px;
  background: var(--app-surface-subtle);
  border-radius: 8px;
  border: 1px dashed var(--app-border);
}
.black-row,
.vp-filter-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
}
.seg-list { display: flex; flex-direction: column; gap: 10px; }
.seg-sub { font-size: 12px; color: var(--app-text-muted); }
.seg-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  display: flex;
  flex-direction: column;
  gap: 6px;
  align-items: flex-start;
}
.seg-head { width: 100%; display: flex; justify-content: space-between; align-items: center; }
.seg-text { font-size: 12px; color: var(--app-text-secondary); }
.del-confirm-body { display: flex; flex-direction: column; gap: 8px; }
.del-title { font-size: 14px; font-weight: 600; }
.del-warn { font-size: 13px; color: var(--app-danger); }

@media (max-width: 900px) {
  .shield-layout { grid-template-columns: 1fr; }
  .shield-nav { display: grid; grid-template-columns: 1fr 1fr; }
}
</style>
