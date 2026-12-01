import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { api, createTraceparent, downloadWorkspaceArchive, endpoints, openNotificationStream, streamChat } from './client'
import citationExamples from '../../../contracts/chat-source.examples.json'
import resultCases from '../../../contracts/gateway-result.cases.json'
import resultSchema from '../../../contracts/gateway-result.schema.json'
import { matchesSchema } from './schemaContract'

describe('api client', () => {
  beforeEach(() => {
    vi.stubGlobal('crypto', { getRandomValues: (values) => values.fill(7) })
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })
  it('creates valid W3C trace context for gateway propagation', () => {
    expect(createTraceparent()).toMatch(/^00-[0-9a-f]{32}-[0-9a-f]{16}-01$/)
  })
  it.each([
    null,
    { document: { id: 7 }, extension: 'txt', content: 'private', parse_report: null },
    { document: { id: 8 }, extension: 'txt', content: 'private', parse_report: {} },
    { document: { id: 7 }, extension: 'txt', content: 'private', parse_report: { pages: [null] } },
    { document: { id: 7 }, extension: 'txt', content: 'private', parse_report: { pages: [{ page: 1, blocks: [{ content: {} }] }] } },
    { document: { id: 7 }, extension: 'txt', content: 'private', parse_report: { chunks: [{ content: [] }] } },
  ])('rejects malformed or mismatched document preview without leaking content: %#', async data => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({ code: 200, data }) }))
    await expect(endpoints.documentPreview(7)).rejects.toMatchObject({ message: '文档预览格式无效，请重试或重新解析' })
  })
  it('passes cancellation to personal preview and import without changing multipart contract', async () => {
    const preview = {
      sha256: 'a'.repeat(64), bytes: 3, version: 2, created_at: '2026-11-30T10:00:00Z', encrypted: false,
      compatible: true, scope: 'knowledge', counts: { documents: 1 }, missing_files: 0,
      same_name_libraries: [], mode: 'additive', overwritten: 0,
    }
    const receipt = {
      status: 'imported', workspace: { status: 'imported', version: 2, counts: { documents: 1 } },
      original_files: 'restored', documents: { restored: 1, skipped: 0 }, message: 'done',
    }
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => ({ code: 200, data: preview }) })
      .mockResolvedValueOnce({ ok: true, status: 200, json: async () => ({ code: 200, data: receipt }) }))
    const controller = new AbortController(), file = new File(['zip'], 'archive.zip')
    await expect(endpoints.previewArchive(file, 'knowledge', { signal: controller.signal })).resolves.toEqual(preview)
    await expect(endpoints.importArchive(file, 'knowledge', 'a'.repeat(64), { signal: controller.signal })).resolves.toEqual(receipt)
    for (const [, options] of fetch.mock.calls) {
      expect(options.signal).toBe(controller.signal)
      expect(options.body.get('archive')).toBe(file)
      expect(options.body.get('scope')).toBe('knowledge')
      expect(options.headers['Content-Type']).toBeUndefined()
    }
    expect(fetch.mock.calls[1][1].body.get('sha256')).toBe('a'.repeat(64))
  })
  it.each([
    ['/api/v1/workspace/import/archive/preview', endpoints.previewArchive, ['knowledge']],
    ['/api/v1/workspace/import/archive', endpoints.importArchive, ['knowledge', 'a'.repeat(64)]],
  ])('rejects an invalid HTTP 200 archive receipt from %s', async (path, endpoint, args) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true, status: 200, json: async () => ({ code: 200, data: {} }),
    }))
    await expect(endpoint(new File(['zip'], 'archive.zip'), ...args)).rejects.toMatchObject({
      status: 200, payload: { code: 'INVALID_API_RESPONSE' },
    })
  })
  it('never starts a download after an aborted body read, even if fetch ignores cancellation', async () => {
    const controller = new AbortController(), click = vi.spyOn(HTMLAnchorElement.prototype, 'click')
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, blob: async () => {
      controller.abort(); return new Blob(['archive'])
    } }))
    try {
      await expect(downloadWorkspaceArchive({ signal: controller.signal })).rejects.toMatchObject({ name: 'AbortError' })
      expect(fetch.mock.calls[0][1].signal).toBe(controller.signal)
      expect(click).not.toHaveBeenCalled()
    } finally { click.mockRestore() }
  })
  it('passes an independent abort signal and receipt id with multipart uploads', async () => {
    const controller = new AbortController()
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => ({
      code: 200,
      data: { id: 7, kbId: 3, fileName: 'sample.txt', status: 'queued' },
    }) }))
    const file = new File(['sample'], 'sample.txt')
    await endpoints.uploadDocument(3, file, { signal: controller.signal, requestId: 'test-request' })
    const [url, options] = fetch.mock.calls[0]
    expect(url).toBe('/api/v1/knowledge/document/upload')
    expect(options.signal).toBe(controller.signal)
    expect(options.body.get('requestId')).toBe('test-request')
    expect(options.body.get('file').name).toBe('sample.txt')
    expect(options.headers['Content-Type']).toBeUndefined()
  })
  it('unwraps the gateway result envelope', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ code: 200, message: 'success', data: { id: 7 } }),
    }))
    await expect(api('/example')).resolves.toEqual({ id: 7 })
    expect(fetch).toHaveBeenCalledWith('/api/v1/example', expect.objectContaining({
      headers: expect.objectContaining({ traceparent: expect.stringMatching(/^00-/) }),
    }))
  })

  it.each([
    ['analytics', () => endpoints.analytics(30)],
    ['analytics feedback save', () => endpoints.saveAnalyticsFeedback({ message_id: 7, outcome: 'helpful', citation_rating: 'correct', reason: 'none', note: '' })],
    ['analytics feedback delete', () => endpoints.deleteAnalyticsFeedback(7)],
    ['privacy policy', () => endpoints.privacyPolicy()],
    ['privacy policy save', () => endpoints.savePrivacyPolicy({ cloud_allowed: false, trace_days: 7 })],
    ['trace deletion', () => endpoints.deleteTraces('DELETE TRACES')],
    ['audit log', () => endpoints.adminAudit('admin-token')],
    ['operations snapshot', () => endpoints.adminOperations('admin-token')],
    ['infrastructure diagnostic', () => endpoints.checkInfrastructure('mysql', 'admin-token')],
    ['recovery drill history', () => endpoints.recoveryDrillHistory('admin-token')],
    ['recovery drill evidence', () => endpoints.recoveryDrillEvidence(9, 'admin-token')],
    ['recovery drill submission', () => endpoints.submitRecoveryDrill('ISOLATED DRILL', 'admin-token')],
    ['site recovery history', () => endpoints.siteRecoveryHistory('admin-token')],
    ['site recovery preview', () => endpoints.previewSiteRecovery({ archive: 'backup.tar.gz' }, 'admin-token')],
    ['site recovery submission', () => endpoints.submitSiteRecovery({ action: 'backup' }, 'admin-token')],
  ])('rejects malformed HTTP 200 data for %s', async (_name, request) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true, status: 200, json: async () => ({ code: 200, data: {} }),
    }))
    await expect(request()).rejects.toMatchObject({ status: 200 })
    if (fetch.mock.calls[0][0].includes('/admin/')) {
      expect(fetch.mock.calls[0][1].headers['X-Admin-Token']).toBe('admin-token')
    }
  })

  it('validates review, quiz, and task payloads at the API boundary', async () => {
    const payload = data => ({ ok: true, status: 200, json: async () => ({ code: 200, data }) })
    const validReview = { id: 1, prompt: 'Prompt', answer: 'Answer', due_at: '2026-11-30T00:00:00Z', review_count: 0 }
    const validPlan = { id: 2, title: 'Plan', goal: 'Goal' }
    const validQuiz = { id: 3, title: 'Quiz', questions_json: '[]' }

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([validPlan])))
    await expect(endpoints.plans()).resolves.toEqual([validPlan])
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ ...validPlan, id: 0 })))
    await expect(endpoints.createPlan({ title: 'Plan', goal: 'Goal' })).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([validReview])))
    await expect(endpoints.reviews()).resolves.toEqual([validReview])
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ ...validReview, due_at: 'invalid' }])))
    await expect(endpoints.reviews()).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([validQuiz])))
    await expect(endpoints.quizzes()).resolves.toEqual([validQuiz])
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ ...validQuiz, questions_json: '{' }])))
    await expect(endpoints.quizzes()).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })
  })

  it('validates quiz draft, attempt, report, and submission responses', async () => {
    const payload = data => ({ ok: true, status: 200, json: async () => ({ code: 200, data }) })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ answers_json: '["answer"]', current_question: 1 })))
    await expect(endpoints.quizDraft(3)).resolves.toMatchObject({ current_question: 1 })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ answers_json: '[]', current_question: -1 })))
    await expect(endpoints.quizDraft(3)).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ answers_json: '[{}]', current_question: 0 })))
    await expect(endpoints.saveQuizDraft(3, { answers: ['answer'], current_question: 0 }))
      .rejects.toMatchObject({ message: '草稿保存回执无法确认，请重试保存', payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ id: 4, answers_json: '[]', score: 80, feedback_json: '[]', created_at: '2026-11-30T00:00:00Z' }])))
    await expect(endpoints.quizAttempts(3)).resolves.toHaveLength(1)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ id: 4, answers_json: '[]', score: 120, feedback_json: '[]', created_at: '2026-11-30T00:00:00Z' }])))
    await expect(endpoints.quizAttempts(3)).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ status: 'recorded' })))
    await expect(endpoints.reportQuestion(3, { question: 0, reason: 'unclear' })).resolves.toEqual({ status: 'recorded' })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ status: 'failed' })))
    await expect(endpoints.reportQuestion(3, { question: 0, reason: 'unclear' })).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ score: 80, feedback: [] })))
    await expect(endpoints.submitQuiz(3, [], 'request-123')).resolves.toEqual({ score: 80, feedback: [] })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ score: 101, feedback: [] })))
    await expect(endpoints.submitQuiz(3, [], 'request-123')).rejects.toMatchObject({
      message: '测验提交回执无法确认，请重试确认提交。', payload: { code: 'INVALID_API_RESPONSE' },
    })
  })

  it('validates task lists, operation history, and action receipts', async () => {
    const payload = data => ({ ok: true, status: 200, json: async () => ({ code: 200, data }) })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ task_id: 'task-1', task_type: 'parse', status: 'queued' }])))
    await expect(endpoints.tasks()).resolves.toHaveLength(1)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ task_id: '', task_type: 'parse', status: 'queued' }])))
    await expect(endpoints.tasks()).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ operation_id: 'operation-1', step: 'parse', status: 'running' }])))
    await expect(endpoints.operations()).resolves.toHaveLength(1)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ task_id: 'task-1', status: 'invalid' })))
    await expect(endpoints.cancelTask('task-1')).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })
  })

  it('validates concrete workspace metrics, branches, and retrieval responses', async () => {
    const payload = data => ({ ok: true, status: 200, json: async () => ({ code: 200, data }) })
    const metrics = {
      plans: { total: 1, completed: 1, completion_rate: 1 },
      reviews: { total: 1, reviewed: 1, due: 0, average_interval_days: 2 },
      quizzes: { total: 1, attempts: 1, average_score: 90 },
      mistakes: { cards_created: 0, conversion_rate_proxy: 0, pending_weak_points: 0 },
      learning_effect: { observations: 0, signal: 'observed_outcome', status: 'insufficient_data' },
      history: [],
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload(metrics)))
    await expect(endpoints.metrics()).resolves.toEqual(metrics)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ ...metrics, history: [{ snapshot_date: '2026-11-30', review_due: -1 }] })))
    await expect(endpoints.metrics()).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    const branch = { id: 3, source_session_id: 8, branch_session_id: 9, label: 'Alternative' }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([branch])))
    await expect(endpoints.branches()).resolves.toEqual([branch])
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload([{ ...branch, source_session_id: 0 }])))
    await expect(endpoints.branches()).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })

    const retrieval = { query: 'learning', chunks: [{ content: 'evidence', metadata: {}, score: 0.8 }] }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload(retrieval)))
    await expect(endpoints.retrievalDebug(3, 'learning')).resolves.toEqual(retrieval)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(payload({ ...retrieval, chunks: [{ ...retrieval.chunks[0], score: '0.8' }] })))
    await expect(endpoints.retrievalDebug(3, 'learning')).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })
  })

  it.each(resultCases)('validates the shared REST case: $id', async ({ data, valid }) => {
    expect(matchesSchema(resultSchema, data)).toBe(valid)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => data }))
    if (!valid) {
      await expect(api('/example')).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })
    } else if (data.code === 200) {
      await expect(api('/example')).resolves.toEqual(data.data)
    } else {
      await expect(api('/example')).rejects.toMatchObject({ payload: data })
    }
  })

  it.each(['/health', '/health/config', '/health/providers/check'])('keeps the bare JSON health contract at %s', async path => {
    const payload = { status: 'unavailable', configuration: {}, data: null }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => payload }))
    await expect(api(path)).resolves.toEqual(payload)
    await expect(api('/profile')).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })
  })

  it.each([null, [], 'ok', { code: '200', data: null }])('rejects malformed health JSON without treating it as a result: %j', async payload => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => payload }))
    await expect(api('/health/config')).rejects.toMatchObject({ payload: { code: 'INVALID_API_RESPONSE' } })
  })

  it('does not turn a successful HTML proxy response into a successful write', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => { throw new SyntaxError('private proxy body') } }))
    await expect(api('/example', { method: 'POST' })).rejects.toMatchObject({
      status: 200, message: '服务返回的数据格式异常，请刷新核实后再操作', payload: { code: 'INVALID_API_RESPONSE' },
    })
  })

  it('preserves an abort while reading a response body', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => { throw new DOMException('aborted', 'AbortError') } }))
    await expect(api('/profile')).rejects.toMatchObject({ name: 'AbortError' })
  })

  it('rejects unknown schema constraints and unresolved references', () => {
    expect(matchesSchema({ format: 'unknown' }, 'value')).toBe(false)
    expect(matchesSchema({ $ref: '#/$defs/Missing' }, 'value')).toBe(false)
  })

  it('rejects an application-level error envelope', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({ code: 400, message: 'bad request', data: null }),
    }))
    await expect(api('/example')).rejects.toMatchObject({ message: 'bad request' })
  })

  it.each(['/auth/login', '/auth/register'])('explains an empty rate-limit response for %s', async (path) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false,
      status: 429,
      headers: new Headers({ 'Retry-After': '23' }),
      json: async () => { throw new SyntaxError('empty body') },
    }))
    await expect(api(path)).rejects.toMatchObject({ status: 429, message: '请求过于频繁，请在 23 秒后重试' })
  })

  it('explains rate limits without a retry header', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false, status: 429, headers: new Headers(), json: async () => null,
    }))
    await expect(api('/auth/login')).rejects.toMatchObject({ message: '请求过于频繁，请稍后重试' })
  })

  it('explains a non-JSON gateway outage', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false, status: 502, json: async () => { throw new SyntaxError('HTML body') },
    }))
    await expect(api('/auth/login')).rejects.toMatchObject({ status: 502, message: '服务暂时不可用，请稍后重试' })
  })

  it('does not forward structured error details into the UI as a message', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 422, json: async () => ({ detail: [{ input: 'private' }] }) }))
    await expect(api('/profile')).rejects.toMatchObject({ message: '请求失败（HTTP 422），请稍后重试' })
  })

  it.each([null, { message: { private: 'body' } }, { error: { message: ['private'] } }])('rejects a failed stream handshake with a safe message: %j', async payload => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 502, json: async () => payload }))
    await expect(streamChat({}, { onEvent: vi.fn() })).rejects.toMatchObject({ status: 502, message: '无法建立流式连接' })
  })

  it('still signals unauthorized when the HTTP 401 body is not JSON', async () => {
    const listener = vi.fn()
    window.addEventListener('mneme:unauthorized', listener)
    try {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 401, json: async () => { throw new SyntaxError('empty') } }))
      await expect(api('/profile')).rejects.toMatchObject({ status: 401 })
      expect(listener).toHaveBeenCalledOnce()
    } finally { window.removeEventListener('mneme:unauthorized', listener) }
  })

  it('explains a network outage without exposing the browser fetch error', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')))
    await expect(api('/auth/login')).rejects.toMatchObject({
      status: 0,
      message: '无法连接服务，请确认 Mneme 服务已启动后重试',
    })
  })

  it('posts memory restore requests through the workspace API', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true,
      json: async () => ({ code: 200, data: { restored: true } }),
    }))
    await endpoints.restoreMemory('mem_1', 3)
    expect(fetch).toHaveBeenCalledWith('/api/v1/workspace/memories/mem_1/restore', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ version: 3 }),
    }))
  })

  it('dispatches unauthorized when the gateway rejects the session', async () => {
    const listener = vi.fn()
    window.addEventListener('mneme:unauthorized', listener)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => ({ message: 'expired' }),
    }))

    await expect(api('/profile')).rejects.toMatchObject({ status: 401, message: 'expired' })
    expect(listener).toHaveBeenCalledOnce()
    window.removeEventListener('mneme:unauthorized', listener)
  })

  it('parses chunked SSE and flushes a final event without a newline', async () => {
    const encoder = new TextEncoder()
    const chunks = [
      'event: token\ndata: {"content":"你',
      '好"}\n\nevent: done\ndata: {"ok":true}',
    ].map((value) => encoder.encode(value))
    let index = 0
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: true,
      body: { getReader: () => ({ read: async () => index < chunks.length ? { value: chunks[index++], done: false } : { done: true } }) },
    }))
    const events = []

    await streamChat({ message: 'test' }, { onEvent: (name, data) => events.push([name, data]) })

    expect(events).toEqual([
      ['token', { content: '你好' }],
      ['done', { ok: true }],
    ])
  })

  it('preserves every shared citation field and null value across split metadata frames', async () => {
    const body = `event: meta\ndata: ${JSON.stringify({ sources: citationExamples })}\n\nevent: done\ndata: {"ok":true}\n\n`
    const bytes = new TextEncoder().encode(body)
    let index = 0
    const reader = {
      read: async () => index < bytes.length ? { value: bytes.slice(index, ++index), done: false } : { done: true },
      cancel: vi.fn(), releaseLock: vi.fn(),
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, body: { getReader: () => reader } }))
    const onEvent = vi.fn()
    await streamChat({}, { onEvent })
    expect(onEvent).toHaveBeenCalledWith('meta', { sources: citationExamples })
    expect(reader.cancel).toHaveBeenCalledOnce()
    expect(reader.releaseLock).toHaveBeenCalledOnce()
  })

  it('treats an acknowledged stopped event as terminal and cancels the reader', async () => {
    const reader = {
      read: vi.fn().mockResolvedValueOnce({ value: new TextEncoder().encode('event: stopped\ndata: {"code":"USER_STOPPED"}\n\n'), done: false }),
      cancel: vi.fn(), releaseLock: vi.fn(),
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, body: { getReader: () => reader } }))
    await expect(streamChat({}, { onEvent: vi.fn() })).resolves.toEqual({ status: 'stopped' })
    expect(reader.read).toHaveBeenCalledOnce()
    expect(reader.cancel).toHaveBeenCalledOnce()
    expect(reader.releaseLock).toHaveBeenCalledOnce()
  })

  it('reconnects notification SSE with backoff and stops after close', () => {
    vi.useFakeTimers()
    const sources = []
    class FakeEventSource {
      constructor(url, options) {
        this.url = url
        this.options = options
        this.listeners = {}
        this.close = vi.fn()
        sources.push(this)
      }
      addEventListener(name, listener) { this.listeners[name] = listener }
    }
    const onEvent = vi.fn()
    const controller = openNotificationStream(onEvent, {
      EventSourceClass: FakeEventSource,
      baseDelayMs: 100,
      maxDelayMs: 1_000,
    })

    sources[0].onerror()
    expect(onEvent).toHaveBeenCalledWith(null)
    expect(sources[0].close).toHaveBeenCalledOnce()
    vi.advanceTimersByTime(99)
    expect(sources).toHaveLength(1)
    vi.advanceTimersByTime(1)
    expect(sources).toHaveLength(2)
    const notification = { id: 1, event_type: 'task', severity: 'info', task_id: 'task_1', status: 'completed' }
    sources[1].listeners.task({ data: JSON.stringify(notification) })
    expect(onEvent).toHaveBeenLastCalledWith(notification)
    sources[1].listeners.task({ data: '{"task_id":7}' })
    expect(onEvent).toHaveBeenCalledTimes(2)
    sources[1].onerror()
    controller.close()
    vi.runAllTimers()
    expect(sources).toHaveLength(2)
  })

  it('preserves cancellation for callers instead of showing a connection error', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new DOMException('aborted', 'AbortError')))
    await expect(api('/sessions')).rejects.toMatchObject({ name: 'AbortError' })
  })

  it.each([
    ['event: token\ndata: {"content":"partial"}\n\n', '连接已中断'],
    ['event: error\ndata: {"message":"模型不可用"}\n\n', '模型不可用'],
    ['event: token\ndata: {"content":"partial"}\n\nevent: error\ndata: {"message":"输出失败"}\n\nevent: done\ndata: {"ok":true}\n\n', '输出失败'],
  ])('rejects incomplete or failed streams: %s', async (body, message) => {
    const reader = {
      read: vi.fn().mockResolvedValueOnce({ value: new TextEncoder().encode(body), done: false }).mockResolvedValue({ done: true }),
      cancel: vi.fn(), releaseLock: vi.fn(),
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, body: { getReader: () => reader } }))
    await expect(streamChat({}, { onEvent: vi.fn() })).rejects.toThrow(message)
    expect(reader.cancel).toHaveBeenCalledOnce()
    expect(reader.releaseLock).toHaveBeenCalledOnce()
  })

  it('parses CRLF, comments and multiline event data', async () => {
    const reader = {
      read: vi.fn().mockResolvedValueOnce({ value: new TextEncoder().encode(': heartbeat\r\nevent: token\r\ndata: {\r\ndata: "content":"你好"}\r\n\r\nevent: done\r\ndata: {"ok":true}\r\n\r\n'), done: false }),
      cancel: vi.fn(), releaseLock: vi.fn(),
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, body: { getReader: () => reader } }))
    const onEvent = vi.fn()
    await streamChat({}, { onEvent })
    expect(onEvent).toHaveBeenCalledWith('token', { content: '你好' })
    expect(onEvent).toHaveBeenCalledWith('done', { ok: true })
  })
})
