<template>
  <div class="flow-editor-root">
    <!-- 左侧子流程栏（桌面竖排 / 移动端顶部横滑） -->
    <aside class="subflow-sidebar">
      <el-button type="primary" size="small" class="add-sub-btn" @click="addSubflow">
        + 添加{{ flowType === 10 ? '主流程' : '多轮流程' }}
      </el-button>

      <div
        v-for="f in flowList"
        :key="f.id"
        class="subflow-item"
        :class="{ active: activeFlow?.id === f.id }"
        @click="selectSubflow(f.id)"
      >
        <template v-if="renamingId === f.id">
          <el-input
            v-model="renameDraft"
            size="small"
            @click.stop
            @keyup.enter="commitRename(f.id)"
            @keyup.esc="renamingId = null"
          />
          <el-button type="primary" size="small" @click.stop="commitRename(f.id)">存</el-button>
        </template>
        <template v-else>
          <span class="subflow-name">{{ f.name }}</span>
          <div class="subflow-ops">
            <span class="subflow-count tabular">{{ f.nodes.length }}</span>
            <button type="button" class="sub-icon-btn" title="重命名流程" @click.stop="startRename(f)">
              <el-icon :size="13"><Edit /></el-icon>
            </button>
            <button type="button" class="sub-icon-btn danger" title="删除流程" @click.stop="deleteSubflow(f.id)">
              <el-icon :size="13"><Delete /></el-icon>
            </button>
          </div>
        </template>
      </div>

      <div v-if="!flowList.length" class="subflow-empty">暂无子流程</div>
    </aside>

    <!-- 中间 Vue Flow 编排工作区 -->
    <div class="canvas-stage">
      <!-- 顶部 5 类节点面板 -->
      <div class="palette-bar">
        <div class="palette-chips">
          <button
            v-for="item in paletteItems"
            :key="item.type"
            type="button"
            class="palette-chip"
            draggable="true"
            @dragstart="onPaletteDragStart($event, item.type)"
            @click="addNode(item.type)"
          >
            <span class="p-dot" :style="{ background: item.color }" />
            <span>+ {{ item.label }}</span>
          </button>
        </div>

        <div class="palette-right">
          <InfoTip text="点击或拖拽上方节点加入画布；单击节点高亮上下游动态虚线；单击连线可点中点 × 或按 Delete 删除；从出口按钮拖拽可连接目标节点；双击节点打开右侧配置抽屉。" />
          <el-segmented
            v-if="appStore.isMobile"
            v-model="mobileMode"
            size="small"
            :options="[
              { label: '卡片流', value: 'list' },
              { label: '画布', value: 'canvas' }
            ]"
          />
        </div>
      </div>

      <!-- 移动端专属卡片流模式 -->
      <div v-if="appStore.isMobile && mobileMode === 'list'" class="mobile-card-list">
        <div v-for="n in activeFlow?.nodes || []" :key="n.id" class="app-card mobile-node-card">
          <div class="m-card-head">
            <div class="m-card-title">
              <span class="p-dot" :style="{ background: getTypeColor(n.nodeType) }" />
              <strong>{{ n.name }}</strong>
              <el-tag size="small" type="info">{{ getTypeLabel(n.nodeType) }}</el-tag>
            </div>
            <el-button size="small" type="primary" plain @click="openNodeDrawer(n.id)">配置节点</el-button>
          </div>
          <div class="m-card-body">{{ n.aiword }}</div>
          <div class="m-card-ports">
            <el-tag v-if="n.nodeType === 301" size="small" type="success">
              下一步：{{ n.jumpType === 'hangup' ? '挂机' : n.jumpTargetFlowName || '下一主动流程' }}
            </el-tag>
            <template v-else>
              <el-tag
                v-for="b in (n.branches || []).filter(x => x.checked)"
                :key="b.id"
                size="small"
                :type="b.attr === '拒绝' ? 'danger' : b.attr === '否定' ? 'warning' : b.attr === '肯定' ? 'primary' : 'info'"
              >
                {{ b.title }}
              </el-tag>
            </template>
          </div>
        </div>
        <el-empty v-if="!activeFlow?.nodes.length" description="当前子流程暂无节点" />
      </div>

      <!-- 正式 Vue Flow 画布 -->
      <div v-else class="vf-wrap" @dragover.prevent @drop="onCanvasDrop">
        <VueFlow
          :id="flowInstanceId"
          :nodes="vfNodes"
          :edges="vfEdges"
          :default-viewport="{ x: 24, y: 20, zoom: 0.9 }"
          :min-zoom="0.45"
          :max-zoom="1.5"
          :delete-key-code="null"
          @node-click="onNodeClick"
          @node-drag-stop="onNodeDragStop"
          @pane-click="onPaneClick"
          @connect="onConnect"
          @viewport-change="onViewportChange"
        >
          <Background :gap="18" :size="1.1" pattern-color="var(--app-canvas-dot)" />

          <template #node-scriptNode="nodeProps">
            <ScriptNodeCard :data="nodeProps.data" @open-edit="openNodeDrawer" />
          </template>

          <template #edge-branchEdge="edgeProps">
            <AnimatedBranchEdge
              v-bind="edgeProps"
              @select-edge="onSelectEdge"
              @delete-edge="onDeleteEdgeById"
            />
          </template>
        </VueFlow>

        <!-- 底部悬浮工具条 -->
        <div class="flow-bottom-bar">
          <el-popover placement="top" :width="260" trigger="click">
            <template #reference>
              <el-button size="small" circle title="节点状态图例">?</el-button>
            </template>
            <div class="legend-grid">
              <div><span class="lg-b red">●</span> 待录音</div>
              <div><span class="lg-b blue">♪</span> 已设置录音</div>
              <div><span class="lg-b blue">⚡</span> 已设置打断</div>
              <div><span class="lg-b green">A</span> 设置客户等级</div>
            </div>
          </el-popover>

          <el-button size="small" circle aria-label="缩小画布" @click="zoomOut()">−</el-button>
          <span class="zoom-text tabular">{{ zoomPercent }}%</span>
          <el-button size="small" circle aria-label="放大画布" @click="zoomIn()">+</el-button>
          <el-button class="desktop-only" size="small" round @click="fitView({ padding: 0.16 })">居中</el-button>
          <el-button size="small" type="primary" round @click="saveLayout">保存布局</el-button>
        </div>
      </div>
    </div>

    <!-- 540px 节点配置抽屉 -->
    <NodeConfigDrawer
      :visible="editingNode !== null"
      :node="editingNode"
      :all-flow-nodes="activeFlow?.nodes || []"
      :main-flows="aiStore.flows[10]"
      @close="editingNodeId = null"
      @save="handleSaveNode"
      @delete="handleDeleteNode"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  MarkerType,
  VueFlow,
  useVueFlow,
  type Connection,
  type Edge,
  type Node,
  type NodeDragEvent,
  type NodeMouseEvent,
  type ViewportTransform
} from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Edit } from '@element-plus/icons-vue'
import { useAiCallStore } from '@/stores/aicall'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import ScriptNodeCard from './ScriptNodeCard.vue'
import AnimatedBranchEdge from './AnimatedBranchEdge.vue'
import NodeConfigDrawer from './NodeConfigDrawer.vue'
import type { FlowBranch, FlowNodeItem, FlowType, NodeTypeCode, ScriptFlow } from '@/types/domain'

