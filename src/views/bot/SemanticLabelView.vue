<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">语义标签</h1>
        <InfoTip text="全局生效、双向识别（同时扫描客户与机器人文本），命中后自动写入通话记录与防乱跳决策轨迹。" />
      </div>
      <el-button type="primary" @click="modalOpen = true">+ 新增标签</el-button>
    </div>

    <div class="app-card" v-loading="loading">
      <el-table :data="aiStore.semanticLabels" stripe style="width: 100%">
        <el-table-column label="索引名称" width="180">
          <template #default="{ row }"><el-tag type="primary">{{ row.name }}</el-tag></template>
        </el-table-column>
        <el-table-column prop="keys" label="关键字集合" min-width="240" />
        <el-table-column prop="hits" label="近 7 日命中" width="110" class-name="tabular" />
        <el-table-column prop="updatedAt" label="更新时间" width="160" class-name="tabular" />
        <el-table-column label="操作" width="90" align="center">
          <template #default="{ row }">
            <el-button size="small" type="danger" plain @click="removeLabel(row.id)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="modalOpen" title="新建语义标签" width="min(500px, 94vw)">
      <el-form label-position="top">
        <el-form-item label="索引名称" required>
          <el-input v-model="name" placeholder="例如：明确预约意向" />
        </el-form-item>
        <el-form-item label="关键字集合（英文逗号分隔）" required>
          <el-input v-model="keys" type="textarea" :rows="3" placeholder="明天来,约一下,发定位" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="modalOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveLabel">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAiCallStore } from '@/stores/aicall'
import InfoTip from '@/components/InfoTip.vue'

const aiStore = useAiCallStore()
const loading = ref(false)
const saving = ref(false)
const modalOpen = ref(false)
const name = ref('')
const keys = ref('')

onMounted(async () => {
  loading.value = true
  try {
    await aiStore.fetchSemanticLabels()
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载语义标签失败')
  } finally {
    loading.value = false
  }
})

async function saveLabel() {
  if (!name.value.trim() || !keys.value.trim()) {
    ElMessage.warning('请填写索引名称和关键字集合')
    return
  }
  saving.value = true
  try {
    await aiStore.createSemanticLabel(name.value.trim(), keys.value.trim())
    name.value = ''
    keys.value = ''
    modalOpen.value = false
    ElMessage.success('语义标签已新增并持久化')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '新增失败')
  } finally {
    saving.value = false
  }
}

async function removeLabel(id: number) {
  try {
    await ElMessageBox.confirm('确认删除该语义标签？', '删除确认', { type: 'warning' })
    await aiStore.deleteSemanticLabel(id)
    ElMessage.success('语义标签已删除')
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}
</script>
