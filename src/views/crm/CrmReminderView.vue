<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">工作提醒</h1>
        <InfoTip text="统一汇聚高意向自动生成的回访任务与手动安排的跟进提醒，支持一键勾选完成与重新打开。" />
      </div>
      <div class="header-ops">
        <el-button class="mob-touch" @click="loadData">刷新</el-button>
        <el-button class="mob-touch" type="primary" @click="openCreate">+ 新建提醒</el-button>
      </div>
    </div>

    <div class="app-card list-card" v-loading="loading">
      <div class="filter-bar">
        <el-segmented
          v-model="statusFilter"
          :options="[
            { label: '待处理', value: 'pending' },
            { label: '已完成', value: 'done' },
            { label: '全部', value: 'all' }
          ]"
          @change="loadData"
        />
      </div>

      <el-table v-if="!appStore.isMobile" :data="reminders" stripe style="width: 100%" empty-text="当前暂无工作提醒">
        <el-table-column prop="title" label="提醒事项" min-width="260" />
        <el-table-column label="关联客户" width="180">
          <template #default="{ row }">
            <span v-if="row.customerName">{{ row.customerName }} · <span class="tabular">{{ row.customerPhone }}</span></span>
            <span v-else class="sub-line">—</span>
          </template>
        </el-table-column>
        <el-table-column label="计划提醒时间" width="175" class-name="tabular">
          <template #default="{ row }">
            <span :style="row.overdue ? 'color: var(--app-danger); font-weight: 600' : ''">{{ row.remindAt }}</span>
            <el-tag v-if="row.overdue" size="small" type="danger" style="margin-left: 6px">已逾期</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 'done' ? 'success' : 'warning'" size="small">
              {{ row.status === 'done' ? '已完成' : '待跟进' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="160" align="center" fixed="right">
          <template #default="{ row }">
            <el-button
              size="small"
              :type="row.status === 'done' ? 'info' : 'success'"
              plain
              @click="toggleStatus(row)"
            >
              {{ row.status === 'done' ? '重开' : '完成' }}
            </el-button>
            <el-button size="small" type="danger" link @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in reminders" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong>{{ row.title }}</strong>
            <el-tag :type="row.status === 'done' ? 'success' : row.overdue ? 'danger' : 'warning'" size="small">
              {{ row.status === 'done' ? '已完成' : row.overdue ? '已逾期' : '待跟进' }}
            </el-tag>
          </div>
          <div class="m-sub" v-if="row.customerName">客户：{{ row.customerName }} · {{ row.customerPhone }}</div>
          <div class="m-sub tabular">提醒时间：{{ row.remindAt }}</div>
          <div class="m-ops">
            <el-button class="mob-touch" size="small" :type="row.status === 'done' ? 'info' : 'success'" plain @click="toggleStatus(row)">
              {{ row.status === 'done' ? '重新打开' : '标记完成' }}
            </el-button>
            <el-button class="mob-touch" size="small" type="danger" plain @click="remove(row)">删除</el-button>
          </div>
        </div>
        <el-empty v-if="!reminders.length" description="当前暂无工作提醒" />
      </div>
    </div>

    <el-dialog v-model="createOpen" title="新建工作提醒" width="min(460px, 94vw)" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="提醒事项标题" required>
          <el-input v-model="form.title" placeholder="如：今晚 8 点回访高三周家长确认志愿方案" />
        </el-form-item>
        <el-form-item label="提醒时间（留空默认 2 小时后）">
          <el-date-picker
            v-model="form.remindAt"
            type="datetime"
            format="YYYY-MM-DD HH:mm"
            value-format="YYYY-MM-DD HH:mm"
            placeholder="选择提醒日期时间"
            style="width: 100%"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">创建提醒</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { crmApi, type CrmReminderItem } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const appStore = useAppStore()
const loading = ref(false)
const saving = ref(false)
const createOpen = ref(false)
const statusFilter = ref<'pending' | 'done' | 'all'>('pending')
const reminders = ref<CrmReminderItem[]>([])

const form = reactive({ title: '', remindAt: '' })

async function loadData() {
  loading.value = true
  try {
    reminders.value = await crmApi.listReminders(statusFilter.value)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载工作提醒失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.title = ''
  form.remindAt = ''
  createOpen.value = true
}

async function submitCreate() {
  if (!form.title.trim()) {
    ElMessage.warning('请填写提醒事项标题')
    return
  }
  saving.value = true
  try {
    await crmApi.createReminder({ title: form.title.trim(), remindAt: form.remindAt.trim() })
    ElMessage.success('工作提醒已创建')
    createOpen.value = false
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '创建提醒失败')
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row: CrmReminderItem) {
  const next = row.status === 'done' ? 'pending' : 'done'
  try {
    await crmApi.setReminderStatus(row.id, next)
    ElMessage.success(next === 'done' ? '已标记完成' : '已重新打开提醒')
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '更新状态失败')
  }
}

async function remove(row: CrmReminderItem) {
  try {
    await ElMessageBox.confirm(`确认删除提醒「${row.title}」？`, '删除确认', { type: 'warning' })
    await crmApi.deleteReminder(row.id)
    ElMessage.success('提醒已删除')
    await loadData()
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

onMounted(loadData)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; flex-wrap: wrap; }
.list-card { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.sub-line { font-size: 12px; color: var(--app-text-muted); }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-top, .m-ops { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.m-sub { font-size: 12px; color: var(--app-text-secondary); }
@media (max-width: 767px) {
  .mob-touch { min-height: 40px; }
  .m-ops .el-button { flex: 1; }
  .m-ops :deep(.el-button + .el-button) { margin-left: 0; }
}
</style>