const props = defineProps<{
  scriptId: number
  flowType: FlowType
}>()

const aiStore = useAiCallStore()
const appStore = useAppStore()

const flowInstanceId = computed(() => `aicall-flow-${props.flowType}`)
const { zoomIn, zoomOut, fitView, screenToFlowCoordinate, updateNodeInternals } = useVueFlow(flowInstanceId.value)

const flowList = computed(() => aiStore.flows[props.flowType])
const activeFlowId = ref<number | null>(flowList.value[0]?.id ?? null)
const selectedNodeId = ref<number | null>(null)
const selectedEdgeId = ref<string | null>(null)
const editingNodeId = ref<number | null>(null)
const renamingId = ref<number | null>(null)
const renameDraft = ref('')
const zoomPercent = ref(90)
const mobileMode = ref<'list' | 'canvas'>('list')

watch(
  () => props.flowType,
  () => {
    activeFlowId.value = flowList.value[0]?.id ?? null
    selectedNodeId.value = null
    selectedEdgeId.value = null
    editingNodeId.value = null
  }
)

const activeFlow = computed<ScriptFlow | null>(() => {
  if (!flowList.value.length) return null
  return flowList.value.find(f => f.id === activeFlowId.value) || flowList.value[0]
})

const editingNode = computed<FlowNodeItem | null>(() => {
  if (!editingNodeId.value || !activeFlow.value) return null
  return activeFlow.value.nodes.find(n => n.id === editingNodeId.value) || null
})

