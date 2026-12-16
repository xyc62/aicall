<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">我的客户</h1>
        <InfoTip text="集中管理 AI 外呼自动转化的高意向客户与从公海领取的客户，支持写跟进并自动生成「工作提醒」、修改状态及释放回公海。" />
      </div>
      <div class="header-ops">
        <el-button class="mob-touch" @click="loadData">刷新</el-button>
        <el-button class="mob-touch" type="primary" @click="openCreate">+ 新增客户</el-button>
      </div>
    </div>

    <div class="app-card list-card" v-loading="loading">
      <div class="filter-bar">
        <el-input v-model="filters.q" placeholder="搜索姓名、手机号或来源..." clearable style="max-width: 240px" @keyup.enter="loadData" />
        <el-select v-model="filters.grade" clearable placeholder="全部意向" style="width: 140px" @change="loadData">
          <el-option value="A" label="A类(较强)" />
          <el-option value="B" label="B类(一般)" />
          <el-option value="C" label="C类(很少)" />
          <el-option value="D" label="D类(需筛选)" />
        </el-select>
        <el-select v-model="filters.status" placeholder="全部状态" style="width: 130px" @change="loadData">
          <el-option value="all" label="全部状态" />
          <el-option value="following" label="跟进中" />
          <el-option value="converted" label="已成交" />
          <el-option value="invalid" label="暂不跟进" />
        </el-select>
        <el-button class="mob-touch" @click="loadData">查询</el-button>
      </div>

      <el-table v-if="!appStore.isMobile" :data="customers" stripe style="width: 100%" empty-text="暂无名下客户，可前往「客户公海」领取或新建档案">
        <el-table-column prop="name" label="客户姓名" width="110" />
        <el-table-column prop="phone" label="联系方式" width="135" class-name="tabular" />
        <el-table-column label="意向等级" width="120">
          <template #default="{ row }">
            <el-tag :type="gradeType(row.grade)" size="small">{{ row.grade }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="source" label="来源渠道/话术" min-width="180" show-overflow-tooltip />
        <el-table-column label="标签" min-width="150">
          <template #default="{ row }">
            <el-tag v-for="t in row.tags" :key="t" type="info" size="small" style="margin: 2px 4px 2px 0">{{ t }}</el-tag>
            <span v-if="!row.tags.length">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="nextFollowAt" label="下次跟进" width="145" class-name="tabular" />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 'converted' ? 'success' : row.status === 'invalid' ? 'info' : 'primary'" size="small">
              {{ row.statusLabel }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="200" align="center" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" plain @click="openFollow(row)">写跟进</el-button>
            <el-button size="small" type="warning" link @click="release(row)">退回公海</el-button>
            <el-button size="small" type="danger" link @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in customers" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong>{{ row.name }} · <span class="tabular">{{ row.phone }}</span></strong>
            <el-tag :type="gradeType(row.grade)" size="small">{{ row.grade }}</el-tag>
          </div>
          <div class="m-sub">来源：{{ row.source }} · 状态：{{ row.statusLabel }}</div>
          <div class="m-sub" v-if="row.nextFollowAt">下次跟进：{{ row.nextFollowAt }}</div>
          <div class="m-ops">
            <el-button class="mob-touch" size="small" type="primary" plain @click="openFollow(row)">写跟进</el-button>
            <el-button class="mob-touch" size="small" type="warning" plain @click="release(row)">退回公海</el-button>
            <el-button class="mob-touch" size="small" type="danger" plain @click="remove(row)">删除</el-button>
          </div>
        </div>
        <el-empty v-if="!customers.length" description="暂无名下客户" />
      </div>
    </div>

    <!-- 新增客户弹窗 -->
    <el-dialog v-model="createOpen" title="新增客户档案" width="min(480px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <div class="form-grid-2">
          <el-form-item label="客户姓名" required>
            <el-input v-model="createForm.name" placeholder="输入客户姓名" />
          </el-form-item>
          <el-form-item label="联系方式" required>
            <el-input v-model="createForm.phone" placeholder="输入手机号" />
          </el-form-item>
        </div>
        <div class="form-grid-2">
          <el-form-item label="意向等级">
            <el-select v-model="createForm.grade" style="width: 100%">
              <el-option value="A类(较强)" label="A类(较强)" />
              <el-option value="B类(一般)" label="B类(一般)" />
              <el-option value="C类(很少)" label="C类(很少)" />
            </el-select>
          </el-form-item>
          <el-form-item label="来源渠道">
            <el-input v-model="createForm.source" placeholder="如：人工录入 / 微信咨询" />
          </el-form-item>
        </div>
        <el-form-item label="客户标签（逗号分隔）">
          <el-input v-model="createForm.tagsText" placeholder="如：高三家长,预约回访" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">保存档案</el-button>
      </template>
    </el-dialog>

    <!-- 写跟进弹窗 -->
    <el-dialog v-model="followOpen" :title="`客户跟进 · ${followTarget?.name || ''}`" width="min(480px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <div class="form-grid-2">
          <el-form-item label="意向等级">
            <el-select v-model="followForm.grade" style="width: 100%">
              <el-option value="A类(较强)" label="A类(较强)" />
              <el-option value="B类(一般)" label="B类(一般)" />
              <el-option value="C类(很少)" label="C类(很少)" />
              <el-option value="D类(需筛选)" label="D类(需筛选)" />
            </el-select>
          </el-form-item>
          <el-form-item label="跟进状态">
            <el-select v-model="followForm.status" style="width: 100%">
              <el-option value="following" label="跟进中" />
              <el-option value="converted" label="已成交" />
              <el-option value="invalid" label="暂不跟进" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="下次跟进时间（留空默认 2 小时后）">
          <el-date-picker
            v-model="followForm.nextFollowAt"
            type="datetime"
            format="YYYY-MM-DD HH:mm"
            value-format="YYYY-MM-DD HH:mm"
            placeholder="选择下次跟进时间"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="本次跟进记录（将同步生成工作提醒）">
          <el-input v-model="followForm.followNote" type="textarea" :rows="3" placeholder="记录沟通结论与下次回访重点..." />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="followOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitFollow">保存跟进</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { crmApi, type CrmCustomerItem } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const appStore = useAppStore()
const loading = ref(false)
const saving = ref(false)
const createOpen = ref(false)
const followOpen = ref(false)
const customers = ref<CrmCustomerItem[]>([])
const followTarget = ref<CrmCustomerItem | null>(null)

const filters = reactive({ q: '', grade: '', status: 'all' })
const createForm = reactive({ name: '', phone: '', grade: 'A类(较强)', source: '人工录入', tagsText: '' })
const followForm = reactive({ grade: 'A类(较强)', status: 'following', nextFollowAt: '', followNote: '' })

async function loadData() {
  loading.value = true
  try {
    customers.value = await crmApi.listCustomers(filters)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载客户列表失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  createForm.name = ''
  createForm.phone = ''
  createForm.grade = 'A类(较强)'
  createForm.source = '人工录入'
  createForm.tagsText = ''
  createOpen.value = true
}

async function submitCreate() {
  if (!createForm.name.trim() || !createForm.phone.trim()) {
    ElMessage.warning('请填写客户姓名与联系方式')
    return
  }
  saving.value = true
  try {
    const tags = createForm.tagsText.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean)
    await crmApi.createCustomer({
      name: createForm.name.trim(),
      phone: createForm.phone.trim(),
      grade: createForm.grade,
      source: createForm.source.trim(),
      tags
    })
    ElMessage.success('客户档案已创建并入库')
    createOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '创建客户失败')
  } finally {
    saving.value = false
  }
}

function openFollow(row: CrmCustomerItem) {
  followTarget.value = row
  followForm.grade = row.grade || 'B类(一般)'
  followForm.status = row.status || 'following'
  followForm.nextFollowAt = row.nextFollowAt || ''
  followForm.followNote = ''
  followOpen.value = true
}

async function submitFollow() {
  if (!followTarget.value) return
  saving.value = true
  try {
    await crmApi.updateCustomer(followTarget.value.id, {
      grade: followForm.grade,
      status: followForm.status,
      nextFollowAt: followForm.nextFollowAt.trim(),
      followNote: followForm.followNote.trim(),
      createReminder: !!followForm.followNote.trim()
    })
    ElMessage.success('跟进状态已更新')
    followOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存跟进失败')
  } finally {
    saving.value = false
  }
}

async function release(row: CrmCustomerItem) {
  try {
    await ElMessageBox.confirm(`确认将客户「${row.name}」退回客户公海？`, '释放确认', { type: 'warning' })
    await crmApi.releaseToSea(row.id, '坐席手动释放回公海')
    ElMessage.success(`已将「${row.name}」释放回公海`)
    await loadData()
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '释放失败')
  }
}

async function remove(row: CrmCustomerItem) {
  try {
    await ElMessageBox.confirm(`确认永久删除客户「${row.name}」？`, '删除确认', { type: 'warning' })
    await crmApi.deleteCustomer(row.id)
    ElMessage.success('客户档案已删除')
    await loadData()
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

function gradeType(g: string) {
  if (g.startsWith('A')) return 'success'
  if (g.startsWith('B')) return 'primary'
  if (g.startsWith('D')) return 'danger'
  return 'warning'
}

onMounted(loadData)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; }
.list-card { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
.filter-bar { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.form-grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 0 12px; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-top, .m-ops { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; }
.m-sub { font-size: 12px; color: var(--app-text-secondary); }
@media (max-width: 767px) {
  .form-grid-2 { grid-template-columns: 1fr; }
  .mob-touch { min-height: 40px; }
  .filter-bar > * { width: 100% !important; max-width: none !important; }
  .m-ops .el-button { flex: 1; }
  .m-ops :deep(.el-button + .el-button) { margin-left: 0; }
}
</style>
