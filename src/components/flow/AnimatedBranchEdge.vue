<template>
  <g class="vf-branch-edge-group" @click.stop="emit('select-edge', id)">
    <!-- 宽点击热区，点击任意连线即可选中并显示中点删除按钮 -->
    <path :d="pathData[0]" fill="none" stroke="transparent" stroke-width="16" class="vf-edge-hit" />
    <BaseEdge
      :id="id"
      :path="pathData[0]"
      :marker-end="markerEnd"
      :style="edgeStyle"
      :class="edgeClass"
    />
  </g>

  <EdgeLabelRenderer v-if="isEdgeSelected">
    <div
      :style="{
        position: 'absolute',
        transform: `translate(-50%, -50%) translate(${pathData[1]}px, ${pathData[2]}px)`,
        pointerEvents: 'all'
      }"
      class="nodrag nopan"
    >
      <button
        type="button"
        class="vf-edge-del-btn"
        title="删除连线（也可按 Delete 键）"
        @click.stop="emit('delete-edge', id)"
      >
        ×
      </button>
    </div>
  </EdgeLabelRenderer>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { BaseEdge, EdgeLabelRenderer, getBezierPath, type EdgeProps } from '@vue-flow/core'

const props = defineProps<EdgeProps>()

const emit = defineEmits<{
  (e: 'select-edge', edgeId: string): void
  (e: 'delete-edge', edgeId: string): void
}>()

const pathData = computed(() =>
  getBezierPath({
    sourceX: props.sourceX,
    sourceY: props.sourceY,
    sourcePosition: props.sourcePosition,
    targetX: props.targetX,
    targetY: props.targetY,
    targetPosition: props.targetPosition
  })
)

const isEdgeSelected = computed(() => Boolean(props.data?.isEdgeSelected))
const isConnectedHighlight = computed(() => Boolean(props.data?.isConnectedHighlight))
const isDimmed = computed(() => Boolean(props.data?.isDimmed))

const edgeClass = computed(() => ({
  'vf-edge-active': isConnectedHighlight.value || isEdgeSelected.value,
  'vf-edge-dim': isDimmed.value && !isConnectedHighlight.value && !isEdgeSelected.value
}))

const edgeStyle = computed(() => ({
  stroke: (props.data?.color as string) || 'var(--app-text-muted)',
  strokeWidth: isEdgeSelected.value ? 2.8 : isConnectedHighlight.value ? 2.6 : 2
}))
</script>

<style scoped>
.vf-edge-hit {
  cursor: pointer;
  pointer-events: stroke;
}
.vf-edge-del-btn {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  border: 2px solid var(--app-surface);
  background: var(--app-danger);
  color: #ffffff;
  font-size: 14px;
  font-weight: 700;
  line-height: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  box-shadow: 0 2px 8px rgba(220, 38, 38, 0.35);
  transition: transform 0.14s ease;
}
.vf-edge-del-btn:hover {
  transform: scale(1.12);
}
</style>