const paletteItems: { type: NodeTypeCode; label: string; color: string }[] = [
  { type: 101, label: '语音节点', color: 'var(--app-primary)' },
  { type: 102, label: '采集节点', color: '#8b5cf6' },
  { type: 103, label: '文字节点', color: '#0ea5e9' },
  { type: 104, label: 'IVR节点', color: 'var(--app-warning)' },
  { type: 301, label: '跳转节点', color: 'var(--app-success)' }
]

function getTypeColor(code: NodeTypeCode): string {
  return paletteItems.find(i => i.type === code)?.color || 'var(--app-primary)'
}
function getTypeLabel(code: NodeTypeCode): string {
  return paletteItems.find(i => i.type === code)?.label || '语音节点'
}

function getBranchColor(b: FlowBranch | { attr: string; sysName: string | null }): string {
  if (b.attr === '拒绝' || b.sysName === 'SYS_REFUSE') return '#dc2626'
  if (b.attr === '否定' || b.sysName === 'SYS_DENY') return '#d97706'
  if (b.attr === '肯定' || b.sysName === 'SYS_ACCEPT') return '#2563eb'
  return '#64748b'
}

/** The branches a new node starts with. The shared 肯定 / 否定 / 拒绝 words arrive from the system keyword library
 *  through inheritance, so "keys" stays empty until the owner adds words specific to this node. */
function defaultBranches(baseId: number): FlowBranch[] {
  const make = (n: number, title: string, sysName: FlowBranch['sysName'], attr: FlowBranch['attr'], score: number): FlowBranch => ({
    id: baseId + n,
    title,
    sysName,
    attr,
    checked: true,
    useSysKeys: sysName !== 'SYS_UNKNOW',
    keys: '',
    ask: '',
    score,
    targetNodeId: null
  })
  return [
    make(1, '拒绝', 'SYS_REFUSE', '拒绝', 0),
    make(2, '否定', 'SYS_DENY', '否定', 0),
    make(3, '肯定', 'SYS_ACCEPT', '肯定', 5),
    { ...make(4, '未识别', 'SYS_UNKNOW', '默认', 0), locked: true }
  ]
}

// 转换为 Vue Flow Nodes
const vfNodes = computed<Node[]>(() => {
  const flow = activeFlow.value
  if (!flow) return []
  return flow.nodes.map(n => ({
    id: String(n.id),
    type: 'scriptNode',
    position: { x: n.x, y: n.y },
    data: {
      node: n,
      selectedNodeId: selectedNodeId.value
    }
  }))
})

