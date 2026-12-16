<template>
  <div
    class="vf-node-card"
    :class="{ selected: isSelected }"
    @dblclick.stop="emit('open-edit', nodeData.id)"
  >
    <!-- 顶部入边锚点 -->
    <Handle type="target" :position="Position.Top" class="vf-top-handle" />

    <div class="vf-node-head">
      <div class="vf-node-title">
        <span class="vf-type-dot" :style="{ background: typeMeta.color }" />
        <span class="vf-name-text">{{ nodeData.name }}</span>
      </div>
      <div class="vf-badges">
        <span
          class="vf-badge"
          :class="nodeData.isRecord ? 'badge-blue' : 'badge-red'"
          :title="nodeData.isRecord ? '已设置录音' : '待录音'"
        >
          {{ nodeData.isRecord ? '♪' : '●' }}
        </span>
        <span v-if="nodeData.isBreak" class="vf-badge badge-blue" title="已设置打断">⚡</span>
        <span
          v-if="nodeData.setGrade"
          class="vf-badge badge-green"
          :title="`已设置客户等级：${nodeData.grade}`"
        >
          {{ (nodeData.grade || 'A').charAt(0) }}
        </span>
        <span v-if="nodeData.enabledLlm" class="vf-badge badge-orange" title="已开启大模型回答">AI</span>
        <button
          type="button"
          class="vf-edit-btn nodrag"
          title="配置节点"
          @click.stop="emit('open-edit', nodeData.id)"
        >
          <el-icon :size="12"><Edit /></el-icon>
        </button>
      </div>
    </div>

    <div class="vf-node-body">{{ nodeData.aiword || '未填写播报话术' }}</div>

    <!-- 跳转节点底部 -->
    <div v-if="nodeData.nodeType === 301" class="vf-jump-foot">
      <span>{{ jumpDesc }}</span>
      <span class="vf-dbl-hint">双击编辑</span>
    </div>

    <!-- 普通节点单行出口按钮区（严格不换行且完整在卡片内部，Handle 精准位于按钮底边正中） -->
    <div v-else class="vf-ports-row">
      <template v-if="nodeData.allBranchSwitch">
        <div class="vf-port-btn port-accept nodrag">
          <span>全部（全量流转）</span>
          <Handle
            id="all"
            type="source"
            :position="Position.Bottom"
            class="vf-port-handle"
          />
        </div>
      </template>
      <template v-else>
        <div
          v-for="b in activeBranches"
          :key="b.id"
          class="vf-port-btn nodrag"
          :class="branchClass(b)"
        >
          <span>{{ b.title }}</span>
          <Handle
            :id="String(b.id)"
            type="source"
            :position="Position.Bottom"
            class="vf-port-handle"
          />
        </div>
      </template>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Handle, Position } from '@vue-flow/core'
import { Edit } from '@element-plus/icons-vue'
import type { FlowBranch, FlowNodeItem } from '@/types/domain'

const props = defineProps<{
  data: {
    node: FlowNodeItem
    selectedNodeId: number | null
  }
}>()

const emit = defineEmits<{
  (e: 'open-edit', nodeId: number): void
}>()

const nodeData = computed(() => props.data.node)
const isSelected = computed(() => props.data.selectedNodeId === props.data.node.id)

const typeMeta = computed(() => {
  const map: Record<number, { label: string; color: string }> = {
    101: { label: '语音节点', color: 'var(--app-primary)' },
    102: { label: '采集节点', color: '#8b5cf6' },
    103: { label: '文字节点', color: '#0ea5e9' },
    104: { label: 'IVR节点', color: 'var(--app-warning)' },
    301: { label: '跳转节点', color: 'var(--app-success)' }
  }
  return map[nodeData.value.nodeType] || map[101]
})

const activeBranches = computed(() => (nodeData.value.branches || []).filter(b => b.checked))

const jumpDesc = computed(() => {
  const n = nodeData.value
  if (n.jumpType === 'hangup') return '下一步：挂机'
  if (n.jumpType === 'next') return '下一步：下一主动流程'
  if (n.jumpType === 'transfer') return '下一步：转人工'
  if (n.jumpType === 'specified') return `下一步：${n.jumpTargetFlowName || '指定流程'}`
  return '下一步：执行下一步'
})

