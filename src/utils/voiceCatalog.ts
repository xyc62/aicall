import { VOICE_MARKET } from '@/data/seed'
import type { AvailableCloneVoice } from '@/api/bot'
import type { VoiceOption } from '@/types/domain'

const ALL_MARKET_VOICES: VoiceOption[] = Object.values(VOICE_MARKET).flat()

const BY_ID: Record<string, VoiceOption> = Object.fromEntries(
  ALL_MARKET_VOICES.map(v => [v.id, v])
)

const STANDARD_TTS_CODE_BY_ID: Record<string, string> = {
  v1: 'longxiaochun',
  v2: 'longcheng',
  v3: 'longxiaoxia',
  v4: 'xiaoyun',
  v5: 'longshuo',
  v6: 'longjielidou',
  v7: 'longxiaobai',
  v8: 'loongstella',
  v9: 'longxiaochun',
  v10: 'longxiaochun'
}

const STANDARD_TTS_CODE_BY_NAME: Record<string, string> = {
  '晓悦 · 亲和女声': 'longxiaochun',
  '云澈 · 沉稳顾问': 'longcheng',
  '知夏 · 甜美客服': 'longxiaoxia',
  '思琪 · 标准播音': 'xiaoyun',
  '子墨 · 青年男声': 'longshuo',
  '嘉敏 · 粤语女声': 'longjielidou',
  '晓蓉 · 四川女声': 'longxiaobai',
  'Aria · English US': 'loongstella',
  '金牌顾问-林老师复刻音': 'longxiaochun',
  '华东招生多音色轮播组（3声线）': 'longxiaochun'
}

/**
 * Convert raw selectedVoice (e.g. legacy "v1", Chinese market name, or cloned voiceCode)
 * into a human-friendly Chinese label for UI badges.
 */
export function resolveVoiceDisplayName(
  rawValue?: string,
  cloneVoices: AvailableCloneVoice[] = []
): string {
  const raw = (rawValue || '').trim()
  if (!raw) return '晓悦 · 亲和女声'
  if (BY_ID[raw]) {
    return BY_ID[raw].name
  }
  const matchedClone = cloneVoices.find(
    c => c.voiceCode === raw || `clone:${c.username}:v${c.versionNo}` === raw
  )
  if (matchedClone) {
    const title = matchedClone.displayName || matchedClone.username
    return `${title} v${matchedClone.versionNo}（克隆）`
  }
  return raw
}

/**
 * Resolve any UI voice identifier ("v1", "晓悦 · 亲和女声", or real cloned voiceCode)
 * into a valid backend TTS voiceCode.
 */
export function resolveTtsVoiceCode(rawValue?: string): string {
  const raw = (rawValue || '').trim()
  if (!raw) return 'longxiaochun'
  if (STANDARD_TTS_CODE_BY_ID[raw]) return STANDARD_TTS_CODE_BY_ID[raw]
  if (STANDARD_TTS_CODE_BY_NAME[raw]) return STANDARD_TTS_CODE_BY_NAME[raw]
  return raw
}

/**
 * Check whether a standard market option matches the currently selected voice
 * (handles both legacy "v1" IDs and readable display names).
 */
export function isMarketVoiceSelected(selectedVoice: string | undefined, option: VoiceOption): boolean {
  const raw = (selectedVoice || '').trim()
  if (!raw) return option.id === 'v1'
  return raw === option.name || raw === option.id
}

/**
 * Find matching approved clone voice if selectedVoice points to one.
 */
export function findMatchingCloneVoice(
  selectedVoice: string | undefined,
  cloneVoices: AvailableCloneVoice[]
): AvailableCloneVoice | undefined {
  const raw = (selectedVoice || '').trim()
  if (!raw) return undefined
  return cloneVoices.find(
    c => c.voiceCode === raw || `clone:${c.username}:v${c.versionNo}` === raw
  )
}