// 转换为 Vue Flow Edges（精准绑定 sourceHandle=出口按钮 id）
const vfEdges = computed<Edge[]>(() => {
  const flow = activeFlow.value
  if (!flow) return []
  const nodeIds = new Set(flow.nodes.map(n => n.id))
  const edges: Edge[] = []
  const hasSelection = selectedNodeId.value !== null || selectedEdgeId.value !== null

  flow.nodes.forEach(node => {
    if (node.nodeType === 301 || !node.branches) return

    if (node.allBranchSwitch) {
      const targetId = node.allTargetNodeId ?? null
      if (targetId && nodeIds.has(targetId)) {
        const eid = `e-${node.id}-all`
        const isEdgeSelected = selectedEdgeId.value === eid
        const isConnected = selectedNodeId.value === node.id || selectedNodeId.value === targetId
        edges.push({
          id: eid,
          type: 'branchEdge',
          source: String(node.id),
          sourceHandle: 'all',
          target: String(targetId),
          markerEnd: { type: MarkerType.ArrowClosed, color: '#2563eb', width: 16, height: 16 },
          data: {
            color: '#2563eb',
            fromNodeId: node.id,
            branchId: 'all',
            isEdgeSelected,
            isConnectedHighlight: isConnected,
            isDimmed: hasSelection
          }
        })
      }
      return
    }

    node.branches
      .filter(b => b.checked && b.targetNodeId && nodeIds.has(b.targetNodeId))
      .forEach(b => {
        const eid = `e-${node.id}-${b.id}`
        const color = getBranchColor(b)
        const isEdgeSelected = selectedEdgeId.value === eid
        const isConnected = selectedNodeId.value === node.id || selectedNodeId.value === b.targetNodeId
        edges.push({
          id: eid,
          type: 'branchEdge',
          source: String(node.id),
          sourceHandle: String(b.id),
          target: String(b.targetNodeId),
          markerEnd: { type: MarkerType.ArrowClosed, color, width: 16, height: 16 },
          data: {
            color,
            fromNodeId: node.id,
            branchId: String(b.id),
            isEdgeSelected,
            isConnectedHighlight: isConnected,
            isDimmed: hasSelection
          }
        })
      })
  })

  return edges
})

function selectSubflow(id: number) {
  activeFlowId.value = id
  selectedNodeId.value = null
  selectedEdgeId.value = null
  renamingId.value = null
}

function addSubflow() {
  const list = flowList.value
  const newId = Date.now() % 1000000
  const name = `${props.flowType === 10 ? '跟进子流程' : '多轮问答'} ${list.length + 1}`
  list.push({
    id: newId,
    name,
    nodes: [
      {
        id: newId + 1,
        name: '开场语音节点',
        tag: '新建节点',
        nodeType: 101,
        x: 300,
        y: 60,
        aiword: '您好，请补充该环节的播报话术内容。',
        extraWords: [],
        isRecord: 0,
        enabledLlm: false,
        allBranchSwitch: false,
        unknowPriority: 'node',
        repeatEnable: false,
        repeatCount: 0,
        isBreak: true,
        breakMode: 3,
        breakPercent: 20,
        setGrade: false,
        grade: 'C类(很少)',
        speedEnable: false,
        responseSpeed: 1004,
        sendSms: false,
        smsTemplateId: 101,
        branches: defaultBranches(0)
      }
    ]
  })
  activeFlowId.value = newId
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(`已新增子流程「${name}」`)
}

function startRename(f: ScriptFlow) {
  renamingId.value = f.id
  renameDraft.value = f.name
}

function commitRename(id: number) {
  const target = flowList.value.find(f => f.id === id)
  if (target && renameDraft.value.trim()) {
    target.name = renameDraft.value.trim()
    if (props.flowType === 10) {
      ;[...aiStore.flows[10], ...aiStore.flows[20]].forEach(fl =>
        fl.nodes.forEach(n => {
          if (n.nodeType === 301 && n.jumpType === 'specified' && n.jumpTargetFlowId === id) {
            n.jumpTargetFlowName = target.name
          }
        })
      )
    }
    aiStore.markScriptNeedsReload(props.scriptId)
    ElMessage.success(`流程已重命名为「${target.name}」`)
  }
  renamingId.value = null
}

