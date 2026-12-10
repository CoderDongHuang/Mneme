import type { ChatStreamPayloads, StreamSource, StreamMemory } from '../../api/generated/chat-stream'
import type { ChatSession } from '../../api/generated/chat-session'

export type ChatCitation = {
  [K in keyof StreamSource]: StreamSource[K] | null
} & { document_name: string; chunk_content: string }

export type ChatMessage = {
  id: number | string
  role: 'user' | 'assistant' | 'system'
  content: string
  status?: string
  phase?: ChatStreamPayloads['phase']['stage']
  errorCode?: string | null
  error?: string
  sources?: ChatCitation[]
  requestText?: string
  pending?: StreamMemory[]
  intent?: string | null
  memoryStatus?: 'queued' | null
}

export type Conversation = { session: ChatSession | null; messages: ChatMessage[] }
export type RetrievalScope = { selected_document_ids: string[]; tags: string[]; date_from: string; date_to: string }
export type ActiveRequest = {
  controller: AbortController
  requestId: string
  sent: boolean
  stopRequested: boolean
  stopped: boolean
  stopInFlight: boolean
  terminal: boolean
  sessionId?: string
  generation?: number
  stopError?: string
}
