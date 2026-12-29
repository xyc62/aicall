/**
 * Branch matching as the voice runtime performs it (voice-runtime/app/dialogue_engine.py), so that the match test
 * shown while a branch is edited answers the way the call will.
 */
import type { FlowBranch, KeywordCategory, SystemKeywordLibrary, SystemKeywordNote } from '@/types/domain'

/** Asked in this order, so a refusal is heard before the denial or the affirmation it contains. */
export const KEYWORD_CATEGORIES: ReadonlyArray<{ key: KeywordCategory; label: string }> = [
  { key: 'refuse', label: '拒绝' },
  { key: 'deny', label: '否定' },
  { key: 'accept', label: '肯定' }
]

export const KEYWORD_LIMITS = { minLength: 1, maxLength: 120, perCategory: 300 } as const

const SYS_CATEGORY: Record<string, KeywordCategory> = {
  SYS_REFUSE: 'refuse',
  SYS_DENY: 'deny',
  SYS_ACCEPT: 'accept'
}

const SYSTEM_BRANCH_RANK: Record<string, number> = { SYS_REFUSE: 0, SYS_DENY: 1, SYS_ACCEPT: 2 }

export function categoryOf(branch: Pick<FlowBranch, 'sysName' | 'custom'>): KeywordCategory | null {
  if (branch.custom) return null
  return SYS_CATEGORY[branch.sysName ?? ''] ?? null
}

/** Whether the branch answers to the shared words too; they are ignored while the library is switched off. */
export function inheritsSystemKeywords(
  branch: Pick<FlowBranch, 'sysName' | 'custom' | 'useSysKeys'>,
  library: Pick<SystemKeywordLibrary, 'enabled'> | null
): boolean {
  return library !== null && library.enabled && categoryOf(branch) !== null && branch.useSysKeys !== false
}

/** Split like the backend compiler does: a comma followed by a "{" further on belongs to a quantifier such as "可以{1,2}". */
export function splitKeywords(keys?: string | null): string[] {
  if (!keys) return []
  return keys
    .split(/[,，\n](?![^{]*})/)
    .map(s => s.trim())
    .filter(Boolean)
}