async function deleteSubflow(id: number) {
  const list = flowList.value
  if (props.flowType === 10 && list.length <= 1) {
    ElMessage.warning('主流程至少保留 1 个子流程')
    return
  }
  const idx = list.findIndex(f => f.id === id)
  if (idx === -1) return
  const target = list[idx]
  try {
    await ElMessageBox.confirm(
      `确认删除流程「${target.name}」（共 ${target.nodes.length} 个节点）？删除后将自动保存且不可撤销。`,
      '删除流程确认',
      {
        type: 'warning',
        confirmButtonText: '确认删除',
        cancelButtonText: '取消'
      }
    )
  } catch {
    return
  }
  const latestIdx = list.findIndex(f => f.id === id)
  if (latestIdx === -1) return
  const [removed] = list.splice(latestIdx, 1)
  if (props.flowType === 10) {
    ;[...aiStore.flows[10], ...aiStore.flows[20]].forEach(fl =>
      fl.nodes.forEach(n => {
        if (n.nodeType === 301 && n.jumpType === 'specified' && n.jumpTargetFlowId === id) {
          n.jumpTargetFlowId = null
          n.jumpTargetFlowName = '未指定流程'
        }
      })
    )
  }
  if (activeFlowId.value === id) {
    activeFlowId.value = list[0]?.id ?? null
    selectedNodeId.value = null
    selectedEdgeId.value = null
  }
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(`已删除流程「${removed.name}」`)
}

function addNode(type: NodeTypeCode, pos?: { x: number; y: number }) {
  const flow = activeFlow.value
  if (!flow) return
  const id = Date.now() % 10000000
  const offset = (flow.nodes.length % 5) * 44
  const x = pos ? Math.round(pos.x) : 160 + offset
  const y = pos ? Math.round(pos.y) : 110 + offset

  const newNode: FlowNodeItem =
    type === 301
      ? {
          id,
          name: '新建跳转节点',
          tag: '',
          nodeType: 301,
          x,
          y,
          aiword: '好的，正在为您流转至下一环节。',
          isRecord: 0,
          enabledLlm: false,
          jumpType: 'next',
          jumpTargetFlowId: null,
          jumpTargetFlowName: '下一主动流程',
          isBreak: false,
          jumpBreakMode: 'default',
          setGrade: false,
          grade: 'C类(很少)',
          sendSms: false,
          smsTemplateId: 101
        }
      : {
          id,
          name: `新建${getTypeLabel(type)}`,
          tag: '',
          nodeType: type,
          x,
          y,
          aiword: `请输入该${getTypeLabel(type)}的语音或交互内容。`,
          extraWords: [],
          isRecord: 0,
          enabledLlm: false,
          allBranchSwitch: false,
          unknowPriority: 'node',
          repeatEnable: false,
          repeatCount: 0,
          isBreak: true,
          breakMode: 3,
          breakPercent: 20,
          setGrade: false,
          grade: 'C类(很少)',
          speedEnable: false,
          responseSpeed: 1004,
          sendSms: false,
          smsTemplateId: 101,
          branches: defaultBranches(id)
        }

  flow.nodes.push(newNode)
  selectedNodeId.value = id
  selectedEdgeId.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(`已添加「${newNode.name}」，双击可配置详情`)
}

function onPaletteDragStart(e: DragEvent, type: NodeTypeCode) {
  e.dataTransfer?.setData('application/aicall-nodetype', String(type))
}

function onCanvasDrop(e: DragEvent) {
  const raw = e.dataTransfer?.getData('application/aicall-nodetype')
  if (!raw) return
  const pos = screenToFlowCoordinate({ x: e.clientX, y: e.clientY })
  addNode(Number(raw) as NodeTypeCode, pos)
}

function onNodeClick(ev: NodeMouseEvent) {
  selectedNodeId.value = Number(ev.node.id)
  selectedEdgeId.value = null
}

function onNodeDragStop(ev: NodeDragEvent) {
  const flow = activeFlow.value
  if (!flow) return
  const n = flow.nodes.find(x => x.id === Number(ev.node.id))
  if (n) {
    n.x = Math.round(ev.node.position.x)
    n.y = Math.round(ev.node.position.y)
    aiStore.markScriptNeedsReload(props.scriptId)
  }
}

