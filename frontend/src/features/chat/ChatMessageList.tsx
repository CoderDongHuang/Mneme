import type { RefObject } from 'react'
import type { StreamMemory } from '../../api/generated/chat-stream'
import type { ChatSessionDeletionReceipt } from '../../api/generated/chat-session'
import type { ChatCitation, ChatMessage } from './types'
import { lazy, Suspense } from 'react'
import { Link } from 'react-router-dom'
import { Check, Quote, Sparkles, X } from 'lucide-react'
import { FeedbackBlock } from '../../components/ui'
import { t } from '../../i18n'
import logo from '../../assets/mneme-logo.svg'

const AnswerMarkdown = lazy(() => import('../../components/AnswerMarkdown'))
const phaseLabels = {
  generating: '正在生成回答…',
  verifying: '正在核验引用与结论…',
  persisting: '正在保存回答…',
}


function answerFailure(message: ChatMessage) {
  const labels: Record<string, string> = {
    CLIENT_DISCONNECTED: '连接已中断，请重试',
    MODEL_TIMEOUT: '模型响应超时，请重试',
    MODEL_ERROR: '模型生成失败，请重试',
    GROUNDING_FAILED: '引用核验失败，请重试',
    MEMORY_FAILED: '记忆处理失败，请重试',
    INVALID_CHAT_EVENT: '回答流格式异常，请重试',
  }

  return message.error || t(Object.hasOwn(labels, message.errorCode || '') ? labels[message.errorCode || ''] : '回答未完成，请重试')
}

type Props = {
  conversationRef: RefObject<HTMLDivElement | null>
  bottomRef: RefObject<HTMLDivElement | null>
  switching: boolean
  historyFailure: unknown
  canRetryHistory: boolean
  onRetryHistory: () => void
  messages: ChatMessage[]
  onSelectPrompt: (value: string) => void
  streaming: boolean
  sessionUnavailable: boolean
  onRetryAnswer: (text: string) => void
  onOpenSources: (sources: ChatCitation[]) => void
  memoryBusy: Record<string, boolean>
  onResolveMemory: (id: ChatMessage['id'], memory: StreamMemory, action: 'confirm' | 'dismiss') => void
  onError: (error: string) => void
  error: string
  deletionTask: ChatSessionDeletionReceipt | null
}

export default function ChatMessageList({
  conversationRef,
  bottomRef,
  switching,
  historyFailure,
  canRetryHistory,
  onRetryHistory,
  messages,
  onSelectPrompt,
  streaming,
  sessionUnavailable,
  onRetryAnswer,
  onOpenSources,
  memoryBusy,
  onResolveMemory,
  onError,
  error,
  deletionTask,
}: Props) {
  const suggestedPrompts = [
    t('梳理这份资料的核心结构'),
    t('根据我的薄弱点安排复习'),
    t('对比两个概念的差异'),
    t('检查我的理解是否准确'),
  ]

  async function copyAnswer(message: ChatMessage) {
    const citations = message.sources?.length
      ? '\n\n' + message.sources.map((source, index) => (
        `[${index + 1}] ${source.document_name || source.document_id} · ${source.page || t('全文')}\n${source.chunk_content || ''}`
      )).join('\n\n')
      : ''

    try {
      await navigator.clipboard.writeText(message.content + citations)
    } catch {
      onError(t('复制失败，请手动选择文本复制'))
    }
  }

  return (
    <div ref={conversationRef} className="conversation" aria-busy={switching}>
      {switching && <p role="status">{t('正在切换对话…')}</p>}
      {!!historyFailure && <FeedbackBlock
        error={t('历史消息加载失败，已保留当前回答和草稿。请重试读取或选择新对话。')}
        message={undefined}
        onRetry={canRetryHistory ? onRetryHistory : undefined}
      />}
      {!messages.length ? (
        <div className="chat-welcome">
          <p className="eyebrow">{t('开始新的学习对话')}</p>
          <h1>{t('今天想弄懂什么？')}</h1>
          <p>{t('直接提问，或从已上传的课件、笔记和报告中寻找答案。')}</p>
          <div className="prompt-grid">
            {suggestedPrompts.map((prompt, index) => (
              <button key={prompt} onClick={() => onSelectPrompt(prompt)}><span>0{index + 1}</span>{prompt}</button>
            ))}
          </div>
        </div>
      ) : messages.map(message => (
        <article key={message.id} className={`message message-${message.role}`}>
          <div className="message-label">
            {message.role === 'user' ? <span className="message-avatar">{t('我')}</span> : <img src={logo} alt="Mneme" />}
          </div>
          <div className="message-body">
            {message.role === 'assistant' ? (
              message.content
                ? <><div className="assistant-name">Mneme</div><Suspense fallback={<p style={{ whiteSpace: 'pre-wrap' }}>{message.content}</p>}><AnswerMarkdown>{message.content}</AnswerMarkdown></Suspense></>
                : message.status === 'streaming'
                  ? null
                  : <p>{message.status === 'stopped' ? t('已停止生成') : t('未生成回答')}</p>
            ) : <p>{message.content}</p>}
            {message.role === 'assistant' && message.status === 'streaming' && (
              <p className="muted" role="status" aria-live="polite">{t(message.phase ? phaseLabels[message.phase] : '正在连接服务并准备上下文…')}</p>
            )}
            {message.role === 'assistant' && <div className="message-actions">
              {message.status === 'failed' && <p role="alert">{answerFailure(message)}{message.content ? ` · ${t('已保留部分回答')}` : ''}</p>}
              {message.content && <button onClick={() => copyAnswer(message)}>{t('复制回答')}</button>}
              {message.status === 'stopped' && message.content && <span role="status">{t('已停止 · 保留部分回答')}</span>}
              {['failed', 'stopped'].includes(message.status || '') && message.requestText && (
                <button disabled={streaming || switching || sessionUnavailable} onClick={() => onRetryAnswer(message.requestText || '')}>{t('重试')}</button>
              )}
            </div>}
            {!!message.sources?.length && (
              <button className="source-trigger" onClick={() => onOpenSources(message.sources || [])}><Quote size={15} />{t('查看 ')}{(message.sources || []).length}{t(' 条资料依据')}</button>
            )}
            {message.memoryStatus === 'queued' && <p className="muted" role="status">{t('回答已保存，记忆正在后台处理。')} <Link to="/tasks">{t('查看记忆任务')}</Link> · <Link to="/memory">{t('前往学习记忆确认')}</Link></p>}
            {!!message.pending?.length && <div className="memory-confirmations">{(message.pending || []).map(memory => (
              <div key={memory.temp_id} aria-busy={!!memoryBusy[memory.temp_id]}>
                <Sparkles size={16} />
                <span><small>{t('是否记住')}</small>{memory.content}</span>
                <button disabled={!!memoryBusy[memory.temp_id]} onClick={() => onResolveMemory(message.id, memory, 'confirm')} title={t('确认')} aria-label={t('确认记忆')}><Check size={15} /></button>
                <button disabled={!!memoryBusy[memory.temp_id]} onClick={() => onResolveMemory(message.id, memory, 'dismiss')} title={t('忽略')} aria-label={t('忽略记忆')}><X size={15} /></button>
              </div>
            ))}</div>}
          </div>
        </article>
      ))}
      {error && <div className="chat-error" role="alert">{error}</div>}
      {deletionTask && <div className="hint-panel" role="status">{t(deletionTask.status === 'completed' ? '会话清理已完成。' : '会话删除已受理，最终清理结果请在任务中心查看。')} <Link to="/tasks">{t('查看清理任务')}</Link></div>}
      <div ref={bottomRef} />
    </div>
  )
}
