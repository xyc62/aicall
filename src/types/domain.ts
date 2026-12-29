export type TopModuleKey = 'workbench' | 'crm' | 'admin'

export interface UserLineBrief {
  id: number
  name: string
  enabled: boolean
  mediaTransport: string
}

export type UserRole = 'SUPER_ADMIN' | 'TENANT_ADMIN' | 'ADMIN' | 'EMPLOYEE'

export interface AuthUserProfile {
  id: number
  tenantId: number
  tenantName?: string
  username: string
  displayName: string
  role: UserRole | string
  isAdmin: boolean
  isSuperAdmin?: boolean
  isTenantAdmin?: boolean
  seatNumber: string
  modules: TopModuleKey[]
  /** 已分配的菜单路径；null/undefined 表示未限制（沿用角色默认菜单） */
  allowedMenus?: string[] | null
  lines: UserLineBrief[]
  token?: string
}

export interface AdminTenantItem {
  id: number
  code: string
  name: string
  contactName: string
  contactPhone: string
  status: 'active' | 'suspended' | string
  active: boolean
  expired: boolean
  maxUsers: number
  maxConcurrency: number
  expireAt: string | null
  remark: string
  userCount: number
  activeUserCount: number
  lineCount: number
  createdAt: string | null
  updatedAt: string | null
}

export interface AdminUserItem {
  id: number
  tenantId: number
  tenantName?: string
  username: string
  displayName: string
  role: UserRole
  enabled: boolean
  seatNumber: string
  mobile: string
  pushEnabled: boolean
  pushLevels: string[]
  /** 已分配的菜单路径；null 表示未限制（沿用角色默认菜单） */
  allowedMenus?: string[] | null
  lines: { id: number; name: string }[]
  lastLoginAt: string | null
  createdAt: string | null
}

export interface AdminLineItem {
  id: number
  tenantId: number
  tenantName?: string
  name: string
  enabled: boolean
  mediaTransport: 'rtp' | 'hybrid' | 'ws'
  dialMode: 'sim' | 'chitu_ws' | 'sip_rtp'
  sipServer: string
  sipPort: number
  username: string
  password: string
  passwordConfigured: boolean
  ownerUserId: number | null
  ownerName: string
  scriptId: number | null
  voiceCode: string
  concurrencyLimit: number
  wsExt: string
  ctiSeatNumber: string
  ctiDialPath: string
  updatedAt: string | null
  sipStatus?: string
  registered?: boolean
  sipError?: string
  localAddr?: string
  /** SIP 服务器观测到的本机公网地址（NAT 排查用） */
  publicAddr?: string
  registeredAt?: string
}

export interface ConfigSectionView {
  section: string
  values: Record<string, unknown>
  configuredSecrets: string[]
  updatedBy: string
  updatedAt: string | null
  runtimeSync?: { synced?: boolean; reason?: string }
}

export interface VoiceProfileItem {
  id: number
  username: string
  displayName: string
  versionNo: number
  status: 'pending' | 'approved' | 'rejected'
  source: string
  providerEngine: string
  providerVoiceId: string
  providerStatus: string
  speechSeconds: number
  refAudioPath: string
  pregenTotal: number
  pregenDone: number
  pregenRunning: number
  note: string
  updatedAt: string | null
}

export interface AuditLogItem {
  id: number
  operator: string
  action: string
  targetType: string
  targetId: string
  detail: string
  createdAt: string
}

export interface MonitorOverview {
  controlPlane: { status: string; javaVersion: string }
  voiceRuntime: {
    online: boolean
    detail?: string
    pythonVersion?: string
    uptimeSec?: number
    bootstrapped?: boolean
    lastSyncAt?: string
    configSections?: number
    loadedLines?: number
    enabledLines?: number
    registeredLines?: number
    compiledScripts?: number
    activeCalls?: number
    activeMediaStreams?: number
    recordingsCount?: number
    asrProvider?: string
    ttsProvider?: string
    bgeEnabled?: boolean
    llmConfigured?: boolean
    bgeStatus?: { enabled: boolean; url: string; circuitOpen: boolean; consecutiveFails: number; cachedVectors: number }
    lines?: { id: number; name: string; enabled: boolean; mediaTransport: string; status: string }[]
  }
  counts: {
    totalUsers: number
    activeUsers: number
    totalLines: number
    enabledLines: number
    pendingVoices: number
  }
  recentAudits: AuditLogItem[]
}

export interface ShieldCategoryApi {
  id: number
  code: string
  name: string
  summary: string
  enabled: boolean
  joinGlobalPool: boolean
  matchValidDays: number
  words: string[]
  updatedAt: string | null
}