function onPaneClick() {
  selectedNodeId.value = null
  selectedEdgeId.value = null
}

function onSelectEdge(edgeId: string) {
  selectedNodeId.value = null
  selectedEdgeId.value = edgeId
}

function onDeleteEdgeById(edgeId: string) {
  const flow = activeFlow.value
  if (!flow) return
  const parts = edgeId.split('-') // e-{nodeId}-{branchId}
  if (parts.length < 3) return
  const fromNodeId = Number(parts[1])
  const branchKey = parts[2]
  const node = flow.nodes.find(n => n.id === fromNodeId)
  if (!node?.branches) return

  let branchName = ''
  if (branchKey === 'all') {
    node.allTargetNodeId = null
    branchName = '全部'
  } else {
    const b = node.branches.find(x => String(x.id) === branchKey)
    if (!b) return
    b.targetNodeId = null
    branchName = b.title
  }
  selectedEdgeId.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(`已删除「${node.name} · ${branchName}」连线`)
}

function onConnect(conn: Connection) {
  const flow = activeFlow.value
  if (!flow || !conn.source || !conn.target || conn.source === conn.target) return
  const srcNode = flow.nodes.find(n => n.id === Number(conn.source))
  const tgtNode = flow.nodes.find(n => n.id === Number(conn.target))
  if (!srcNode?.branches || !tgtNode) return

  if (conn.sourceHandle === 'all') {
    srcNode.allTargetNodeId = tgtNode.id
  } else {
    const br = srcNode.branches.find(b => String(b.id) === String(conn.sourceHandle))
    if (!br) return
    br.targetNodeId = tgtNode.id
  }
  selectedEdgeId.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success(`已连接至「${tgtNode.name}」`)
}

function onViewportChange(vp: ViewportTransform) {
  zoomPercent.value = Math.round(vp.zoom * 100)
}

function openNodeDrawer(nodeId: number) {
  selectedNodeId.value = nodeId
  selectedEdgeId.value = null
  editingNodeId.value = nodeId
}

function handleSaveNode(updated: FlowNodeItem) {
  const flow = activeFlow.value
  if (!flow) return
  const idx = flow.nodes.findIndex(n => n.id === updated.id)
  if (idx !== -1) {
    flow.nodes[idx] = updated
  }
  editingNodeId.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  nextTick(() => updateNodeInternals([String(updated.id)]))
  ElMessage.success('节点配置已更新，请点击顶部“重载生效”同步至引擎')
}

function handleDeleteNode(nodeId: number) {
  const flow = activeFlow.value
  if (!flow) return
  if (flow.nodes.length <= 1) {
    ElMessage.warning('子流程至少保留 1 个节点')
    return
  }
  flow.nodes = flow.nodes.filter(n => n.id !== nodeId)
  flow.nodes.forEach(n => {
    if (n.allTargetNodeId === nodeId) n.allTargetNodeId = null
    n.branches?.forEach(b => {
      if (b.targetNodeId === nodeId) b.targetNodeId = null
    })
  })
  editingNodeId.value = null
  selectedNodeId.value = null
  selectedEdgeId.value = null
  aiStore.markScriptNeedsReload(props.scriptId)
  ElMessage.success('节点已删除')
}

async function saveLayout() {
  try {
    await aiStore.persistWorkspace(props.scriptId)
    ElMessage.success('当前子流程节点坐标与拓扑布局已持久化保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存布局失败')
  }
}

function handleKeyDown(e: KeyboardEvent) {
  if (e.key !== 'Delete' && e.key !== 'Backspace') return
  if (editingNodeId.value !== null) return
  const activeEl = document.activeElement as HTMLElement | null
  const tag = (activeEl?.tagName || '').toLowerCase()
  if (tag === 'input' || tag === 'textarea' || tag === 'select' || activeEl?.isContentEditable) return
  if (selectedEdgeId.value) {
    e.preventDefault()
    onDeleteEdgeById(selectedEdgeId.value)
  }
}

