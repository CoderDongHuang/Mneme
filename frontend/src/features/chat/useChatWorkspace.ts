import { ApiError } from '../../api/apiError'
import type { SetStateAction, FormEvent, MouseEvent } from 'react'
import type { ChatSession, ChatSessionDeletionReceipt } from '../../api/generated/chat-session'
import type { KnowledgeBase } from '../../api/generated/knowledge-base'
import type { StreamMemory } from '../../api/generated/chat-stream'
import type { ActiveRequest, ChatCitation, ChatMessage, Conversation, RetrievalScope } from './types'
import { useCallback, useEffect, useRef, useState } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import useIndependentRead from '../../hooks/useIndependentRead'
import { validBases, validSessions } from '../../api/collectionValidation'
import { t, useI18n } from '../../i18n'
import { endpoints, streamChat } from '../../api/client'
import normalizeChatHistory from './normalizeChatHistory'
import { emptyFilters } from '../../components/RetrievalFilters'
import useChatScroll from '../../hooks/useChatScroll'

export default function useChatWorkspace(workspace: boolean) {
  useI18n();
  const navigate = useNavigate()
  const location = useLocation()
  const [toolsOpen, setToolsOpen] = useState(false)
  const toolsTrigger = useRef<HTMLButtonElement>(null)
  const [toolMode, setToolMode] = useState<string | null>(() => workspace && new URLSearchParams(window.location.search).has('document') ? 'reader' : null)
  useEffect(() => { if (workspace && new URLSearchParams(location.search).has('document')) setToolMode('reader') }, [workspace, location.search])
  const [renaming, setRenaming] = useState<ChatSession | null>(null)
  const [renameBusy, setRenameBusy] = useState(false)
  const renameLock = useRef(false)
  const [narrow, setNarrow] = useState(window.innerWidth <= 1279)
  const sessionRead = useIndependentRead<ChatSession[]>(endpoints.sessions, validSessions)
  const kbRead = useIndependentRead<KnowledgeBase[]>(endpoints.knowledgeBases, validBases)
  const knowledgeBases = kbRead.data || []
  const setSessions = sessionRead.commit
  const sessionUnavailable = sessionRead.data === null || sessionRead.error || sessionRead.loading
  const kbUnavailable = kbRead.data === null || kbRead.error || kbRead.loading
  const initialSelection = useRef(new URLSearchParams(window.location.search).get('session'))
  const [requestedPending, setRequestedPending] = useState(!!initialSelection.current)
  const kbInitialized = useRef(false)
  const [conversation, setConversation] = useState<Conversation>({ session: null, messages: [] })
  const { session: activeSession, messages } = conversation
  const setMessages = (update: SetStateAction<ChatMessage[]>) => setConversation(current => ({ ...current, messages: typeof update === 'function' ? update(current.messages) : update }))
  const [switching, setSwitching] = useState(false)
  const [historyFailure, setHistoryFailure] = useState<ChatSession | null>(null)
  const selectionRef = useRef(0)
  const [selectedKbIds, setSelectedKbIds] = useState<string[]>([])
  const [retrievalFilters, setRetrievalFilters] = useState<RetrievalScope>({ ...emptyFilters })
  const [input, setInput] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [sidebarOpen, setSidebarOpen] = useState(() => window.innerWidth >= 1280)
  useEffect(() => { const resize = () => { setNarrow(window.innerWidth <= 1279); setSidebarOpen(window.innerWidth >= 1280) }; window.addEventListener('resize', resize); return () => window.removeEventListener('resize', resize) }, [])
  const [kbMenuOpen, setKbMenuOpen] = useState(false)
  const [sourceDrawer, setSourceDrawer] = useState<ChatCitation[] | null>(null)
  const [error, setError] = useState('')
  const [deletionTask, setDeletionTask] = useState<ChatSessionDeletionReceipt | null>(null)
  const [deletingSessions, setDeletingSessions] = useState<number[]>([])
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])
  const abortRef = useRef<AbortController | null>(null)
  const activeRequestRef = useRef<ActiveRequest | null>(null)
  const [stopBusy, setStopBusy] = useState(false)
  const memoryLocks = useRef(new Set<string>())
  const [memoryBusy, setMemoryBusy] = useState<Record<string, boolean>>({})
  const sessionLocks = useRef(new Set<number>())
  const bottomRef = useRef<HTMLDivElement>(null)
  const conversationRef = useRef<HTMLDivElement>(null)
  const { unseen, scrollToBottom } = useChatScroll(conversationRef, messages)
  const [compact, setCompact] = useState(window.innerWidth <= 819)
  useEffect(() => {
    const resize = () => setCompact(window.innerWidth <= 819)
    window.addEventListener('resize', resize)
    return () => window.removeEventListener('resize', resize)
  }, [])
  const closeSources = useCallback(() => setSourceDrawer(null), [])

  const chooseSession = useCallback(async (session: ChatSession) => {
    if (abortRef.current || sessionLocks.current.has(session.id)) return
    const selection = ++selectionRef.current
    setSwitching(true)
    setHistoryFailure(null)
    setError('')
    try {
      const history = await endpoints.sessionMessages(session.id)
      if (selection !== selectionRef.current) return
      setConversation({ session, messages: normalizeChatHistory(history, session.id) })
      setSourceDrawer(null)
      if (window.innerWidth < 900) setSidebarOpen(false)
      scrollToBottom()
    } catch {
      if (selection === selectionRef.current) setHistoryFailure(session)
    } finally { if (selection === selectionRef.current) setSwitching(false) }
  }, [scrollToBottom])

  useEffect(() => {
    if (sessionRead.data === null || !initialSelection.current) return
    const requested = initialSelection.current
    initialSelection.current = null
    const match = sessionRead.data.find(item => String(item.id) === requested)
    if (match) void chooseSession(match)
    setRequestedPending(false)
  }, [sessionRead.data, chooseSession])
  useEffect(() => {
    if (kbRead.data === null) return
    const ids = kbRead.data.map(item => String(item.id))
    const initialized = kbInitialized.current
    setSelectedKbIds(current => initialized ? current.filter(id => ids.includes(id)) : ids)
    kbInitialized.current = true
  }, [kbRead.data])

  useEffect(() => () => { selectionRef.current++; abortRef.current?.abort() }, [])


  function newChat() {
    if (abortRef.current) return
    selectionRef.current++
    initialSelection.current = null
    setRequestedPending(false)
    setSwitching(false)
    setHistoryFailure(null)
    setConversation({ session: null, messages: [] })
    setInput('')
    setSourceDrawer(null)
    if (window.innerWidth <= 819) setSidebarOpen(false)
    scrollToBottom()
  }

  async function ensureSession() {
    if (activeSession) return activeSession
    const created = await endpoints.createSession(t("新对话"))
    setConversation(current => ({ ...current, session: created }))
    setSessions((current) => [created, ...current])
    return created
  }

  async function sendMessage(event?: FormEvent, retryText?: string) {
    event?.preventDefault()
    const text = (retryText ?? input).trim()
    if (!text || abortRef.current || kbUnavailable || requestedPending || switching || historyFailure) return
    const controller = new AbortController()
    const active: ActiveRequest = { controller, requestId: crypto.randomUUID(), sent: false, stopRequested: false, stopped: false, stopInFlight: false, terminal: false }
    activeRequestRef.current = active
    abortRef.current = controller
    setError('')
    setInput('')
    setStreaming(true)
    setStopBusy(false)
    const userMessage: ChatMessage = { id: `u-${crypto.randomUUID()}`, role: 'user', content: text }
    const assistantId = `a-${crypto.randomUUID()}`
    scrollToBottom()
    const updateAssistant = (changes: Partial<ChatMessage>) => setMessages(current => current.map(message => message.id === assistantId ? { ...message, ...changes } : message))
    setMessages((current) => [...current, userMessage, { id: assistantId, role: 'assistant', content: '', sources: [], pending: [], status: 'streaming', requestText: text }])

    try {
      const session = await ensureSession()
      controller.signal.throwIfAborted()
      active.sent = true
      active.sessionId = String(session.id)
      const result = await streamChat({
        request_id: active.requestId,
        session_id: String(session.id),
        message: text,
        knowledge_base_ids: selectedKbIds,
        ...retrievalFilters,
      }, {
        signal: controller.signal,
        onEvent(name, data) {
          if (abortRef.current !== controller || controller.signal.aborted) return
          if (name === 'start' && data.request_id === active.requestId && String(data.session_id) === active.sessionId && Number.isSafeInteger(data.answer_generation) && data.answer_generation > 0) {
            active.generation = data.answer_generation
            if (active.stopRequested) void confirmStop(active)
          } else if (name === 'done') {
            active.terminal = true
          } else if (name === 'stopped') {
            active.stopped = true
            active.terminal = true
          } else if (name === 'meta') {
            setMessages((current) => current.map((message) => message.id === assistantId ? { ...message, sources: data.sources || [], intent: data.intent } : message))
          } else if (name === 'phase') {
            updateAssistant({ phase: data.stage })
          } else if (name === 'token') {
            setMessages((current) => current.map((message) => message.id === assistantId ? { ...message, content: message.content + (data.content || '') } : message))
          } else if (name === 'memory') {
            setMessages((current) => current.map((message) => message.id === assistantId ? { ...message, pending: data.pending || [], memoryStatus: data.status } : message))

          }
        },
      })
      active.terminal = true
      setError(current => current === active.stopError ? '' : current)
      updateAssistant({ status: result?.status === 'stopped' ? 'stopped' : 'complete' })
      void sessionRead.refresh()
    } catch (caught) {
      const requestError = caught instanceof Error ? caught : new Error(String(caught))
      const stopped = active.stopped
      if (stopped) setError(current => current === active.stopError ? '' : current)
      updateAssistant({ status: stopped ? 'stopped' : 'failed', error: stopped ? '' : requestError.message,
        errorCode: (requestError instanceof ApiError ? requestError.payload?.code : undefined) || ((requestError instanceof ApiError && requestError.status === 0) || requestError.name === 'AbortError' ? 'CLIENT_DISCONNECTED' : undefined) })
    } finally {
      if (abortRef.current === controller) {
        setStreaming(false)
        abortRef.current = null
        activeRequestRef.current = null
        setStopBusy(false)
      }
    }
  }

  async function confirmStop(active: ActiveRequest) {
    if (activeRequestRef.current !== active || active.terminal || active.stopInFlight || !active.generation) return
    active.stopInFlight = true
    try {
      const result = await endpoints.stopChat({ session_id: active.sessionId, request_id: active.requestId, answer_generation: active.generation })
      if (activeRequestRef.current !== active || active.terminal) return
      if (result?.status === 'stopped') {
        active.stopped = true
        active.controller.abort()
      } else if (result?.status !== 'completed') throw new Error(t('停止未确认，请重试；当前回答仍在生成'))
    } catch (caught) {
      const requestError = caught instanceof Error ? caught : new Error(String(caught))
      if (activeRequestRef.current === active && !active.terminal) {
        active.stopError = `${t('停止未确认，请重试；当前回答仍在生成')}：${requestError.message}`
        setError(active.stopError)
        active.stopRequested = false
      }
    } finally {
      active.stopInFlight = false
      if (activeRequestRef.current === active) setStopBusy(false)
    }
  }

  function stopGeneration() {
    const active = activeRequestRef.current
    if (!active || active.terminal || active.stopRequested) return
    active.stopRequested = true
    setStopBusy(true)
    if (!active.sent) { active.stopped = true; active.controller.abort() }
    else if (active.generation) void confirmStop(active)
  }

  async function removeSession(event: MouseEvent, session: ChatSession) {
    event.stopPropagation()
    if (abortRef.current || switching || sessionUnavailable || sessionLocks.current.has(session.id)) return
    sessionLocks.current.add(session.id)
    setDeletingSessions(current => [...current, session.id])
    setError('')
    setDeletionTask(null)
    try {
      const receipt = await endpoints.deleteSession(session.id)
      if (!mounted.current) return
      if (receipt?.accepted !== true || typeof receipt.task_id !== 'string' || !/^task_[a-zA-Z0-9_]+$/.test(receipt.task_id)
        || !['pending', 'processing', 'retry', 'failed', 'completed'].includes(receipt.status))
        throw new Error(t('删除结果未确认，请刷新会话与任务中心核对后再操作。'))
      setSessions((current) => current.filter((item) => item.id !== session.id))
      setConversation(current => current.session?.id === session.id ? { session: null, messages: [] } : current)
      setDeletionTask(receipt)
    } catch (caught) {
      const requestError = caught instanceof Error ? caught : new Error(String(caught))
      if (mounted.current) setError(requestError.message) }
    finally {
      sessionLocks.current.delete(session.id)
      if (mounted.current) setDeletingSessions(current => current.filter(id => id !== session.id))
    }
  }

  async function resolveMemory(messageId: ChatMessage['id'], memory: StreamMemory, action: 'confirm' | 'dismiss') {
    if (memoryLocks.current.has(memory.temp_id)) return
    memoryLocks.current.add(memory.temp_id)
    setMemoryBusy(current => ({ ...current, [memory.temp_id]: true }))
    try {
      await endpoints.confirmMemory({ ...memory, action })
      setMessages((current) => current.map((message) => message.id === messageId ? {
        ...message, pending: (message.pending || []).filter((item) => item.temp_id !== memory.temp_id),
      } : message))
    } catch (caught) {
      const requestError = caught instanceof Error ? caught : new Error(String(caught))
      setError(requestError.message) }
    finally {
      memoryLocks.current.delete(memory.temp_id)
      setMemoryBusy(current => ({ ...current, [memory.temp_id]: false }))
    }
  }

  const displaySources = sourceDrawer || messages.findLast(message => message.sources?.length)?.sources || []
  async function rename(event: FormEvent) {
    event.preventDefault()
    if (renameLock.current || sessionUnavailable || !renaming) return
    renameLock.current = true; setRenameBusy(true)
    try {
      await endpoints.renameSession(renaming.id, (renaming.title || ''))
      setSessions(items => items.map(item => item.id === renaming.id ? { ...item, title: renaming.title } : item))
      setConversation(current => current.session?.id === renaming.id ? { ...current, session: { ...current.session, title: renaming.title } } : current)
      setRenaming(null)
    } catch (caught) { setError(caught instanceof Error ? caught.message : String(caught)) } finally { renameLock.current = false; setRenameBusy(false) }
  }
  const selectedLabel = (() => {
    if (kbRead.error) return t('资料库暂不可用')
    if (kbRead.loading || kbRead.data === null) return t('资料库加载中…')
    if (!knowledgeBases.length) return t("暂无资料库")
    if (selectedKbIds.length === knowledgeBases.length) return t("全部资料库")
    if (!selectedKbIds.length) return t("不使用资料")
    return t("已选 {0} 个资料库", [selectedKbIds.length])
  })()

  return {
    toolsOpen, setToolsOpen, toolsTrigger, toolMode,
    setToolMode, renaming, setRenaming, renameBusy,
    narrow, sessionRead, kbRead, knowledgeBases,
    sessionUnavailable, kbUnavailable, activeSession, messages,
    requestedPending, switching, historyFailure, selectedKbIds,
    setSelectedKbIds, retrievalFilters, setRetrievalFilters, input,
    setInput, streaming, sidebarOpen, setSidebarOpen,
    kbMenuOpen, setKbMenuOpen, sourceDrawer, setSourceDrawer,
    error, setError, deletionTask, deletingSessions,
    stopBusy, memoryBusy, bottomRef, conversationRef,
    unseen, scrollToBottom, compact, closeSources,
    chooseSession, newChat, sendMessage, stopGeneration,
    removeSession, resolveMemory, displaySources, rename,
    selectedLabel, navigate
  }
}
