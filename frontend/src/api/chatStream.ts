import { validChatEvent } from './chatStreamContract'
import { ApiError } from './apiError'
import type { ChatStreamPayloads } from './generated/chat-stream'

export type BrowserEventName = Exclude<keyof ChatStreamPayloads, 'completion'>
export type BrowserEventArgs = {
  [K in BrowserEventName]: [name: K, data: ChatStreamPayloads[K]]
}[BrowserEventName]
export type StreamResult = { status: 'completed' | 'stopped' }
export type StreamOptions = { signal?: AbortSignal; onEvent: (...event: BrowserEventArgs) => void }

export async function readChatStream(body: ReadableStream<Uint8Array>, onEvent: StreamOptions['onEvent']): Promise<StreamResult> {
  const reader = body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let eventName = 'message'
  let dataLines: string[] = []
  let completed = false
  let terminalStatus: StreamResult['status'] = 'completed'
  const dispatch = () => {
    if (!dataLines.length) { eventName = 'message'; return }
    const raw = dataLines.join('\n')
    dataLines = []
    const name = eventName
    eventName = 'message'
    let data: unknown
    try { data = JSON.parse(raw) } catch { throw new ApiError('回答流格式异常，请重试', 200, { code: 'INVALID_CHAT_EVENT' }) }
    if (!validChatEvent(name, data)) throw new ApiError('回答流格式异常，请重试', 200, { code: 'INVALID_CHAT_EVENT' })
    const event = [name, data] as BrowserEventArgs
    onEvent(...event)
    if (event[0] === 'error') throw new ApiError(event[1].message || '回答生成失败', 200, event[1])
    if (name === 'done') completed = true
    if (name === 'stopped') { completed = true; terminalStatus = 'stopped' }
  }
  const consumeLine = (line: string) => {
    line = line.replace(/\r$/, '')
    if (line.startsWith('event:')) {
      eventName = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      dataLines.push(line.slice(5).replace(/^ /, ''))
    } else if (!line) {
      dispatch()
    }
  }
  try {
    while (!completed) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const lines = buffer.split('\n')
      buffer = lines.pop() || ''
      for (const line of lines) {
        consumeLine(line)
        if (completed) break
      }
    }
    if (!completed) {
      buffer += decoder.decode()
      if (buffer) buffer.split('\n').forEach(consumeLine)
      dispatch()
    }
    if (!completed) throw new ApiError('连接已中断，回答未完成，请重试', 0)
    return { status: terminalStatus }
  } finally {
    try { await reader.cancel?.() } catch { /* the stream may already be closed */ }
    reader.releaseLock?.()
  }
}