export interface ShieldConfigApi {
  sysCategories: ShieldCategoryApi[]
  customWords: string[]
  autoBlacklistEnabled: boolean
}

export interface BlacklistEntryItem {
  id: number
  phone: string
  source: string
  isGlobal: boolean
  reason: string
  expireAt: string | null
  createdAt: string | null
}

export type ScriptCategory = 'pro' | 'normal' | 'llm'

export type WorkbenchTabKey =
  | 'flow'
  | 'kb'
  | 'multi'
  | 'aftercall'
  | 'audio'
  | 'sync'
  | 'settings'
  | 'llm'
  | 'train'

export type FlowType = 10 | 20 // 10=主流程, 20=多轮会话

export type NodeTypeCode = 101 | 102 | 103 | 104 | 301

export type BranchAttr = '肯定' | '否定' | '拒绝' | '默认'

export type JumpType = 'hangup' | 'next' | 'specified' | 'transfer'

export interface BotGroup {
  id: number
  name: string
}

export interface ScriptItem {
  id: number
  name: string
  category: ScriptCategory
  categoryLabel: string
  status: 'online' | 'draft'
  enabled: boolean
  groupId: number
  industry: string
  subIndustry: string
  account: string
  size: string
  updatedAt: string
  desc: string
  needsReload: boolean
}

export interface FlowBranch {
  id: number
  title: string
  sysName: 'SYS_ACCEPT' | 'SYS_DENY' | 'SYS_REFUSE' | 'SYS_UNKNOW' | 'SYS_ALL' | null
  attr: BranchAttr
  checked: boolean
  locked?: boolean
  custom?: boolean
  /** Only read on 肯定 / 否定 / 拒绝 branches; absent means the branch also answers to the system keywords */
  useSysKeys?: boolean
  keys: string
  ask: string
  score: number
  targetNodeId: number | null
}

export type KeywordCategory = 'accept' | 'deny' | 'refuse'

export interface SystemKeywordLibrary {
  enabled: boolean
  accept: string[]
  deny: string[]
  refuse: string[]
}

export interface SystemKeywordNote {
  type: 'duplicate' | 'contained'
  category: KeywordCategory
  categoryLabel: string
  word: string
  other: KeywordCategory
  otherLabel: string
  otherWord: string
  winner: KeywordCategory
  winnerLabel: string
  message: string
}

export interface SystemKeywordImpact {
  scriptCount: number
  inheritingBranches: number
  detachedBranches: number
}

export interface SystemKeywordView extends SystemKeywordLibrary {
  updatedBy: string
  updatedAt: string | null
  notes: SystemKeywordNote[]
  impact: SystemKeywordImpact
  defaults: Record<KeywordCategory, string[]>
  runtimeSync?: Record<string, unknown>
}

export interface FlowNodeItem {
  id: number
  name: string
  tag: string
  nodeType: NodeTypeCode
  x: number
  y: number
  aiword: string
  extraWords?: string[]
  isRecord: 0 | 1
  enabledLlm: boolean
  // 普通节点属性
  allBranchSwitch?: boolean
  allTargetNodeId?: number | null
  unknowPriority?: 'node' | 'kb'
  repeatEnable?: boolean
  repeatCount?: number
  breakMode?: number
  breakPercent?: number
  speedEnable?: boolean
  responseSpeed?: number
  branches?: FlowBranch[]
  // 跳转节点属性
  jumpType?: JumpType
  jumpTargetFlowId?: number | null
  jumpTargetFlowName?: string
  jumpBreakMode?: 'default' | 'after_ai'
  // 通用策略
  isBreak: boolean
  setGrade: boolean
  grade: string
  sendSms: boolean
  smsTemplateId: number
}

export interface ScriptFlow {
  id: number
  name: string
  nodes: FlowNodeItem[]
}

export interface KnowledgeVoice {
  text: string
  desc: string
  recorded: boolean
}

export interface KnowledgeGroup {
  id: number
  name: string
  count: number
}

export interface KnowledgeItem {
  id: number
  groupId: number
  groupName?: string
  title: string
  type: '业务问题' | '一般问题'
  tag: string
  highPriority: boolean
  isRecord: 0 | 1
  multiTurn: boolean
  keys: string
  ask: string
  answerType: 'single' | 'multi'
  multiFlowId?: number
  jumpType: 'wait' | 'next' | 'specified' | 'transfer' | 'hangup'
  jumpTarget?: string
  transferExt?: string
  transferGroup?: string
  ignoreSilence: boolean
  followMain: boolean
  setGrade: boolean
  grade: string
  sendSms: boolean
  joinBlack: boolean
  continuousPlayNum: number
  voices: KnowledgeVoice[]
  updatedAt: string
}