function branchClass(b: FlowBranch): string {
  if (b.attr === '拒绝' || b.sysName === 'SYS_REFUSE') return 'port-refuse'
  if (b.attr === '否定' || b.sysName === 'SYS_DENY') return 'port-deny'
  if (b.attr === '肯定' || b.sysName === 'SYS_ACCEPT') return 'port-accept'
  return 'port-default'
}
</script>

<style scoped>
.vf-node-card {
  position: relative;
  display: flex;
  flex-direction: column;
  width: fit-content;
  min-width: 256px;
  background: var(--app-surface);
  border: 1.5px solid var(--app-border-strong);
  border-radius: 10px;
  box-shadow: var(--app-shadow-sm);
  transition: border-color 0.15s, box-shadow 0.15s;
}
.vf-node-card.selected {
  border-color: var(--app-primary);
  box-shadow: 0 0 0 3px var(--app-primary-soft), var(--app-shadow-md);
}
.vf-top-handle {
  width: 9px;
  height: 9px;
  background: var(--app-surface);
  border: 2px solid var(--app-border-strong);
  top: -5px;
}
.vf-node-card.selected .vf-top-handle {
  border-color: var(--app-primary);
  background: var(--app-primary);
}
.vf-node-head {
  width: 0;
  min-width: 100%;
  padding: 8px 10px;
  border-bottom: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  border-radius: 8px 8px 0 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.vf-node-title {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 12px;
  font-weight: 600;
  color: var(--app-text);
}
.vf-type-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.vf-name-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.vf-badges {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}
.vf-badge {
  width: 19px;
  height: 19px;
  border-radius: 4px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
}
.badge-blue { background: var(--app-primary-soft); color: var(--app-primary); }
.badge-red { background: var(--app-danger-soft); color: var(--app-danger); }
.badge-green { background: var(--app-success-soft); color: var(--app-success); }
.badge-orange { background: var(--app-warning-soft); color: var(--app-warning); }
.vf-edit-btn {
  width: 22px;
  height: 22px;
  border-radius: 5px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--app-text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.vf-edit-btn:hover {
  background: var(--app-surface-hover);
  border-color: var(--app-border);
  color: var(--app-primary);
}
.vf-node-body {
  width: 0;
  min-width: 100%;
  padding: 9px 10px;
  font-size: 12px;
  color: var(--app-text-secondary);
  line-height: 1.45;
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.vf-jump-foot {
  width: 0;
  min-width: 100%;
  padding: 7px 10px;
  border-top: 1px solid var(--app-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  font-weight: 600;
  color: var(--app-success);
}
.vf-dbl-hint {
  font-size: 11px;
  font-weight: 500;
  color: var(--app-text-muted);
  background: var(--app-surface-hover);
  padding: 1px 6px;
  border-radius: 999px;
}
.vf-ports-row {
  padding: 7px 10px 6px;
  border-top: 1px dashed var(--app-border);
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  justify-content: center;
  gap: 6px;
  white-space: nowrap;
}
.vf-port-btn {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  padding: 2px 9px;
  border-radius: 5px;
  font-size: 11px;
  font-weight: 600;
  border: 1px solid transparent;
  white-space: nowrap;
}
.port-refuse {
  background: color-mix(in srgb, var(--app-danger) 12%, var(--app-surface));
  color: var(--app-danger);
  border-color: color-mix(in srgb, var(--app-danger) 35%, var(--app-surface));
}
.port-deny {
  background: color-mix(in srgb, var(--app-warning) 14%, var(--app-surface));
  color: var(--app-warning);
  border-color: color-mix(in srgb, var(--app-warning) 38%, var(--app-surface));
}
.port-accept {
  background: color-mix(in srgb, var(--app-primary) 12%, var(--app-surface));
  color: var(--app-primary);
  border-color: color-mix(in srgb, var(--app-primary) 35%, var(--app-surface));
}
.port-default {
  background: var(--app-surface-subtle);
  color: var(--app-text-secondary);
  border-color: var(--app-border-strong);
}
.vf-port-handle {
  width: 8px;
  height: 8px;
  min-width: 8px;
  min-height: 8px;
  bottom: -6px !important;
  top: auto !important;
  left: 50% !important;
  transform: translateX(-50%) !important;
  background: currentColor;
  border: 1.5px solid var(--app-surface);
  cursor: crosshair;
  z-index: 10;
}
</style>
