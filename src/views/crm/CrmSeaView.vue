<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">客户公海</h1>
        <InfoTip text="AI 外呼自动产出的高意向客户或退回公海的线索汇聚于此，支持并发安全原子抢单领取至「我的客户」，并自动触发 CRM 转移通知。" />
      </div>
      <div class="header-ops">
        <el-button class="mob-touch" @click="loadData">刷新公海</el-button>
      </div>
    </div>

    <div class="app-card list-card" v-loading="loading">
      <div class="filter-bar">
        <el-input v-model="filters.q" placeholder="搜索姓名、号码或来源..." clearable style="max-width: 240px" @keyup.enter="loadData" />
        <el-select v-model="filters.grade" clearable placeholder="全部意向" style="width: 140px" @change="loadData">
          <el-option value="A" label="A类(较强)" />
          <el-option value="B" label="B类(一般)" />
          <el-option value="C" label="C类(很少)" />
        </el-select>
        <el-button class="mob-touch" @click="loadData">查询</el-button>
      </div>

      <el-table v-if="!appStore.isMobile" :data="seaCustomers" stripe style="width: 100%" empty-text="当前公海暂无待领取客户">
        <el-table-column prop="name" label="客户姓名" width="110" />
        <el-table-column prop="phone" label="联系方式" width="135" class-name="tabular" />
        <el-table-column label="意向等级" width="120">
          <template #default="{ row }">
            <el-tag :type="row.grade.startsWith('A') ? 'success' : 'primary'" size="small">{{ row.grade }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="source" label="来源话术" min-width="180" show-overflow-tooltip />
        <el-table-column label="入池原因" min-width="150">
          <template #default="{ row }">
            <el-tag type="warning" size="small">{{ row.seaReason || '公海待分配' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="lastCallAt" label="最近呼叫时间" width="150" class-name="tabular" />
        <el-table-column label="操作" width="115" align="center" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" :loading="claimingId === row.id" @click="claim(row)">领取客户</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-else class="mobile-list">
        <div v-for="row in seaCustomers" :key="row.id" class="mobile-item">
          <div class="m-top">
            <strong>{{ row.name }} · <span class="tabular">{{ row.phone }}</span></strong>
            <el-tag :type="row.grade.startsWith('A') ? 'success' : 'primary'" size="small">{{ row.grade }}</el-tag>
          </div>
          <div class="m-sub">来源：{{ row.source }}</div>
          <div class="m-sub">入池：{{ row.seaReason || '公海待分配' }} · {{ row.lastCallAt }}</div>
          <el-button class="mob-touch" size="small" type="primary" :loading="claimingId === row.id" @click="claim(row)">
            领取至我的客户
          </el-button>
        </div>
        <el-empty v-if="!seaCustomers.length" description="当前公海暂无待领取客户" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { crmApi, type CrmCustomerItem } from '@/api/crm'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'

const appStore = useAppStore()
const loading = ref(false)
const claimingId = ref<number | null>(null)
const seaCustomers = ref<CrmCustomerItem[]>([])
const filters = reactive({ q: '', grade: '' })

async function loadData() {
  loading.value = true
  try {
    seaCustomers.value = await crmApi.listSea(filters)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载客户公海失败')
  } finally {
    loading.value = false
  }
}

async function claim(row: CrmCustomerItem) {
  if (claimingId.value !== null) return
  claimingId.value = row.id
  try {
    await crmApi.claimSea(row.id)
    ElMessage.success(`已领取「${row.name}」至我的客户，并生成首次回访提醒`)
    await loadData()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '领取客户失败')
    await loadData()
  } finally {
    claimingId.value = null
  }
}

onMounted(loadData)
</script>

<style scoped>
.header-ops { display: flex; gap: 8px; }
.list-card { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
.filter-bar { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.mobile-list { display: flex; flex-direction: column; gap: 10px; }
.mobile-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.m-sub { font-size: 12px; color: var(--app-text-secondary); }
@media (max-width: 767px) {
  .mob-touch { min-height: 40px; width: 100%; }
  .filter-bar > * { width: 100% !important; max-width: none !important; }
}
</style>