export interface RuleCondition {
  field: string
  op: string
  value: string
}

export interface AfterCallRule {
  id: number
  grade: string
  hits: number
  conditions: RuleCondition[]
}

export interface VoiceOption {
  id: string
  name: string
  style: string
  lang: string
  tag: string
}

export interface ScriptSettings {
  callTimeout: number
  silenceInterval: number
  maxCallMin: number
  transferTimeout: number
  cacheAccel: 'on' | 'off'
  assistantHangup: boolean
  enhancedDetect: boolean
  hangupTime: number
  backVoice: string
  backVolume: number
  denoiseLevel: number
  neuralDenoise: boolean
  globalSpeed: number
  keywordMode: 'zh' | 'en'
  asrStartSentence: number
  tvHangup: 'on' | 'off'
  hotwords: string[]
  waitUserFirst: boolean
  acceptInterrupt: 'allow' | 'deny'
  defaultGrade: string
  audioMode: 'record' | 'tts' | 'hybrid'
  selectedVoice: string
  voiceSpeed: number
  voiceVolume: number
  llmEnabled: boolean
  llmProvider: string
  llmMap: string
  llmPrompt: string
  analysisEnabled: boolean
  analysisMinDuration: number
  analysisMinRounds: number
  analysisPrompt: string
  analysisOutput: string
  hangupKeywords: string
}

export interface SemanticLabel {
  id: number
  name: string
  keys: string
  hits: number
  updatedAt: string
}

export interface LiveChatMessage {
  type?: 'divider'
  role?: 'customer' | 'ai' | 'agent'
  text: string
  time?: string
  node?: string
  hasAudio?: boolean
  isLlm?: boolean
  llmMeta?: string
  tag?: string
  loseFlag?: boolean
}

export interface LiveCallSession {
  uuid: string
  phone: string
  username: string
  companyName: string
  taskName: string
  scriptName: string
  intention: 0 | 2 | 9 // 0=拨号中, 2=已接通, 9=已挂机
  talkCount: number
  durationSec: number
  monitoring: boolean
  handover: boolean
  markedValid: boolean
  remark: string
  chatList: LiveChatMessage[]
  nextScriptedTurn: LiveChatMessage[]
}

export interface ShieldCategory {
  id: string
  name: string
  summary: string
  enabled: boolean
  expanded: boolean
  joinGlobalPool: boolean
  matchValidDays: number
  words: string[]
}

export interface VoiceprintSegment {
  sortNo: number
  durationLabel: string
  text: string
}

export interface VoiceprintItem {
  id: string
  createTime: string
  markUsername: string
  markRealName: string
  accountId: string
  phone: string
  callUuid: string
  segmentCount: number
  hitCount: number
  lastHitTime: string
  canDelete: boolean
  segments: VoiceprintSegment[]
}

export interface CallTaskItem {
  id: string
  name: string
  script: string
  status: 'running' | 'paused'
  concurrency: number
  total: number
  done: number
  connected: number
  intentAB: number
  line: string
}

export interface CallRecordItem {
  id: string
  phone: string
  customer: string
  script: string
  duration: string
  rounds: number
  grade: string
  tags: string[]
  status: string
  time: string
  transcript: { role: 'bot' | 'user'; text: string }[]
}

export interface CustomerItem {
  id: string
  name: string
  phone: string
  grade: string
  owner: string
  source: string
  nextFollow: string
  tags: string[]
  status: string
}

export interface SeaCustomerItem {
  id: string
  name: string
  phone: string
  grade: string
  source: string
  reason: string
  callTime: string
}

export interface TrainBatchRecord {
  id: string
  time: string
  type: string
  status: string
  rounds: number
  concurrency: number
  sessions: number
  totalRounds: number
}

export type IntegrationSectionKey = 'push' | 'wecom' | 'webhook' | 'more'

export interface WecomMemberItem {
  userId: string
  name: string
  department: string
}

export interface IntegrationSectionResponse {
  section: IntegrationSectionKey
  values: Record<string, unknown>
  configuredSecrets: string[]
  updatedAt: string | null
}

export interface IntegrationAllResponse {
  push: IntegrationSectionResponse
  wecom: IntegrationSectionResponse
  webhook: IntegrationSectionResponse
  more: IntegrationSectionResponse
  validPhoneToken: string
}

export interface AssignableUserItem {
  id: number
  username: string
  displayName: string
  role: string
  seatNumber: string
}

export interface PushDeliveryLogItem {
  id: number
  channel: string
  eventAction: string
  targetUrl: string
  httpStatus: number
  success: number
  latencyMs: number
  requestPreview: string
  responsePreview: string
  createdAt: string
}
