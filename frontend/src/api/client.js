import { validChatEvent } from './chatStreamContract'
import { matchesSchema } from './schemaContract'
import resultSchema from '../../../contracts/gateway-result.schema.json'
import profileContract from '../../../contracts/profile.schema.json'
import sessionContract from '../../../contracts/chat-session.schema.json'
import knowledgeBaseContract from '../../../contracts/knowledge-base.schema.json'
import { validDocumentPreview } from '../features/knowledge/previewValidation'
import { validAnalyticsSummary, validFeedbackRequest, validFeedbackReceipt } from '../features/analytics/analyticsValidation'
import {
  validManagedMemoryList,
  validManagedMemoryMutation,
  validMemoryOperation,
  validMemoryRead,
  validMemoryRestore,
  validMemoryVersions,
  validPendingMemoryList,
} from './memoryContract'
import {
  validArchiveReceipt,
  validArchivePreview,
  validArchiveImportReceipt,
  validAuthResponse,
  validAuditLogList,
  validChatStopReceipt,
  validBranchComparison,
  validBranchList,
  validBranch,
  validKnowledgeActionReceipt,
  validKnowledgeDocument,
  validKnowledgeDocumentList,
  validKnowledgeDocumentVersions,
  validNotificationList,
  validNotificationEvent,
  validNotificationReadyEvent,
  validPrivacyPolicy,
  validPrivacyPolicyRequest,
  validPasswordResetReceipt,
  validTraceDeletionReceipt,
  validRecoveryDrillHistory,
  validRecoveryDrillEvidence,
  validAcceptedReceipt,
  validSiteRecoveryHistory,
  validSiteRecoveryPreview,
  validSiteRecoveryJob,
  validOperationsSnapshot,
  validInfrastructureDiagnostic,
  validMetricHistory,
  validMetrics,
  validRetrievalDebug,
  validTags,
} from './restAuxContract'
import { t } from '../i18n'
import {
  validAttemptsTransport,
  validDraftTransport,
  validQuiz,
  validQuizzes,
  validReportReceipt,
  validSubmissionTransport,
} from '../features/quiz/quizValidation'
import { validPlan, validPlans, validReview, validReviews } from '../features/review/reviewValidation'
import { validOperations, validTaskActionReceipt, validTasks } from '../features/tasks/taskValidation'
import { validProfile, validAuthSessions, validEmailReceipt } from '../features/profile/profileValidation'
import { validPreferences } from '../features/settings/preferencesValidation'
import { validHealth, validModelSettings, validPersonalProbe, validProviders } from '../features/settings/settingsValidation'
import { validSessions, validBases, validKnowledgeBase } from './collectionValidation'

const API_BASE = '/api/v1'

export class ApiError extends Error {
  constructor(message, status, payload) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.payload = payload
  }
}

function randomHex(bytes) {
  const values = new Uint8Array(bytes)
  crypto.getRandomValues(values)
  return Array.from(values, (value) => value.toString(16).padStart(2, '0')).join('')
}

export function createTraceparent() {
  return `00-${randomHex(16)}-${randomHex(8)}-01`
}

function authHeaders(extra = {}) {
  return { traceparent: createTraceparent(), ...extra }
}

const rawJsonPaths = new Set(['/health', '/health/config', '/health/providers/check'])
const record = value => value !== null && typeof value === 'object' && !Array.isArray(value)

function errorMessage(payload, fallback) {
  return [payload?.message, payload?.detail, payload?.error?.message]
    .find(value => typeof value === 'string' && value.trim()) || fallback
}

function responseError(response, payload) {
  return new ApiError(errorMessage(payload, httpErrorMessage(response)), response.status, payload)
}

function requireContract(value, validator, message = '服务返回的数据格式异常，请刷新核实后再操作') {
  if (!validator(value)) throw new ApiError(message, 200, { code: 'INVALID_API_RESPONSE' })
  return value
}

const validVoidReceipt = value => matchesSchema(profileContract.$defs.VoidReceipt, value, profileContract.$defs)

