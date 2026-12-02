import useChatWorkspace from '../features/chat/useChatWorkspace'
import { useAuth } from '../state/AuthContext'
import { t } from '../i18n'
import {
  BookOpen, Check, ChevronDown, PanelLeftClose, PanelLeftOpen,
  SlidersHorizontal, X,
} from 'lucide-react'
import { FeedbackBlock, Modal } from '../components/ui'
import ChatHistoryPanel from '../features/chat/ChatHistoryPanel'
import ChatComposer from '../features/chat/ChatComposer'
import ChatMessageList from '../features/chat/ChatMessageList'
import ChatSourceDrawer from '../features/chat/ChatSourceDrawer'
import { emptyFilters } from '../components/RetrievalFilters'
import '../styles/chat.css'
import '../styles/reference-chat.css'

export default function ChatPage(props) {
  const session = useAuth()?.session
  return <ChatView key={session?.userId || session?.username || 'anonymous'} {...props} />
}

function ChatView({ renderTools, workspace = false }) {
  const {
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
  } = useChatWorkspace(workspace)

  return (
    <div className={`chat-page reference-chat ${sidebarOpen ? '' : 'sidebar-collapsed'} ${!narrow ? 'with-sources' : ''}`}>
      {compact && sidebarOpen && <button className="history-scrim" aria-label={t('关闭会话栏')} tabIndex={-1} onClick={() => setSidebarOpen(false)} />}
      <ChatHistoryPanel read={sessionRead} unavailable={sessionUnavailable} activeSessionId={activeSession?.id}
        streaming={streaming} switching={switching} deletingSessions={deletingSessions}
        open={sidebarOpen} compact={compact} sourceModalOpen={!!sourceDrawer && narrow} setOpen={setSidebarOpen}
        onNew={newChat} onChoose={chooseSession} onRename={setRenaming} onDelete={removeSession} />

      <section className="chat-workspace" inert={(!!sourceDrawer && narrow) || (compact && sidebarOpen)}>
        <header className="chat-toolbar">
          <button className="collapse-history" onClick={() => setSidebarOpen((value) => !value)} title={t("切换会话栏")} aria-label={t("切换会话栏")} aria-expanded={sidebarOpen}>
            {sidebarOpen ? <PanelLeftClose size={19} /> : <PanelLeftOpen size={19} />}
          </button>
          <div className="chat-heading">
            <strong>{activeSession?.title || (workspace ? t('阅读工作台') : t("新的学习对话"))}</strong>
          </div>
          <div className="kb-selector">
            {renderTools && <div className="workspace-tool-menu"><button ref={toolsTrigger} aria-expanded={toolsOpen} onClick={() => setToolsOpen(!toolsOpen)}><SlidersHorizontal size={16} />{t('工具')}</button>{toolsOpen && <div>{[['reader', '引用阅读'], ['debug', '检索调试'], ['branch', '分支对比']].map(([id, label]) => <button key={id} onClick={() => { toolsTrigger.current?.focus(); setToolMode(id); setToolsOpen(false) }}>{t(label)}</button>)}</div>}</div>}
            <button aria-label={selectedLabel} aria-expanded={kbMenuOpen} onClick={() => setKbMenuOpen((value) => !value)}><BookOpen size={16} /><span>{selectedLabel}</span><ChevronDown size={15} /></button>
            {kbMenuOpen && (
              <div className="kb-menu">
                <div><strong>{t("检索范围")}</strong><button aria-label={t("关闭检索范围")} title={t("关闭检索范围")} onClick={() => setKbMenuOpen(false)}><X size={15} /></button></div>
                {knowledgeBases.length ? knowledgeBases.map((kb) => {
                  const id = String(kb.id)
                  const checked = selectedKbIds.includes(id)
                  return <label key={id}><input type="checkbox" checked={checked} disabled={kbUnavailable || streaming} onChange={() => { setSelectedKbIds((current) => checked ? current.filter((item) => item !== id) : [...current, id]); setRetrievalFilters({ ...emptyFilters }) }} /><span className="custom-check">{checked && <Check size={12} />}</span><span>{kb.name}</span></label>
                }) : !kbUnavailable && <p>{t("请先在资料库页面上传学习资料。")}</p>}
                <button disabled={kbRead.loading || streaming} onClick={kbRead.refresh}>{t('刷新资料库')}</button>
              </div>
            )}
          </div>
        </header>

        <div className="chat-read-feedback" role="region" aria-label={t('对话资料库读取')} aria-busy={kbRead.loading}>
          {kbRead.loading && <p role="status">{t('资料库加载中…')}</p>}
          <FeedbackBlock error={kbRead.error ? t('资料库加载失败。已有记录可能不是最新状态，请重试。') : ''} onRetry={kbRead.loading ? undefined : kbRead.refresh} />
        </div>
        <ChatMessageList
          conversationRef={conversationRef}
          bottomRef={bottomRef}
          switching={switching}
          historyFailure={historyFailure}
          canRetryHistory={!switching && !sessionUnavailable}
          onRetryHistory={() => chooseSession(historyFailure)}
          messages={messages}
          onSelectPrompt={setInput}
          streaming={streaming}
          sessionUnavailable={sessionUnavailable}
          onRetryAnswer={text => sendMessage(null, text)}
          onOpenSources={setSourceDrawer}
          memoryBusy={memoryBusy}
          onResolveMemory={resolveMemory}
          onError={setError}
          error={error}
          deletionTask={deletionTask}
        />

        {unseen && <button className="new-content" onClick={scrollToBottom}>{t("有新内容 · 返回底部")}</button>}
        <ChatComposer
          draft={input}
          onDraftChange={setInput}
          onSend={sendMessage}
          switching={switching}
          canSend={!kbUnavailable && !requestedPending && !switching && !historyFailure && !!input.trim()}
          streaming={streaming}
          stopBusy={stopBusy}
          onStop={stopGeneration}
          knowledgeBasesUnavailable={kbUnavailable}
          selectedKbIds={selectedKbIds}
          retrievalFilters={retrievalFilters}
          onRetrievalFiltersChange={setRetrievalFilters}
          selectedLabel={selectedLabel}
          sourceCount={displaySources.length}
          onOpenKnowledge={() => navigate('/knowledge')}
          onToggleKnowledgeMenu={() => setKbMenuOpen(value => !value)}
          onOpenSources={() => setSourceDrawer(displaySources)}
        />
      </section>

      <ChatSourceDrawer sources={displaySources} open={sourceDrawer} narrow={narrow}
        onClose={closeSources} onError={setError} />
      {renderTools && <Modal open={!!toolMode} title={t('工作台工具')} onClose={() => setToolMode(null)}>{toolMode && renderTools(toolMode)}</Modal>}
      <Modal open={!!renaming} title={t("重命名会话")} onClose={() => setRenaming(null)} busy={renameBusy}>{renaming && <form className="form-stack" onSubmit={rename}><label>{t("会话标题")}<input required maxLength={120} value={renaming.title} onChange={e => setRenaming({ ...renaming, title: e.target.value })} /></label>{error && <p role="alert">{error}</p>}<button className="primary-button" disabled={renameBusy || !renaming.title.trim()}>{t("保存标题")}</button></form>}</Modal>
    </div>
  )
}
