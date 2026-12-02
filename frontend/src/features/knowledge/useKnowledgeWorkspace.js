import { useEffect, useMemo, useRef, useState } from 'react'
import { useFormatters } from '../../hooks/useFormatters'
import { t, useI18n } from '../../i18n'
import { endpoints } from '../../api/client'
import { validBases, validKnowledgeBase } from '../../api/collectionValidation'
import useKnowledgeReads from './useKnowledgeReads'
import useUploadQueue from '../../hooks/useUploadQueue'
import { usePreferences } from '../../state/PreferencesContext'

const empty = [];
const isUncertainMutationError = error => error?.uncertain
  || error?.payload?.code === 'INVALID_API_RESPONSE'
  || error?.status === 0
  || error?.status >= 500
  || error?.status === 408
  || error?.status === 429;

export default function useKnowledgeWorkspace(session) {
  const fmt = useFormatters()
  useI18n();
  const { bases: baseRead, documents: documentRead, notifications: notificationRead, activeKbId, activeKbRef, selectKb } = useKnowledgeReads();
  const knowledgeBases = baseRead.data || empty, documents = documentRead.data || empty;
  const notifications = (notificationRead.data || []).filter((item, index, items) => items.findIndex(other => other.task_id === item.task_id) === index);
  const setKnowledgeBases = baseRead.commit, setDocuments = documentRead.commit;
  const [baseMutation, setBaseMutation] = useState(null);
  const basesUnavailable = baseRead.loading || !!baseRead.error || !baseRead.data;
  const documentsUnavailable = basesUnavailable || documentRead.loading || !!documentRead.error || !documentRead.data || Boolean(baseMutation);
  const actionLock = useRef(false);
  const [baseBusy, setBaseBusy] = useState(false);
  const { queue: uploadQueue, uploading, upload: submitFiles, retry, cancel } = useUploadQueue(`mneme.uploadQueue.${session?.userId || session?.username}`, (kbId, document) => {
    if (activeKbRef.current === kbId) setDocuments(current => [document, ...current.filter(item => item.id !== document.id)]);
  });
  const { preferences } = usePreferences();
  const [fileType, setFileType] = useState('all');
  const [statusFilter, setStatusFilter] = useState('all');
  const [selectedIds, setSelectedIds] = useState([]);
  const [detail, setDetail] = useState(null);
  const [bulkBusy, setBulkBusy] = useState(false);
  const bulkLock = useRef(false);
  const [notice, setNotice] = useState('');
  const [query, setQuery] = useState("");
  const [dialogOpen, setDialogOpen] = useState(false);
  const [form, setForm] = useState({ name: "", description: "" });
  const [error, setError] = useState("");
  const fileRef = useRef(null);
  const replaceRef = useRef(null);
  const [replacingDocument, setReplacingDocument] = useState(null);
  const [versionDialog, setVersionDialog] = useState(null);
  const documentLocks = useRef(new Set());
  const [documentBusy, setDocumentBusy] = useState({});
  const baseVerification = useRef(0);

  async function withDocument(document, action) {
    if (documentsUnavailable || !documents.some(item => item.id === document.id) || documentLocks.current.has(document.id)) return;
    documentLocks.current.add(document.id);
    setDocumentBusy(current => ({ ...current, [document.id]: true }));
    try { await action(); }
    catch (requestError) { setError(requestError.message); }
    finally {
      documentLocks.current.delete(document.id);
      setDocumentBusy(current => ({ ...current, [document.id]: false }));
    }
  }

  useEffect(() => { setSelectedIds([]); setDetail(null); setVersionDialog(null); }, [activeKbId]);
  useEffect(() => () => { baseVerification.current++; }, []);

  const activeKb = knowledgeBases.find((item) => item.id === activeKbId);

  async function createBase(event) {
    event.preventDefault();
    if (actionLock.current || basesUnavailable) return;
    actionLock.current = true;
    setBaseBusy(true);
    setError("");
    try {
      const created = await endpoints.createKnowledgeBase(form);
      if (!validKnowledgeBase(created)) {
        const uncertain = new Error('Creation receipt is invalid');
        uncertain.uncertain = true;
        throw uncertain;
      }
      setKnowledgeBases(current => [created, ...current]);
      selectKb(created.id);
      setForm({ name: "", description: "" });
      setDialogOpen(false);
    } catch (requestError) {
      if (isUncertainMutationError(requestError)) {
        setBaseMutation({ kind: 'create', state: 'needs-verification', draft: { ...form } });
        setError(t('创建结果尚未确认，请先核对资料库。'));
      } else setError(requestError.message);
    }
    finally { actionLock.current = false; setBaseBusy(false); }
  }

  async function upload(files) {
    if (documentsUnavailable || !activeKbId) return;
    await submitFiles(files, activeKbId);
    if (fileRef.current) fileRef.current.value = "";
  }

  async function deleteBase() {
    if (actionLock.current || documentsUnavailable || uploading || !activeKbId || !window.confirm(t("删除“{0}”及其文档、文件和检索索引？服务端失败时可在任务中心重试。", [activeKb?.name]))) return;
    const id = activeKbId;
    actionLock.current = true;
    setBaseBusy(true);
    setError("");
    try {
      const receipt = await endpoints.deleteKnowledgeBase(id);
      if (!receipt || receipt.deleted !== true) {
        const uncertain = new Error('Deletion receipt is invalid');
        uncertain.uncertain = true;
        throw uncertain;
      }
      const remaining = knowledgeBases.filter(item => item.id !== id);
      setKnowledgeBases(remaining);
      if (activeKbRef.current === id) selectKb(remaining[0]?.id || null);
    } catch (requestError) {
      if (isUncertainMutationError(requestError)) {
        setBaseMutation({ kind: 'delete', state: 'needs-verification', id, name: activeKb?.name });
        setError(t('删除结果尚未确认，请先核对删除结果。'));
      } else setError(requestError.message);
    }
    finally { actionLock.current = false; setBaseBusy(false); }
  }

  async function verifyBaseMutation() {
    if (!baseMutation || baseBusy) return;
    const request = ++baseVerification.current;
    setBaseBusy(true); setError('');
    try {
      const listed = await endpoints.knowledgeBases();
      if (!validBases(listed)) throw new Error('Invalid knowledge base list');
      if (request !== baseVerification.current) return;
      setKnowledgeBases(listed, { refresh: false });
      if (baseMutation.kind === 'create') {
        const match = listed.find(item => item.name === baseMutation.draft.name
          && (item.description == null || item.description === baseMutation.draft.description));
        if (match) {
          selectKb(match.id); setForm({ name: '', description: '' }); setDialogOpen(false); setBaseMutation(null);
          setNotice(t('已核实资料库已创建。'));
        } else setBaseMutation(current => ({ ...current, state: 'verified-absent' }));
      } else if (!listed.some(item => item.id === baseMutation.id)) {
        selectKb(listed[0]?.id || null); setBaseMutation(null); setNotice(t('已核实资料库已删除。'));
      } else setBaseMutation(current => ({ ...current, state: 'verified-present' }));
    } catch {
      if (request === baseVerification.current) {
        setBaseMutation(current => ({ ...current, state: 'verification-failed' }));
        setError(t('资料库核对失败，请重试。'));
      }
    } finally { if (request === baseVerification.current) setBaseBusy(false); }
  }

  async function deleteDocument(document) {
    if (!window.confirm(t("删除“{0}”及其检索片段？", [document.fileName]))) return;
    await withDocument(document, async () => {
      setError("");
      await endpoints.deleteDocument(document.id);
      setDocuments((current) => current.map((item) => item.id === document.id ? { ...item, status: "deleting" } : item));
      setNotice(t('删除任务已提交，最终结果请查看任务中心。'));
    });
  }

  async function reparseDocument(document) {
    await withDocument(document, async () => {
      setError("");
      await endpoints.reparseDocument(document.id);
      setDocuments((current) => current.map((item) => item.id === document.id ? { ...item, status: "parsing", errorMessage: null, chunkCount: 0 } : item));
      setNotice(t('解析任务已提交，最终结果请查看任务中心。'));
    });
  }

  async function repairIndex(document) {
    await withDocument(document, async () => {
      setError('');
      await endpoints.repairDocumentIndex(document.id);
      setDocuments(current => current.map(item => item.id === document.id ? { ...item, status: 'index_repairing' } : item));
      setNotice(t('修复任务已提交，查看任务中心'));
    });
  }

  async function replaceDocument(file) {
    if (!file || !replacingDocument) return;
    await withDocument(replacingDocument, async () => {
      setError("");
      const updated = await endpoints.replaceDocument(replacingDocument.id, file);
      setDocuments((current) => current.map((item) => item.id === updated.id ? updated : item));
    });
      setReplacingDocument(null);
      if (replaceRef.current) replaceRef.current.value = "";
  }

  function showVersions(document) {
    if (documentsUnavailable) return;
    setVersionDialog({ document });
  }

  async function restoreVersion(version) {
    if (!versionDialog || !window.confirm(t("恢复到 v{0} 并重新建立索引？", [version.version_number]))) return;
    await withDocument(versionDialog.document, async () => {
      const updated = await endpoints.restoreDocumentVersion(versionDialog.document.id, version.version_number);
      setDocuments((current) => current.map((item) => item.id === updated.id ? updated : item));
      setVersionDialog(null);
    });
  }

  const visibleDocuments = useMemo(() => documents.filter(item =>
    item.fileName.toLowerCase().includes(query.toLowerCase()) &&
    (fileType === 'all' || item.fileName.split('.').at(-1).toLowerCase() === fileType) &&
    (statusFilter === 'all' || item.status === statusFilter)), [documents, query, fileType, statusFilter]);
  async function bulk(action) {
    if (bulkLock.current || documentsUnavailable) return;
    bulkLock.current = true; setBulkBusy(true); setError('');
    const selected = documents.filter(item => selectedIds.includes(item.id) && !['deleting', 'parsing', 'index_repairing'].includes(item.status));
    const failures = []; let accepted = 0;
    try {
      for (const document of selected) {
        if (documentLocks.current.has(document.id)) { failures.push(t("{0}: 正在执行其他操作", [document.fileName])); continue; }
        documentLocks.current.add(document.id);
        try {
          await (action === 'delete' ? endpoints.deleteDocument(document.id) : endpoints.reparseDocument(document.id));
          accepted++;
          setSelectedIds(ids => ids.filter(id => id !== document.id));
          setDocuments(items => items.map(item => item.id === document.id ? { ...item, status: action === 'delete' ? 'deleting' : 'parsing' } : item));
        } catch (e) { failures.push(`${document.fileName}: ${e.message}`); }
        finally { documentLocks.current.delete(document.id); }
      }
      setNotice(t("已提交 {0} 项，失败 {1} 项。失败项保留选中，可重试。", [fmt.integer(accepted), fmt.integer(failures.length)]));
      if (failures.length) setError(failures.join(' · '));
    } finally { bulkLock.current = false; setBulkBusy(false); }
  }
  const readyCount = documents.filter((item) => ['ready', 'partial', 'index_pending', 'index_repairing'].includes(item.status)).length;
  const chunkCount = documents.reduce(
    (sum, item) => sum + (item.chunkCount || 0),
    0,
  );

  const previewDocument = detail === false ? null : documents.find(item => item.id === detail?.id) || (window.innerWidth >= 1280 ? visibleDocuments[0] : null);
  return {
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
  }
}