async function parseResponse(response, path) {
  if (response.status === 401) window.dispatchEvent(new Event('mneme:unauthorized'))
  let payload
  try { payload = await response.json() } catch (error) {
    if (error?.name === 'AbortError') throw error
    if (!response.ok) throw responseError(response, null)
    throw new ApiError('服务返回的数据格式异常，请刷新核实后再操作', response.status, { code: 'INVALID_API_RESPONSE' })
  }
  if (!response.ok) throw responseError(response, payload)
  if (matchesSchema(resultSchema, payload)) {
    if (payload.code !== 200) {
      if (payload.code === 401) window.dispatchEvent(new Event('mneme:unauthorized'))
      throw responseError(response, payload)
    }
    // null is a successful void result, not a signal to return the envelope.
    return payload.data
  }
  // Health probes intentionally return bare objects. Keep this exception tied
  // to their routes, never to a caller-controlled "skip validation" option.
  if (rawJsonPaths.has(path.split('?')[0]) && record(payload) && !Object.hasOwn(payload, 'code')) return payload
  throw new ApiError('服务返回的数据格式异常，请刷新核实后再操作', response.status, { code: 'INVALID_API_RESPONSE' })
}

function httpErrorMessage(response) {
  if (response.status === 429) {
    const retryAfter = response.headers?.get('Retry-After')
    const seconds = Number(retryAfter)
    return retryAfter && Number.isInteger(seconds) && seconds > 0
      ? `请求过于频繁，请在 ${seconds} 秒后重试`
      : '请求过于频繁，请稍后重试'
  }
  if ([502, 503, 504].includes(response.status)) return '服务暂时不可用，请稍后重试'
  return `请求失败（HTTP ${response.status}），请稍后重试`
}

export async function api(path, options = {}) {
  const isForm = options.body instanceof FormData
  let response
  try {
    response = await fetch(`${API_BASE}${path}`, {
      ...options,
      credentials: 'include',
      headers: authHeaders({
        ...(!isForm && options.body ? { 'Content-Type': 'application/json' } : {}),
        ...options.headers,
      }),
    })
  } catch (error) {
    if (error?.name === 'AbortError') throw error
    throw new ApiError('无法连接服务，请确认 Mneme 服务已启动后重试', 0, { cause: error?.message })
  }
  return parseResponse(response, path)
}

