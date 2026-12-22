export type TagTone = 'success' | 'primary' | 'warning' | 'danger' | 'info'

export interface DecisionTraceLike {
  turnEpoch?: number
  fromNodeId?: number | null
  fromNodeName?: string
  toNodeId?: number | null
  toNodeName?: string
  mainResumeNodeId?: number | null
  matchedBy?: string
  matchedRule?: string
  dropped?: boolean
  dropReason?: string
  guardsTriggered?: string[]
  callEnded?: boolean
  endReason?: string
  [key: string]: unknown
}

export interface TraceMeta {
  label: string
  tone: TagTone
}

export const MATCHED_BY_META: Record<string, TraceMeta> = {
  ENTRY: { label: '开场进入', tone: 'info' },
  BRANCH_SYS: { label: '系统分支', tone: 'success' },
  BRANCH_CUSTOM: { label: '自定义分支', tone: 'primary' },
  ALL_BRANCH: { label: '全部流转', tone: 'primary' },
  KB_HIGH: { label: '高优知识库', tone: 'success' },
  KB: { label: '知识库', tone: 'success' },
  BGE_KB: { label: 'BGE 知识库', tone: 'primary' },
  BGE_BRANCH: { label: 'BGE 分支', tone: 'primary' },
  REPEAT: { label: '有界重播', tone: 'warning' },
  SYS_UNKNOW: { label: '未识别分支', tone: 'warning' },
  LLM_FALLBACK: { label: '受控大模型', tone: 'warning' },
  SHIELD: { label: '天盾拦截', tone: 'danger' },
  SAFE_STAY: { label: '原地兜底', tone: 'warning' },
  VOICEMAIL: { label: '留言台/秘书台', tone: 'danger' },
  STAY_FALLBACK: { label: '原地兜底', tone: 'warning' },
  VOICEMAIL_DETECTED: { label: '留言台/秘书台', tone: 'danger' },
  DROPPED: { label: '守卫拦截忽略', tone: 'warning' },
}

export const GUARD_LABELS: Record<string, string> = {
  GUARD_1_STALE_EPOCH: 'G1 乱序纪元拦截',
  GUARD_2_EMPTY_INPUT: 'G2 空输入忽略',
  GUARD_2_DEDUP_ID: 'G2 重复语句ID去重',
  GUARD_2_DEDUP_WINDOW: 'G2 短时重复去重',
  GUARD_3_SELF_ECHO: 'G3 自回声拦截',
  GUARD_3_EARLY_BARGE_IN: 'G3 早期打断拦截',
  GUARD_3_BREAK_FORBIDDEN: 'G3 当前节点禁止打断',
  GUARD_3_BREAK_PERCENT: 'G3 播报进度未达打断阈值',
  GUARD_3_BREAK_KB_ONLY: 'G3 仅知识库关键词可打断',
  GUARD_3_BREAK_KEYWORD_ONLY: 'G3 仅知识库或节点关键词可打断',
  GUARD_4_STAY_SAFE: 'G4 安全原地兜底',
  GUARD_4_ALLOWLIST_BLOCKED: 'G4 目标不在合法出边白名单',
  GUARD_4_MISSING_TARGET: 'G4 目标节点不存在',
  GUARD_5_MAIN_CURSOR_LOCKED: 'G5 主流程指针锁定',
  GUARD_5_KB_FOLLOW_MAIN: 'G5 知识库后拉回主流程',
  GUARD_5_MULTI_RETURN_OUTER: 'G5 返回外层多轮',
  GUARD_5_MULTI_RETURN_MAIN: 'G5 多轮结束返回主流程',
  GUARD_6_BOUNDED_REPEAT: 'G6 有界节点重播',
  GUARD_6_JUMP_HOP_CAP: 'G6 跳转链跳数达上限',
  GUARD_6_SHIELD_INTERCEPT: 'G6 天盾拦截词命中',
  VOICEMAIL_DETECTED: '留言台/秘书台应答识别',
  TIER_2_BGE_SEMANTIC: 'T2 BGE 语义召回',
  TIER_3_LLM_FALLBACK: 'T3 受控大模型兜底',
  FILLER_GATE: '纯语气词过滤',
  CALL_ENDED_LOCK: '通话结束锁定',
}

