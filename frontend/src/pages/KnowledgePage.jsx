import useKnowledgeWorkspace from '../features/knowledge/useKnowledgeWorkspace'
import KnowledgeBaseDialog from '../features/knowledge/KnowledgeBaseDialog'
import { t } from '../i18n'
import {
  BookCopy,
  Plus,
  Search,
  Trash2,
  UploadCloud,
} from "lucide-react";
import KnowledgeDocumentList from '../features/knowledge/KnowledgeDocumentList'
import DocumentVersions from '../features/knowledge/DocumentVersions'
import DocumentDetail from "../components/DocumentDetail";
import { FeedbackBlock, PageHeader } from "../components/ui";
import LoadingState from "../components/LoadingState";
import StatusBadge from "../components/StatusBadge";
import { useAuth } from "../state/AuthContext";
import "../styles/knowledge.css";
import '../styles/reference-knowledge.css'
export default function KnowledgePage() {
  const { session } = useAuth();
  return <KnowledgeView key={session?.userId || session?.username || 'anonymous'} session={session} />;
}

function KnowledgeView({ session }) {
  const {
    fmt, baseRead, documentRead, notificationRead,
    activeKbId, selectKb, knowledgeBases, documents,
    notifications, baseMutation, setBaseMutation, basesUnavailable,
    documentsUnavailable, baseBusy, uploadQueue, uploading,
    retry, cancel, preferences, fileType,
    setFileType, statusFilter, setStatusFilter, selectedIds,
    setSelectedIds, setDetail, bulkBusy, notice,
    query, setQuery, dialogOpen, setDialogOpen,
    form, setForm, error, fileRef,
    replaceRef, setReplacingDocument, versionDialog, setVersionDialog,
    documentBusy, createBase, upload, deleteBase,
    verifyBaseMutation, deleteDocument, reparseDocument, repairIndex,
    replaceDocument, showVersions, restoreVersion, visibleDocuments,
    bulk, readyCount, chunkCount, previewDocument,
    activeKb
  } = useKnowledgeWorkspace(session);
  return (
    <div className="knowledge-page reference-knowledge">
      <PageHeader title={t('知识库')} description={t('管理资料、查看解析质量、追踪索引状态')} />
      <input ref={replaceRef} type="file" hidden accept=".pdf,.docx,.pptx,.xlsx,.xlsm,.csv,.md,.markdown,.txt,.html,.htm" onChange={event => replaceDocument(event.target.files?.[0])} />
      <input ref={fileRef} type="file" multiple hidden accept=".pdf,.docx,.pptx,.xlsx,.xlsm,.csv,.md,.markdown,.txt,.html,.htm" onChange={event => upload(event.target.files)} />
      <div className="reference-split knowledge-split">
        <section className="knowledge-files" onDragOver={event => event.preventDefault()} onDrop={event => { event.preventDefault(); if (activeKbId && !documentsUnavailable) upload(event.dataTransfer.files) }}>
          <div className="knowledge-controls">
            <label className="search-field"><Search size={18} /><input aria-label={t('筛选文档')} value={query} onChange={e => setQuery(e.target.value)} placeholder={t('搜索文件名、关键词…')} /></label>
            <select aria-label={t('文件类型')} value={fileType} onChange={e => setFileType(e.target.value)}><option value="all">{t('文件类型')}</option>{[...new Set(documents.map(item => item.fileName.split('.').at(-1).toLowerCase()))].map(type => <option key={type}>{type}</option>)}</select>
            <select aria-label={t('处理状态')} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}><option value="all">{t('全部状态')}</option>{[...new Set(documents.map(item => item.status))].map(status => <option key={status}>{status}</option>)}</select>
            <button className="primary-button" disabled={uploading || !activeKbId || documentsUnavailable} onClick={() => fileRef.current?.click()}><UploadCloud size={17} />{uploading ? t('处理中') : t('导入资料')}</button>
          </div>
          <div className="knowledge-library-bar"><select aria-label={t('资料库')} value={activeKbId || ''} disabled={Boolean(baseMutation)} onChange={e => selectKb(knowledgeBases.find(kb => String(kb.id) === e.target.value)?.id || null)}>{!knowledgeBases.length && <option value="">{t(baseRead.data ? '还没有资料库' : baseRead.error ? '资料库不可用' : '正在读取资料库…')}</option>}{knowledgeBases.map(kb => <option value={kb.id} key={kb.id}>{kb.name}</option>)}</select><button disabled={basesUnavailable || Boolean(baseMutation)} onClick={() => setDialogOpen(true)}><Plus size={15} />{t('新建资料库')}</button>{activeKb && <button className="icon-button" aria-label={t('删除资料库')} disabled={baseBusy || uploading || documentsUnavailable || Boolean(baseMutation)} onClick={deleteBase}><Trash2 size={15} /></button>}<span>{documentRead.data && <>{fmt.integer(documents.length)} {t('文档')} · {fmt.integer(readyCount)} {t('可检索')} · {fmt.integer(chunkCount)} {t('语义片段')}</>}</span></div>
          <section aria-label={t('资料库读取')} aria-busy={baseRead.loading}><FeedbackBlock error={baseRead.error} onRetry={baseRead.error && !baseRead.loading ? baseRead.refresh : undefined} />{baseRead.data && baseRead.error && <p className="muted">{t('资料库记录可能已过期，刷新成功后可继续操作。')}</p>}</section>
          {activeKb && <section aria-label={t('文档读取')} aria-busy={documentRead.loading}>{documentRead.loading && <p role="status">{t('正在读取文档列表…')}</p>}<FeedbackBlock error={documentRead.error} onRetry={documentRead.error && !documentRead.loading ? documentRead.refresh : undefined} />{documentRead.data && documentRead.error && <p className="muted">{t('文档记录可能已过期，刷新成功后可继续操作。')}</p>}</section>}
          <FeedbackBlock error={error} />
          {baseMutation && <div className="feedback-block is-error"><button type="button" disabled={baseBusy} onClick={verifyBaseMutation}>{t(baseMutation.kind === 'create' ? '核对资料库' : '核对删除结果')}</button>{baseMutation.state === 'verified-absent' && baseMutation.kind === 'create' && <button type="button" onClick={() => setBaseMutation(null)}>{t('明确重新创建')}</button>}{baseMutation.state === 'verified-present' && baseMutation.kind === 'delete' && <button type="button" onClick={() => setBaseMutation(null)}>{t('明确重新删除')}</button>}</div>}
          <FeedbackBlock message={notice} />
          {baseRead.data === null && baseRead.loading ? <LoadingState /> : baseRead.data === null ? null : !activeKb && !baseRead.error ? <div className="documents-empty"><BookCopy size={32} /><h2>{t('建立第一个资料库')}</h2><p>{t('不同课程或主题建议分别管理。')}</p><button disabled={basesUnavailable} onClick={() => setDialogOpen(true)}>{t('新建资料库')}</button></div> : activeKb ? <>
            <KnowledgeDocumentList
              documents={documents}
              visibleDocuments={visibleDocuments}
              documentRead={documentRead}
              documentsUnavailable={documentsUnavailable}
              bulkBusy={bulkBusy}
              selectedIds={selectedIds}
              setSelectedIds={setSelectedIds}
              previewDocument={previewDocument}
              documentBusy={documentBusy}
              onSelect={setDetail}
              onShowVersions={showVersions}
              onReplace={document => { setReplacingDocument(document); replaceRef.current?.click() }}
              onReparse={reparseDocument}
              onDelete={deleteDocument}
              onBulk={bulk}
            />
          </> : null}
          {uploadQueue.length > 0 && <div className="upload-queue" aria-live="polite">{uploadQueue.map(item => <div className={`upload-queue-item ${item.status}`} key={item.id}><strong>{item.name}</strong><span>{t(item.message)}</span>{item.status === 'failed' && <button disabled={uploading} onClick={() => retry(item)}>{t('重试此文件')}</button>}{['pending', 'uploading', 'uncertain'].includes(item.status) && <button onClick={() => cancel(item)}>{t(item.status === 'uncertain' ? '核实上传状态' : '取消上传')}</button>}{item.status === 'submitted' && <a href="/tasks">{t('任务中心')}</a>}</div>)}</div>}
          <section className="recent-activity" aria-label={t('最近活动')} aria-busy={notificationRead.loading}><header><h3>{t('最近活动')}</h3><a href="/tasks">{t('查看全部 →')}</a></header>{notificationRead.loading && <p role="status">{t('正在读取最近活动…')}</p>}<FeedbackBlock error={notificationRead.error} onRetry={notificationRead.error && !notificationRead.loading ? notificationRead.refresh : undefined} />{preferences.notifications && notifications.length ? notifications.slice(0, 5).map(item => <div key={item.task_id}><StatusBadge status={item.status} /><span>{item.file_name || (item.task_type === 'document_ingest' ? t('文档解析') : t('资料库任务'))}</span><small>{item.error_message || (item.status === 'completed' ? t('已完成') : t('处理中'))}</small></div>) : !notificationRead.loading && !notificationRead.error && <p className="muted">{t(preferences.notifications ? '暂无处理活动' : '应用通知已关闭')}</p>}</section>
        </section>
        <DocumentDetail document={previewDocument} onClose={() => setDetail(false)} onRepairIndex={repairIndex} indexBusy={documentsUnavailable || documentBusy[previewDocument?.id]} />
      </div>

      <KnowledgeBaseDialog dialogOpen={dialogOpen} baseBusy={baseBusy} setDialogOpen={setDialogOpen} createBase={createBase} baseMutation={baseMutation} form={form} setForm={setForm} verifyBaseMutation={verifyBaseMutation} error={error} basesUnavailable={basesUnavailable} />
      {versionDialog && (
        <DocumentVersions key={versionDialog.document.id}
          document={documents.find(item => item.id === versionDialog.document.id) || versionDialog.document}
          busy={Boolean(documentBusy[versionDialog.document.id])}
          unavailable={documentsUnavailable || !documents.some(item => item.id === versionDialog.document.id
            && !['deleting', 'parsing', 'index_repairing'].includes(item.status))}
          onClose={() => setVersionDialog(null)} onRestore={restoreVersion} />
      )}
    </div>
  );
}