export async function streamChat(payload, { signal, onEvent }) {
  const response = await fetch(`${API_BASE}/chat/stream`, {
    method: 'POST',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify(payload),
    signal,
    credentials: 'include',
  })
  if (!response.ok || !response.body) {
    const error = await response.json().catch(() => ({}))
    if (response.status === 401) window.dispatchEvent(new Event('mneme:unauthorized'))
    throw new ApiError(errorMessage(error, '无法建立流式连接'), response.status, error)
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let eventName = 'message'
  let dataLines = []
  let completed = false
  let terminalStatus = 'completed'
  const dispatch = () => {
    if (!dataLines.length) { eventName = 'message'; return }
    const raw = dataLines.join('\n')
    dataLines = []
    const name = eventName
    eventName = 'message'
    let data
    try { data = JSON.parse(raw) } catch { throw new ApiError('回答流格式异常，请重试', 200, { code: 'INVALID_CHAT_EVENT' }) }
    if (!validChatEvent(name, data)) throw new ApiError('回答流格式异常，请重试', 200, { code: 'INVALID_CHAT_EVENT' })
    onEvent(name, data)
    if (name === 'error') throw new ApiError(data.message || '回答生成失败', 200, data)
    if (name === 'done') completed = true
    if (name === 'stopped') { completed = true; terminalStatus = 'stopped' }
  }
  const consumeLine = (line) => {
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

export const endpoints = {
  stopChat: async (body) => requireContract(await api('/chat/stop', { method: 'POST', body: JSON.stringify(body) }), validChatStopReceipt),
  preferences: async () => requireContract(await api('/settings/preferences'), validPreferences),
  savePreferences: async (body) => requireContract(await api('/settings/preferences', { method: 'PUT', body: JSON.stringify(body) }), validPreferences),
  modelSettings: async (options) => requireContract(await api('/settings/models', options), validModelSettings, t('模型配置响应格式不正确')),
  saveModelSettings: async (body, options) => requireContract(await api('/settings/models', { ...options, method: 'PUT', body: JSON.stringify(body) }), validModelSettings, t('模型配置响应格式不正确')),
  testModelSettings: async (body, options) => requireContract(await api('/settings/models/test', { ...options, method: 'POST', body: JSON.stringify(body) }), validPersonalProbe),
  /** @returns {Promise<import('./generated/profile').AuthSessionList>} */
  authSessions: async () => requireContract(await api('/profile/sessions'), validAuthSessions),
  revokeAuthSession: async (id) => requireContract(await api(`/profile/sessions/${encodeURIComponent(id)}`, { method: 'DELETE' }), validVoidReceipt),
  quizDraft: async (id, options) => requireContract(await api(`/workspace/quizzes/${id}/draft`, options), validDraftTransport),
  saveQuizDraft: async (id, body) => requireContract(await api(`/workspace/quizzes/${id}/draft`, { method: 'PUT', body: JSON.stringify(body) }), validDraftTransport, '草稿保存回执无法确认，请重试保存'),
  quizAttempts: async (id, options) => requireContract(await api(`/workspace/quizzes/${id}/attempts`, options), validAttemptsTransport),
  reportQuestion: async (id, body) => requireContract(await api(`/workspace/quizzes/${id}/reports`, { method: 'POST', body: JSON.stringify(body) }), validReportReceipt),
  login: async (body) => requireContract(await api('/auth/login', { method: 'POST', body: JSON.stringify(body) }), validAuthResponse),
  register: async (body) => requireContract(await api('/auth/register', { method: 'POST', body: JSON.stringify(body) }), validAuthResponse),
  logout: async () => requireContract(await api('/auth/logout', { method: 'POST' }), validVoidReceipt),
  resetPassword: async (body) => requireContract(await api('/auth/reset-password', { method: 'POST', body: JSON.stringify(body) }), validVoidReceipt),
  requestPasswordReset: async (body) => requireContract(await api('/auth/password-reset/request', { method: 'POST', body: JSON.stringify(body) }), validPasswordResetReceipt),
  confirmPasswordReset: async (body) => requireContract(await api('/auth/password-reset/confirm', { method: 'POST', body: JSON.stringify(body) }), validVoidReceipt),
  /** @returns {Promise<import('./generated/profile').Profile>} */
  profile: async (options) => requireContract(await api('/profile', options), validProfile, '个人资料响应格式不正确'),
  updateProfile: async (body, options) => requireContract(await api('/profile', { ...options, method: 'PATCH', body: JSON.stringify(body) }), validProfile),
  requestEmailVerification: async (email, options) => requireContract(await api('/profile/email-verification/request', { ...options, method: 'POST', body: JSON.stringify({ email }) }), validEmailReceipt),
  confirmEmailVerification: async (token, options) => requireContract(await api('/profile/email-verification/confirm', { ...options, method: 'POST', body: JSON.stringify({ token }) }), validProfile),
  changePassword: async (body, options) => requireContract(await api('/profile/password', { ...options, method: 'POST', body: JSON.stringify(body) }), validVoidReceipt),
  deleteAccount: async () => requireContract(await api('/profile/account', { method: 'DELETE' }), value => matchesSchema(profileContract.$defs.AccountDeletionReceipt, value, profileContract.$defs)),
  uploadAvatar: (file, options) => {
    const form = new FormData()
    form.append('file', file)
    return api('/profile/avatar', { ...options, method: 'POST', body: form }).then(value => requireContract(value, validProfile))
  },
  avatarUrl: () => `${API_BASE}/profile/avatar`,
  /** @returns {Promise<import('./generated/chat-session').ChatSessionList>} */
  sessions: async options => requireContract(await api('/sessions', options), validSessions),
  /** @returns {Promise<import('./generated/chat-session').ChatSession>} */
  createSession: async (title = '新对话') => requireContract(await api('/sessions', { method: 'POST', body: JSON.stringify({ title }) }), value => matchesSchema(sessionContract.$defs.ChatSession, value, sessionContract.$defs)),
  /** @returns {Promise<import('./generated/chat-session').ChatHistory>} */
  sessionMessages: async (id) => requireContract(await api(`/sessions/${id}/messages`), value => matchesSchema(sessionContract.$defs.ChatHistory, value, sessionContract.$defs)),
  /** @returns {Promise<import('./generated/chat-session').ChatSessionDeletionReceipt>} */
  deleteSession: async (id) => requireContract(await api(`/sessions/${id}`, { method: 'DELETE' }), value => matchesSchema(sessionContract.$defs.ChatSessionDeletionReceipt, value, sessionContract.$defs)),
  /** @returns {Promise<import('./generated/chat-session').ChatSession>} */
  renameSession: async (id, title) => requireContract(await api(`/sessions/${id}`, { method: 'PATCH', body: JSON.stringify({ title }) }), value => matchesSchema(sessionContract.$defs.ChatSession, value, sessionContract.$defs)),
  knowledgeBases: async (options) => requireContract(await api('/knowledge/base/list', options), validBases),
  createKnowledgeBase: async (body) => requireContract(await api('/knowledge/base', { method: 'POST', body: JSON.stringify(body) }), validKnowledgeBase),
  deleteKnowledgeBase: async (id) => requireContract(await api(`/knowledge/base/${id}`, { method: 'DELETE' }), value => matchesSchema(knowledgeBaseContract.$defs.KnowledgeBaseDeletionReceipt, value, knowledgeBaseContract.$defs)),
  documents: async (kbId, options) => requireContract(await api(`/knowledge/base/${kbId}/documents`, options), validKnowledgeDocumentList),
  documentStatus: async (id) => requireContract(await api(`/knowledge/document/${id}/status`), validKnowledgeDocument),
  deleteDocument: async (id) => requireContract(await api(`/knowledge/document/${id}`, { method: 'DELETE' }), validKnowledgeActionReceipt),
  reparseDocument: async (id) => requireContract(await api(`/knowledge/document/${id}/reparse`, { method: 'POST' }), validKnowledgeActionReceipt),
  repairDocumentIndex: async (id) => requireContract(await api(`/knowledge/document/${id}/repair-index`, { method: 'POST' }), validKnowledgeActionReceipt),
  documentVersions: async (id, options) => requireContract(await api(`/knowledge/document/${id}/versions`, options), validKnowledgeDocumentVersions),
  restoreDocumentVersion: async (id, version) => requireContract(await api(`/knowledge/document/${id}/versions/${version}/restore`, { method: 'POST' }), validKnowledgeDocument),
  replaceDocument: (id, file) => {
    const form = new FormData()
    form.append('file', file)
    return api(`/knowledge/document/${id}/replace`, { method: 'POST', body: form }).then(value => requireContract(value, validKnowledgeDocument))
  },
  uploadDocument: (kbId, file, { signal, requestId } = {}) => {
    const form = new FormData()
    form.append('kbId', kbId)
    form.append('file', file)
    if (requestId) form.append('requestId', requestId)
    return api('/knowledge/document/upload', { method: 'POST', body: form, signal }).then(value => requireContract(value, validKnowledgeDocument))
  },
  cancelUpload: async (kbId, requestId) => requireContract(await api(`/knowledge/document/uploads/${encodeURIComponent(requestId)}/cancel?kbId=${encodeURIComponent(kbId)}`, { method: 'POST' }), validKnowledgeActionReceipt),
  memory: async () => requireContract(await api('/memory'), validMemoryRead),
  pendingMemories: async (options) => requireContract(await api('/memory/pending', options), validPendingMemoryList),
  writeMemory: async (body) => requireContract(await api('/memory/write', { method: 'POST', body: JSON.stringify(body) }), validMemoryOperation),
  confirmMemory: async (body) => requireContract(await api('/memory/confirm', { method: 'POST', body: JSON.stringify(body) }), validMemoryOperation),
  documentPreview: async (id, sha256) => {
    const preview = await api(`/workspace/documents/${id}/preview${sha256 ? `?sha256=${encodeURIComponent(sha256)}` : ''}`)
    if (!validDocumentPreview(preview, id, sha256)) throw new ApiError(t('文档预览格式无效，请重试或重新解析'), 200, { code: 'INVALID_DOCUMENT_PREVIEW' })
    return preview
  },
  documentTags: async (id) => requireContract(await api(`/workspace/documents/${id}/tags`), validTags),
  setDocumentTags: async (id, tags) => requireContract(await api(`/workspace/documents/${id}/tags`, { method: 'PUT', body: JSON.stringify(tags) }), validTags),
  tasks: async ({ signal } = {}) => requireContract(await api('/workspace/tasks', { signal }), validTasks),
  operations: async ({ signal } = {}) => requireContract(await api('/workspace/operations?limit=200', { signal }), validOperations),
  cancelTask: async (id, { signal } = {}) => requireContract(await api(`/workspace/tasks/${encodeURIComponent(id)}/cancel`, { method: 'POST', signal }), validTaskActionReceipt),
  retryTask: async (id, { signal } = {}) => requireContract(await api(`/workspace/tasks/${encodeURIComponent(id)}/retry`, { method: 'POST', signal }), validTaskActionReceipt),
  retrievalDebug: (kbId, query, topK = 6, filters = {}) => {
    const params = new URLSearchParams({ kbId, query, topK })
    ;(filters.selected_document_ids || []).forEach(id => params.append('documentIds', id))
    ;(filters.tags || []).forEach(tag => params.append('tags', tag))
    if (filters.date_from) params.set('dateFrom', filters.date_from)
    if (filters.date_to) params.set('dateTo', filters.date_to)
    return api(`/workspace/retrieval/debug?${params}`).then(value => requireContract(value, validRetrievalDebug))
  },
  plans: async (options) => requireContract(await api('/workspace/plans', options), validPlans),
  metrics: async () => requireContract(await api('/workspace/metrics'), validMetrics),
  metricHistory: async (days = 30) => requireContract(await api(`/workspace/metrics/history?days=${days}`), validMetricHistory),
  analytics: async (days, options) => {
    const result = await api(`/analytics?days=${encodeURIComponent(days)}`, options)
    if (!validAnalyticsSummary(result, days)) throw new ApiError(t('学习分析响应异常，请重试。'), 200, { code: 'INVALID_ANALYTICS_RESPONSE' })
    return result
  },
  saveAnalyticsFeedback: async (body, options) => {
    if (!validFeedbackRequest(body)) throw new ApiError(t('学习反馈请求格式无效。'), 0, { code: 'INVALID_ANALYTICS_REQUEST' })
    const receipt = await api('/analytics/feedback', { ...options, method: 'PUT', body: JSON.stringify(body) })
    if (!validFeedbackReceipt(receipt, 'saved')) throw new ApiError(t('反馈操作回执异常，请刷新核实后重试。'), 200, { code: 'INVALID_ANALYTICS_RECEIPT' })
    return receipt
  },
  deleteAnalyticsFeedback: async (id, options) => {
    const receipt = await api(`/analytics/feedback/${encodeURIComponent(id)}`, { ...options, method: 'DELETE' })
    if (!validFeedbackReceipt(receipt, 'deleted')) throw new ApiError(t('反馈操作回执异常，请刷新核实后重试。'), 200, { code: 'INVALID_ANALYTICS_RECEIPT' })
    return receipt
  },
  privacyPolicy: async (options) => requireContract(await api('/privacy', options), validPrivacyPolicy),
  savePrivacyPolicy: async (body, options) => {
    if (!validPrivacyPolicyRequest(body)) throw new ApiError(t('隐私策略请求格式无效。'), 0, { code: 'INVALID_PRIVACY_REQUEST' })
    return requireContract(await api('/privacy', { ...options, method: 'PUT', body: JSON.stringify(body) }), validPrivacyPolicy)
  },
  deleteTraces: async (confirmation, options) => requireContract(
    await api(`/privacy/traces?confirmation=${encodeURIComponent(confirmation)}`, { ...options, method: 'DELETE' }),
    validTraceDeletionReceipt,
  ),
  adminAudit: async (token, options = {}) => requireContract(await api('/admin/audit', {
    ...options, headers: { ...options.headers, 'X-Admin-Token': token },
  }), validAuditLogList, '运维响应格式不正确，请重试。'),
  adminOperations: async (token, options = {}) => requireContract(await api('/admin/operations', {
    ...options, headers: { ...options.headers, 'X-Admin-Token': token },
  }), validOperationsSnapshot, '运维响应格式不正确，请重试。'),
  checkInfrastructure: async (component, token, options = {}) => requireContract(await api(`/admin/operations/check/${encodeURIComponent(component)}`, {
    ...options, method: 'POST', headers: { ...options.headers, 'X-Admin-Token': token },
  }), validInfrastructureDiagnostic, '诊断响应格式不正确，请重试。'),
  recoveryDrillHistory: async (token, options = {}) => requireContract(await api('/admin/recovery', {
    ...options, headers: { ...options.headers, 'X-Admin-Token': token },
  }), validRecoveryDrillHistory, '恢复演练响应格式不正确，请重试。'),
  recoveryDrillEvidence: async (id, token, options = {}) => requireContract(await api(`/admin/recovery/${encodeURIComponent(id)}`, {
    ...options, headers: { ...options.headers, 'X-Admin-Token': token },
  }), value => validRecoveryDrillEvidence(value) && value.run.id === Number(id), '恢复演练响应格式不正确，请重试。'),
  submitRecoveryDrill: async (confirmation, token, options = {}) => requireContract(await api('/admin/recovery', {
    ...options, method: 'POST', headers: { ...options.headers, 'X-Admin-Token': token }, body: JSON.stringify({ confirmation }),
  }), validAcceptedReceipt, '恢复演练响应格式不正确，请重试。'),
  siteRecoveryHistory: async (token, options = {}) => requireContract(await api('/admin/recovery/site', {
    ...options, headers: { ...options.headers, 'X-Admin-Token': token },
  }), validSiteRecoveryHistory, '整站恢复响应格式不正确，请重试。'),
  previewSiteRecovery: async (body, token, options = {}) => requireContract(await api('/admin/recovery/site/preview', {
    ...options, method: 'POST', headers: { ...options.headers, 'X-Admin-Token': token }, body: JSON.stringify(body),
  }), value => validSiteRecoveryPreview(value) && value.name === body.archive, '整站恢复响应格式不正确，请重试。'),
  submitSiteRecovery: async (body, token, options = {}) => requireContract(await api('/admin/recovery/site/jobs', {
    ...options, method: 'POST', headers: { ...options.headers, 'X-Admin-Token': token }, body: JSON.stringify(body),
  }), value => validSiteRecoveryJob(value) && value.action === body.action
    && (body.action !== 'restore' || value.archive === body.archive), '整站恢复响应格式不正确，请重试。'),
  createPlan: async (body) => requireContract(await api('/workspace/plans', { method: 'POST', body: JSON.stringify(body) }), validPlan),
  reviews: async (options) => requireContract(await api('/workspace/reviews', options), validReviews),
  reviewCard: async (id, rating) => requireContract(await api(`/workspace/reviews/${id}`, { method: 'POST', body: JSON.stringify({ rating }) }), validReview),
  quizzes: async options => requireContract(await api('/workspace/quizzes', options), validQuizzes),
  generateQuiz: async (body) => requireContract(await api('/workspace/quizzes/generate', { method: 'POST', body: JSON.stringify(body) }), validQuiz),
  submitQuiz: async (id, answers, requestId) => requireContract(await api(`/workspace/quizzes/${id}/submit`, { method: 'POST', body: JSON.stringify({ answers, request_id: requestId }) }), validSubmissionTransport, '测验提交回执无法确认，请重试确认提交。'),
  managedMemories: async (options) => requireContract(await api('/workspace/memories', options), validManagedMemoryList),
  updateManagedMemory: async (id, body) => requireContract(await api(`/workspace/memories/${id}`, { method: 'PATCH', body: JSON.stringify(body) }), validManagedMemoryMutation),
  deleteManagedMemory: async (id) => requireContract(await api(`/workspace/memories/${id}`, { method: 'DELETE' }), validManagedMemoryMutation),
  memoryVersions: async (id, options) => requireContract(await api(`/workspace/memories/${id}/versions`, options), validMemoryVersions),
  restoreMemory: async (id, version) => requireContract(await api(`/workspace/memories/${id}/restore`, { method: 'POST', body: JSON.stringify({ version }) }), validMemoryRestore),
  branches: async () => requireContract(await api('/workspace/branches'), validBranchList),
  healthConfig: async (options) => requireContract(await api('/health/config', options), validHealth),
  checkProviders: async () => requireContract(await api('/health/providers/check', { method: 'POST' }), validProviders),
  notifications: async (options) => requireContract(await api('/notifications', options), validNotificationList),
  createBranch: async (body) => requireContract(await api('/workspace/branches', { method: 'POST', body: JSON.stringify(body) }), validBranch),
  compareBranch: async (id) => requireContract(await api(`/workspace/branches/${id}/compare`), validBranchComparison),
  importData: async (body) => requireContract(await api('/workspace/import', { method: 'POST', body: JSON.stringify(body) }), validArchiveReceipt),
  previewArchive: (file, scope = 'all', options = {}) => {
    const form = new FormData()
    form.append('archive', file)
    form.append('scope', scope)
    return api('/workspace/import/archive/preview', { method: 'POST', body: form, signal: options.signal }).then(value => requireContract(value, validArchivePreview))
  },
  importArchive: (file, scope = 'all', sha256, options = {}) => {
    const form = new FormData()
    form.append('archive', file)
    form.append('scope', scope)
    if (sha256) form.append('sha256', sha256)
    return api('/workspace/import/archive', { method: 'POST', body: form, signal: options.signal }).then(value => requireContract(value, validArchiveImportReceipt))
  },
}

export function openNotificationStream(onEvent, options = {}) {
  const EventSourceClass = options.EventSourceClass || EventSource
  const schedule = options.setTimeout || globalThis.setTimeout
  const cancel = options.clearTimeout || globalThis.clearTimeout
  const baseDelayMs = options.baseDelayMs ?? 1_000
  const maxDelayMs = options.maxDelayMs ?? 30_000
  let source = null
  let reconnectTimer = null
  let reconnectAttempt = 0
  let closed = false

  const connect = () => {
    if (closed) return
    source = new EventSourceClass(`${API_BASE}/notifications/stream`, { withCredentials: true })
    source.onopen = () => { reconnectAttempt = 0 }
    source.addEventListener('task', (event) => {
      try {
        const data = JSON.parse(event.data)
        if (!validNotificationEvent(data)) return
        reconnectAttempt = 0
        onEvent(data)
      } catch { /* ignore malformed server events */ }
    })
    source.addEventListener('ready', (event) => {
      try {
        validNotificationReadyEvent(JSON.parse(event.data))
      } catch { /* the connection handshake has no application callback */ }
    })
    source.onerror = () => {
      source?.close()
      source = null
      onEvent(null)
      if (closed || reconnectTimer !== null) return
      const delay = Math.min(maxDelayMs, baseDelayMs * (2 ** reconnectAttempt))
      reconnectAttempt += 1
      reconnectTimer = schedule(() => {
        reconnectTimer = null
        connect()
      }, delay)
    }
  }

  connect()
  return {
    close() {
      closed = true
      source?.close()
      source = null
      if (reconnectTimer !== null) cancel(reconnectTimer)
      reconnectTimer = null
    },
  }
}

export async function downloadWorkspaceExport() {
  const response = await fetch(`${API_BASE}/workspace/export`, { credentials: 'include' })
  if (!response.ok) throw new ApiError('导出失败', response.status)
  const blob = await response.blob()
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = 'mneme-export.json'
  anchor.click()
  URL.revokeObjectURL(url)
}

export async function downloadWorkspaceArchive({ signal } = {}) {
  const response = await fetch(`${API_BASE}/workspace/export/archive`, { credentials: 'include', signal })
  if (!response.ok) throw new ApiError('归档导出失败', response.status)
  const blob = await response.blob()
  signal?.throwIfAborted()
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = 'mneme-workspace.zip'
  anchor.click()
  URL.revokeObjectURL(url)
  return { bytes: blob.size }
}

export function documentFileUrl(id, page, sha256) {
  const anchor = page ? `#page=${encodeURIComponent(page)}` : ''
  return `${API_BASE}/workspace/documents/${encodeURIComponent(id)}/file${sha256 ? `?sha256=${encodeURIComponent(sha256)}` : ''}${anchor}`
}
