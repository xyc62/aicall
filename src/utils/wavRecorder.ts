/**
 * Lightweight browser microphone -> 16kHz mono 16-bit PCM WAV recorder (zero external dependencies).
 */
export interface RecordedWavResult {
  blob: Blob
  base64: string
  durationMs: number
  objectUrl: string
}

export class BrowserWavRecorder {
  private stream: MediaStream | null = null
  private ctx: AudioContext | null = null
  private source: MediaStreamAudioSourceNode | null = null
  private processor: ScriptProcessorNode | null = null
  private chunks: Float32Array[] = []
  private inputSampleRate = 16000
  private startedAt = 0

  async start(): Promise<void> {
    if (!navigator.mediaDevices?.getUserMedia) {
      throw new Error('当前浏览器不支持麦克风录制，请改用「上传本地音频」')
    }
    this.chunks = []
    this.stream = await navigator.mediaDevices.getUserMedia({ audio: true })
    try {
      const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext
      this.ctx = new AudioCtx()
      if (this.ctx.state === 'suspended') {
        await this.ctx.resume()
      }
      this.inputSampleRate = this.ctx.sampleRate || 44100
      this.source = this.ctx.createMediaStreamSource(this.stream)
      this.processor = this.ctx.createScriptProcessor(4096, 1, 1)
      this.processor.onaudioprocess = (ev) => {
        const ch = ev.inputBuffer.getChannelData(0)
        this.chunks.push(new Float32Array(ch))
      }
      this.source.connect(this.processor)
      this.processor.connect(this.ctx.destination)
      this.startedAt = Date.now()
    } catch (err) {
      this.cleanupNodes()
      throw err
    }
  }

  async stop(): Promise<RecordedWavResult> {
    const durationMs = Math.max(200, Date.now() - this.startedAt)
    const sampleRateIn = this.inputSampleRate
    this.cleanupNodes()
    const merged = mergeFloat32(this.chunks)
    this.chunks = []
    const targetRate = Math.min(sampleRateIn, 16000)
    const resampled = downsampleBuffer(merged, sampleRateIn, targetRate)
    if (resampled.length < 160) {
      throw new Error('未采集到有效声音，请检查麦克风输入后重试')
    }
    const wavBuf = encodeWavPcm16(resampled, targetRate)
    const blob = new Blob([wavBuf], { type: 'audio/wav' })
    const base64 = arrayBufferToBase64(wavBuf)
    const objectUrl = URL.createObjectURL(blob)
    return { blob, base64, durationMs, objectUrl }
  }

  abort(): void {
    this.cleanupNodes()
    this.chunks = []
  }

  private cleanupNodes(): void {
    if (this.processor) {
      this.processor.onaudioprocess = null
    }
    try { this.processor?.disconnect() } catch { /* ignore */ }
    try { this.source?.disconnect() } catch { /* ignore */ }
    this.stream?.getTracks().forEach((t) => t.stop())
    try { void this.ctx?.close() } catch { /* ignore */ }
    this.processor = null
    this.source = null
    this.stream = null
    this.ctx = null
  }
}

export function fileToBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => {
      const res = String(reader.result || '')
      const idx = res.indexOf(',')
      resolve(idx >= 0 ? res.slice(idx + 1) : res)
    }
    reader.onerror = () => reject(new Error('读取音频文件失败'))
    reader.readAsDataURL(file)
  })
}

function mergeFloat32(list: Float32Array[]): Float32Array {
  const total = list.reduce((sum, a) => sum + a.length, 0)
  const out = new Float32Array(total)
  let off = 0
  for (const chunk of list) {
    out.set(chunk, off)
    off += chunk.length
  }
  return out
}

function downsampleBuffer(buffer: Float32Array, fromRate: number, toRate: number): Float32Array {
  if (fromRate <= toRate || buffer.length === 0) return buffer
  const ratio = fromRate / toRate
  const newLen = Math.max(1, Math.round(buffer.length / ratio))
  const result = new Float32Array(newLen)
  let offsetResult = 0
  let offsetBuffer = 0
  while (offsetResult < result.length) {
    const nextOffsetBuffer = Math.min(buffer.length, Math.round((offsetResult + 1) * ratio))
    let accum = 0
    let count = 0
    for (let i = offsetBuffer; i < nextOffsetBuffer; i++) {
      accum += buffer[i]
      count++
    }
    result[offsetResult] = count > 0 ? accum / count : 0
    offsetResult++
    offsetBuffer = nextOffsetBuffer
  }
  return result
}

function encodeWavPcm16(samples: Float32Array, sampleRate: number): ArrayBuffer {
  const dataLen = samples.length * 2
  const buf = new ArrayBuffer(44 + dataLen)
  const view = new DataView(buf)
  writeStr(view, 0, 'RIFF')
  view.setUint32(4, 36 + dataLen, true)
  writeStr(view, 8, 'WAVE')
  writeStr(view, 12, 'fmt ')
  view.setUint32(16, 16, true)
  view.setUint16(20, 1, true) // PCM
  view.setUint16(22, 1, true) // mono
  view.setUint32(24, sampleRate, true)
  view.setUint32(28, sampleRate * 2, true)
  view.setUint16(32, 2, true)
  view.setUint16(34, 16, true)
  writeStr(view, 36, 'data')
  view.setUint32(40, dataLen, true)
  let offset = 44
  for (let i = 0; i < samples.length; i++) {
    const s = Math.max(-1, Math.min(1, samples[i]))
    view.setInt16(offset, s < 0 ? s * 0x8000 : s * 0x7fff, true)
    offset += 2
  }
  return buf
}

function writeStr(view: DataView, offset: number, str: string): void {
  for (let i = 0; i < str.length; i++) {
    view.setUint8(offset + i, str.charCodeAt(i))
  }
}

function arrayBufferToBase64(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer)
  let binary = ''
  const step = 0x8000
  for (let i = 0; i < bytes.length; i += step) {
    binary += String.fromCharCode(...bytes.subarray(i, i + step))
  }
  return btoa(binary)
}