/** Words pasted or typed into the admin lists: commas, enumeration commas and line breaks all separate. */
export function splitWords(raw: string): string[] {
  return Array.from(new Set(raw.split(/[,，、\n]/).map(s => s.replace(/^[\s"'“”‘’]+|[\s"'“”‘’]+$/g, '')).filter(Boolean)))
}

/**
 * Whether the words around a match undo it. A keyword straight after "不" ("不可以" for "可以"), or after a
 * "别" that tells someone not to do something ("您别挂了"), is its own opposite. An A-not-A question ("有没有",
 * "是不是", "可不可以", "方便不方便", "有没兴趣") is no answer at all: its negative half is recognised from what
 * stands in front of it, its echoed first half from what follows.
 */
function negated(pos: number, matched: string, text: string): boolean {
  if (!matched || pos >= text.length) return false
  if ('没不'.includes(matched[0])) {
    if (matched.length < 2 || pos === 0) return false
    const stem = matched.slice(1)
    return text[pos - 1] === stem[0] || text.slice(0, pos).endsWith(stem) || (matched[0] === '没' && text[pos - 1] === '有')
  }
  if (pos > 0 && (text[pos - 1] === '不' || isImperativeBie(pos, text))) return true
  if (text.startsWith('不' + matched, pos + matched.length)) return true
  // "有没有兴趣": the word has already answered its own question across the "没"
  return pos > 1 && text[pos - 1] === '没' && text[pos - 2] === matched[0]
}

// What stands in front of a "别" that orders rather than forms another word: inside 特别 / 区别 / 识别 the
// character belongs to that word, and "特别有兴趣" is as affirmative as they come
const IMPERATIVE_BIE_BEFORE = ['你', '您', '我', '们', '请', '都', '先', '可', '万', '就', '是']

function isImperativeBie(pos: number, text: string): boolean {
  if (pos < 1 || text[pos - 1] !== '别') return false
  const before = text.slice(0, pos - 1)
  return before === '' || IMPERATIVE_BIE_BEFORE.some(suffix => before.endsWith(suffix))
}

// A single character is a whole answer, never part of a longer word: "好" is what "好。" and "嗯，好" say, while
// "你好", "银行" and "不好意思" only hold the character. So it is compared against each clause on its own
const CLAUSE_SPLIT_RE = /([，,。！？!?、;；:：\s]+)/
const LEADING_FILLER_RE = /^[嗯哦噢啊呃哎那]+/
const TRAILING_MODAL_RE = /[呀啊吧嘛咯啦哈哦呢]+$/
const REGEX_META = new Set([...'.^$*+?{}[]\\|()'])

/** Whether one clause of `text` says exactly `char`, allowing a filler in front and a softening word behind. A
 *  clause that ends in a question mark is a question ("好？", "对？") and never an answer. */
export function matchSingleChar(char: string, text: string): boolean {
  const parts = (text ?? '').split(CLAUSE_SPLIT_RE)
  for (let i = 0; i < parts.length; i += 2) {
    const clause = parts[i]
    if (!clause) continue
    const sep = i + 1 < parts.length ? parts[i + 1] : ''
    if (sep.includes('?') || sep.includes('？')) continue
    if (clause === char) return true
    if (clause.length <= 1) continue
    if (clause.replace(TRAILING_MODAL_RE, '') === char) return true
    const withoutLead = clause.replace(LEADING_FILLER_RE, '')
    if (withoutLead === char) return true
    if (withoutLead.replace(TRAILING_MODAL_RE, '') === char) return true
  }
  return false
}

function findUpheld(word: string, text: string): boolean {
  if (word.length === 1) return matchSingleChar(word, text)
  let pos = text.indexOf(word)
  while (pos >= 0) {
    if (!negated(pos, word, text)) return true
    pos = text.indexOf(word, pos + 1)
  }
  return false
}

/**
 * The pattern of `patterns` that covers the longest stretch of `text`, or null when none matches. This is the
 * runtime's `_best_match_span` for custom branches, which does not look at negation: a custom branch names a
 * topic, and any mention counts, whatever the sentence says about it. A pattern that matches nothing is no match.
 */
function longestMatch(patterns: string[], text: string): { pattern: string; span: number } | null {
  if (!text) return null
  let best: { pattern: string; span: number } | null = null
  for (const pat of patterns) {
    if (!pat) continue
    try {
      const re = new RegExp(pat, 'g')
      let m: RegExpExecArray | null
      while ((m = re.exec(text)) !== null) {
        const span = m[0].length
        if (span > (best?.span ?? 0)) best = { pattern: pat, span }
        if (m[0] === '') re.lastIndex++
      }
    } catch {
      if (pat.length > (best?.span ?? 0) && text.includes(pat)) best = { pattern: pat, span: pat.length }
    }
  }
  return best
}

/** For the yes/no branches: a match the sentence negates or turns into a question is skipped. */
function matchAnswerPatterns(patterns: string[], text: string): string | null {
  for (const pat of patterns) {
    if (!pat) continue
    if (pat.length === 1 && !REGEX_META.has(pat)) {
      if (matchSingleChar(pat, text)) return pat
      continue
    }
    try {
      const re = new RegExp(pat, 'g')
      let m: RegExpExecArray | null
      while ((m = re.exec(text)) !== null) {
        if (!negated(m.index, m[0], text)) return pat
        if (m[0] === '') re.lastIndex++
      }
    } catch {
      if (findUpheld(pat, text)) return pat
    }
  }
  return null
}

export interface BranchHit {
  branch: FlowBranch
  source: 'node' | 'system'
  word: string
}

/** The branch the runtime routes `text` to, or null when none answers to it. */
export function matchBranch(
  branches: FlowBranch[],
  text: string,
  library: SystemKeywordLibrary | null
): BranchHit | null {
  const rank = (b: FlowBranch) => (b.custom ? -1 : SYSTEM_BRANCH_RANK[b.sysName ?? ''] ?? 3)
  const ordered = branches
    .filter(b => b.checked && b.sysName !== 'SYS_UNKNOW')
    .sort((a, b) => rank(a) - rank(b) || a.id - b.id)
  // The custom branches come first, but the runtime only decides between them once it has read every one: the
  // branch whose pattern covers the most of the sentence wins, and the first in order wins a tie
  let bestCustom: BestCustomHit | null = null
  for (const branch of ordered) {
    const patterns = splitKeywords(branch.keys)
    if (branch.custom) {
      const longest = longestMatch(patterns, text)
      if (longest && (bestCustom === null || longest.span > bestCustom.span)) {
        bestCustom = { branch, source: 'node', word: longest.pattern, span: longest.span }
      }
      continue
    }
    // A matching custom branch outranks every system branch
    if (bestCustom) return toHit(bestCustom)
    const word = matchAnswerPatterns(patterns, text)
    if (word) return { branch, source: 'node', word }
    if (inheritsSystemKeywords(branch, library) && library) {
      const category = categoryOf(branch) as KeywordCategory
      const shared = library[category].find(w => findUpheld(w, text))
      if (shared) return { branch, source: 'system', word: shared }
    }
  }
  return bestCustom ? toHit(bestCustom) : null
}

interface BestCustomHit {
  branch: FlowBranch
  source: 'node'
  word: string
  span: number
}

function toHit(best: BestCustomHit): BranchHit {
  return { branch: best.branch, source: best.source, word: best.word }
}

/** Which list answers to `text` first; the lists are asked 拒绝, 否定, 肯定 whatever order they are displayed in. */
export function matchSystemKeywords(
  library: SystemKeywordLibrary,
  text: string
): { category: KeywordCategory; word: string } | null {
  if (!library.enabled) return null
  for (const { key } of KEYWORD_CATEGORIES) {
    const word = library[key].find(w => findUpheld(w, text))
    if (word) return { category: key, word }
  }
  return null
}

/** Where the three lists trip over each other; nothing here blocks a save, the runtime has a fixed order. */
export function reviewLibrary(library: SystemKeywordLibrary): SystemKeywordNote[] {
  const notes: SystemKeywordNote[] = []
  const label = (key: KeywordCategory) => KEYWORD_CATEGORIES.find(c => c.key === key)?.label ?? key
  const wins = (a: KeywordCategory, b: KeywordCategory): KeywordCategory =>
    KEYWORD_CATEGORIES.findIndex(c => c.key === a) <= KEYWORD_CATEGORIES.findIndex(c => c.key === b) ? a : b
  const note = (
    type: SystemKeywordNote['type'],
    category: KeywordCategory,
    word: string,
    other: KeywordCategory,
    otherWord: string
  ): SystemKeywordNote => {
    const winner = wins(category, other)
    return {
      type,
      category,
      categoryLabel: label(category),
      word,
      other,
      otherLabel: label(other),
      otherWord,
      winner,
      winnerLabel: label(winner),
      message:
        type === 'duplicate'
          ? `「${word}」同时属于${label(category)}与${label(other)}，按${label(winner)}命中`
          : `${label(category)}词「${word}」包含在${label(other)}词「${otherWord}」里，两句都出现时按${label(winner)}命中`
    }
  }
  const pairs: Array<[KeywordCategory, KeywordCategory]> = [
    ['accept', 'deny'],
    ['accept', 'refuse'],
    ['deny', 'refuse']
  ]
  for (const [first, second] of pairs) {
    for (const a of library[first]) {
      for (const b of library[second]) {
        if (a === b) notes.push(note('duplicate', first, a, second, b))
        // A single character only answers to a clause of its own, so it never competes inside a longer word
        else if (b.length > 1 && a.includes(b)) notes.push(note('contained', second, b, first, a))
        else if (a.length > 1 && b.includes(a)) notes.push(note('contained', first, a, second, b))
      }
    }
  }
  return notes
}

export function mergeKeywords(keys: string, extra: string[]): { keys: string; added: number } {
  const existing = splitKeywords(keys)
  const merged = Array.from(new Set([...existing, ...extra]))
  return { keys: merged.join(','), added: merged.length - existing.length }
}