export const DROP_REASON_LABELS: Record<string, string> = {
  STALE_EPOCH: '轮次过期/乱序',
  DUPLICATE_UTTERANCE: '重复语音输入',
  SELF_ECHO_DROPPED: 'AI 播报自回声',
  EARLY_BARGE_IN: '开播保护期打断',
  FILLER_ONLY: '纯语气词不成轮',
  EMPTY_INPUT: '空识别文本',
  CALL_ALREADY_ENDED: '通话已结束',
  INTERRUPT_FORBIDDEN: '当前节点禁止打断',
  INTERRUPT_BEFORE_THRESHOLD: '播报进度未达打断阈值',
  INTERRUPT_KB_ONLY: '仅允许知识库关键词打断',
  INTERRUPT_KEYWORD_ONLY: '未命中知识库或节点关键词',
  ILLEGAL_TRANSITION: '目标不在合法出边白名单',
  TARGET_NOT_FOUND: '目标节点不存在',
}

export function hasDecisionTrace(trace: unknown): trace is DecisionTraceLike {
  return !!trace && typeof trace === 'object' && Object.keys(trace as Record<string, unknown>).length > 0
}

export function matchedByMeta(matchedBy?: string): TraceMeta {
  if (!matchedBy) return { label: '未知路由', tone: 'info' }
  return MATCHED_BY_META[matchedBy] || { label: matchedBy, tone: 'info' }
}

export function guardLabel(code: string): string {
  return GUARD_LABELS[code] || code
}

export function dropReasonLabel(code?: string): string {
  if (!code) return ''
  return DROP_REASON_LABELS[code] || code
}

export function getGuardList(trace?: DecisionTraceLike | null): string[] {
  if (!trace || !Array.isArray(trace.guardsTriggered)) return []
  return trace.guardsTriggered.map(String).filter(Boolean)
}

export function isAlertTrace(trace?: DecisionTraceLike | null): boolean {
  if (!trace) return false
  return Boolean(
    trace.dropped ||
    trace.dropReason ||
    trace.matchedBy === 'SHIELD' ||
    trace.matchedBy === 'SAFE_STAY' ||
    trace.matchedBy === 'VOICEMAIL' ||
    trace.matchedBy === 'STAY_FALLBACK' ||
    trace.matchedBy === 'VOICEMAIL_DETECTED' ||
    trace.matchedBy === 'DROPPED' ||
    getGuardList(trace).length > 0
  )
}

export function isKbOrFallbackTrace(trace?: DecisionTraceLike | null): boolean {
  if (!trace) return false
  return ['KB_HIGH', 'KB', 'BGE_KB', 'BGE_BRANCH', 'LLM_FALLBACK', 'REPEAT', 'SYS_UNKNOW'].includes(
    String(trace.matchedBy || '')
  )
}

export interface TraceTransitionItem {
  turnId: number
  epochNo: number
  fromNodeName: string
  toNodeName: string
  matchedBy: string
  matchedRule: string
  tone: TagTone
  label: string
  dropped: boolean
}

export interface TraceSummaryStats {
  tracedTurns: number
  guardCount: number
  droppedCount: number
  kbCount: number
  bgeCount: number
  llmCount: number
  shieldCount: number
  transitions: TraceTransitionItem[]
}

export function summarizeDecisionTraces(
  turns: Array<{ id: number; epochNo: number; decisionTrace?: unknown }>
): TraceSummaryStats {
  const stats: TraceSummaryStats = {
    tracedTurns: 0,
    guardCount: 0,
    droppedCount: 0,
    kbCount: 0,
    bgeCount: 0,
    llmCount: 0,
    shieldCount: 0,
    transitions: [],
  }
  for (const t of turns) {
    if (!hasDecisionTrace(t.decisionTrace)) continue
    const tr = t.decisionTrace
    stats.tracedTurns += 1
    if (tr.dropped || tr.dropReason) stats.droppedCount += 1
    const guards = getGuardList(tr)
    if (guards.length > 0) stats.guardCount += 1
    const mb = String(tr.matchedBy || '')
    if (mb === 'KB_HIGH' || mb === 'KB') stats.kbCount += 1
    else if (mb === 'BGE_KB' || mb === 'BGE_BRANCH') stats.bgeCount += 1
    else if (mb === 'LLM_FALLBACK') stats.llmCount += 1
    else if (mb === 'SHIELD') stats.shieldCount += 1

    const meta = matchedByMeta(mb)
    if (tr.toNodeName || tr.fromNodeName || tr.dropped) {
      stats.transitions.push({
        turnId: t.id,
        epochNo: t.epochNo,
        fromNodeName: String(tr.fromNodeName || ''),
        toNodeName: String(tr.toNodeName || ''),
        matchedBy: mb,
        matchedRule: String(tr.matchedRule || ''),
        tone: tr.dropped ? 'danger' : meta.tone,
        label: tr.dropped ? dropReasonLabel(tr.dropReason) || '已拦截' : meta.label,
        dropped: Boolean(tr.dropped),
      })
    }
  }
  return stats
}
