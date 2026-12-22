import { ref } from 'vue'
import { botApi } from '@/api/bot'
import type { SystemKeywordLibrary } from '@/types/domain'

const FRESH_FOR_MS = 20_000

const library = ref<SystemKeywordLibrary | null>(null)
const loading = ref(false)
const failed = ref(false)
const fetchedAt = ref(0)
let pending: Promise<SystemKeywordLibrary | null> | null = null

/** The shared 肯定 / 否定 / 拒绝 words, fetched once and shared by every node drawer and branch dialog. */
export function useSystemKeywords() {
  async function load(force = false): Promise<SystemKeywordLibrary | null> {
    if (!force && library.value && Date.now() - fetchedAt.value < FRESH_FOR_MS) return library.value
    if (pending) return pending
    pending = (async () => {
      loading.value = true
      failed.value = false
      try {
        library.value = await botApi.getSystemKeywords()
        fetchedAt.value = Date.now()
      } catch {
        failed.value = true
      } finally {
        loading.value = false
        pending = null
      }
      return library.value
    })()
    return pending
  }

  /** Called after the admin page saves, so the next drawer shows the words that are live now. */
  function forget() {
    library.value = null
    fetchedAt.value = 0
  }

  return { library, loading, failed, load, forget }
}