onMounted(() => window.addEventListener('keydown', handleKeyDown))
onUnmounted(() => window.removeEventListener('keydown', handleKeyDown))
</script>

<style scoped>
.flow-editor-root {
  flex: 1;
  min-height: 580px;
  display: grid;
  grid-template-columns: 214px minmax(0, 1fr);
  overflow: hidden;
  position: relative;
}
.subflow-sidebar {
  background: var(--app-surface);
  border-right: 1px solid var(--app-border);
  padding: 12px 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  overflow-y: auto;
}
.add-sub-btn {
  width: 100%;
  flex-shrink: 0;
}
.subflow-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 7px 8px 7px 10px;
  border-radius: 7px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  cursor: pointer;
  font-size: 13px;
  transition: all 0.15s;
}
.subflow-item:hover {
  border-color: var(--app-primary-border);
}
.subflow-item.active {
  background: var(--app-primary-soft);
  border-color: var(--app-primary);
  color: var(--app-primary);
  font-weight: 600;
}
.subflow-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.subflow-ops {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}
.subflow-count {
  font-size: 11px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--app-surface-hover);
  color: var(--app-text-muted);
}
.sub-icon-btn {
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 5px;
  background: transparent;
  color: var(--app-text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.sub-icon-btn:hover {
  background: var(--app-surface-hover);
  color: var(--app-text);
}
.sub-icon-btn.danger:hover {
  background: var(--app-danger-soft);
  color: var(--app-danger);
}
.subflow-empty {
  font-size: 12px;
  color: var(--app-text-muted);
  padding: 12px 6px;
}
.canvas-stage {
  position: relative;
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
  background: var(--app-canvas-bg);
}
.palette-bar {
  background: var(--app-surface);
  border-bottom: 1px solid var(--app-border);
  padding: 8px 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  z-index: 10;
}
.palette-chips {
  flex: 1;
  min-width: 0;
  overflow-x: auto;
  display: flex;
  align-items: center;
  gap: 8px;
  white-space: nowrap;
}
.palette-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: 6px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  color: var(--app-text);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.15s;
}
.palette-chip:hover {
  border-color: var(--app-primary);
  color: var(--app-primary);
  background: var(--app-primary-soft);
}
.p-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.palette-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.vf-wrap {
  flex: 1;
  position: relative;
  min-height: 520px;
}
.flow-bottom-bar {
  position: absolute;
  bottom: 14px;
  left: 50%;
  transform: translateX(-50%);
  background: var(--app-surface);
  border: 1px solid var(--app-border);
  border-radius: 999px;
  box-shadow: var(--app-shadow-md);
  padding: 5px 10px;
  display: flex;
  align-items: center;
  gap: 6px;
  z-index: 15;
}
.zoom-text {
  font-size: 12px;
  min-width: 42px;
  text-align: center;
  font-weight: 600;
}
.legend-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  font-size: 12px;
}
.lg-b {
  display: inline-flex;
  width: 18px;
  height: 18px;
  border-radius: 4px;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
  margin-right: 4px;
}
.lg-b.red { background: var(--app-danger-soft); color: var(--app-danger); }
.lg-b.blue { background: var(--app-primary-soft); color: var(--app-primary); }
.lg-b.green { background: var(--app-success-soft); color: var(--app-success); }

.mobile-card-list {
  flex: 1;
  overflow-y: auto;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.mobile-node-card {
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.m-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.m-card-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
}
.m-card-body {
  font-size: 13px;
  color: var(--app-text-secondary);
}
.m-card-ports {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  padding-top: 8px;
  border-top: 1px solid var(--app-border);
}

@media (max-width: 960px) {
  .flow-editor-root {
    grid-template-columns: 1fr;
  }
  .subflow-sidebar {
    flex-direction: row;
    overflow-x: auto;
    border-right: none;
    border-bottom: 1px solid var(--app-border);
    padding: 8px 10px;
  }
  .add-sub-btn,
  .subflow-item {
    width: auto;
    flex-shrink: 0;
  }
}
</style>
