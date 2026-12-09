import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import KnowledgePage from './KnowledgePage'
import { endpoints, openNotificationStream } from '../api/client'

vi.mock('../state/AuthContext', () => ({ useAuth: () => ({ session: { userId: 1 } }) }))
vi.mock('../api/client', () => ({ endpoints: {
  knowledgeBases: vi.fn(), documents: vi.fn(), notifications: vi.fn(), createKnowledgeBase: vi.fn(),
  deleteKnowledgeBase: vi.fn(), deleteDocument: vi.fn(), documentVersions: vi.fn(), restoreDocumentVersion: vi.fn(),
}, openNotificationStream: vi.fn(() => ({ close() {} })) }))
beforeEach(() => {
  vi.resetAllMocks(); localStorage.clear()
  openNotificationStream.mockReturnValue({ close() {} })
  endpoints.knowledgeBases.mockResolvedValue([{ id: 1, name: '资料 A' }, { id: 2, name: '资料 B' }])
  endpoints.documents.mockResolvedValue([])
  endpoints.notifications.mockResolvedValue([])
  vi.spyOn(window, 'confirm').mockReturnValue(true)
})
test('creation failure preserves the form and allows retry', async () => {
  endpoints.createKnowledgeBase.mockRejectedValueOnce(new Error('创建失败')).mockResolvedValue({ id: 3, name: '我的笔记' })
  render(<KnowledgePage />)
  fireEvent.click(await screen.findByRole('button', { name: '新建资料库' }))
  fireEvent.change(screen.getByPlaceholderText('例如：机器学习基础'), { target: { value: '我的笔记' } })
  fireEvent.click(screen.getByRole('button', { name: '创建资料库' }))
  await waitFor(() => expect(endpoints.createKnowledgeBase).toHaveBeenCalledTimes(1))
  expect(screen.getByPlaceholderText('例如：机器学习基础')).toHaveValue('我的笔记')
  await waitFor(() => expect(screen.getByRole('button', { name: '创建资料库' })).toBeEnabled())
  fireEvent.click(screen.getByRole('button', { name: '创建资料库' }))
  await waitFor(() => expect(screen.queryByRole('button', { name: '创建资料库' })).not.toBeInTheDocument())
})

test('damaged creation receipt locks the form until a list GET confirms the result', async () => {
  endpoints.createKnowledgeBase.mockResolvedValueOnce(null)
  endpoints.knowledgeBases.mockResolvedValueOnce([{ id: 1, name: '资料 A' }, { id: 2, name: '资料 B' }])
    .mockResolvedValueOnce([{ id: 1, name: '资料 A' }, { id: 2, name: '资料 B' }, { id: 3, name: '我的笔记' }])
  render(<KnowledgePage />)
  fireEvent.click(await screen.findByRole('button', { name: '新建资料库' }))
  fireEvent.change(screen.getByPlaceholderText('例如：机器学习基础'), { target: { value: '我的笔记' } })
  fireEvent.click(screen.getByRole('button', { name: '创建资料库' }))
  const dialog = await screen.findByRole('dialog', { name: '新建资料库' })
  expect(await within(dialog).findByRole('alert')).toHaveTextContent('创建结果尚未确认')
  expect(within(dialog).getByPlaceholderText('例如：机器学习基础')).toBeDisabled()
  fireEvent.click(within(dialog).getByRole('button', { name: '核对资料库' }))
  await waitFor(() => expect(screen.getByRole('option', { name: '我的笔记' })).toBeInTheDocument())
  expect(endpoints.createKnowledgeBase).toHaveBeenCalledTimes(1)
  expect(endpoints.knowledgeBases).toHaveBeenCalledTimes(2)
})

test('damaged deletion receipt verifies disappearance with one list GET and no repeated DELETE', async () => {
  endpoints.deleteKnowledgeBase.mockResolvedValueOnce(null)
  endpoints.knowledgeBases.mockResolvedValueOnce([{ id: 1, name: '资料 A' }, { id: 2, name: '资料 B' }])
    .mockResolvedValueOnce([{ id: 2, name: '资料 B' }])
  render(<KnowledgePage />)
  await waitFor(() => expect(screen.getByRole('button', { name: '删除资料库' })).toBeEnabled())
  fireEvent.click(screen.getByRole('button', { name: '删除资料库' }))
  await waitFor(() => expect(endpoints.deleteKnowledgeBase).toHaveBeenCalledTimes(1))
  expect(await screen.findByText(/删除结果尚未确认/)).toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: '核对删除结果' }))
  await waitFor(() => expect(screen.queryByRole('option', { name: '资料 A' })).not.toBeInTheDocument())
  expect(endpoints.deleteKnowledgeBase).toHaveBeenCalledTimes(1)
  expect(endpoints.knowledgeBases).toHaveBeenCalledTimes(2)
})

test.each([null, { versions: [] }])('invalid document versions stay in the dialog with a read retry (%j)', async data => {
  endpoints.documents.mockResolvedValue([{ id: 7, fileName: 'qa.txt', status: 'ready' }])
  endpoints.documentVersions.mockResolvedValueOnce(data).mockResolvedValueOnce([])
  render(<KnowledgePage />)
  await screen.findByRole('button', { name: 'qa.txt' })
  fireEvent.click(screen.getByRole('button', { name: '版本历史' }))
  const dialog = await screen.findByRole('dialog', { name: '版本历史' })
  expect(await within(dialog).findByRole('alert')).toHaveTextContent('文档版本加载失败，请重试。')
  expect(within(dialog).queryByText('暂无历史版本。')).not.toBeInTheDocument()
  fireEvent.click(within(dialog).getByRole('button', { name: '重试 / Retry' }))
  await within(dialog).findByText('暂无历史版本。')
  expect(endpoints.documentVersions).toHaveBeenCalledTimes(2)
  expect(endpoints.deleteDocument).not.toHaveBeenCalled()
  expect(endpoints.restoreDocumentVersion).not.toHaveBeenCalled()
})

test.each(['close', 'library switch', 'unmount'])('pending version reads are cancelled on %s', async action => {
  endpoints.documents.mockResolvedValue([{ id: 7, fileName: 'qa.txt', status: 'ready' }])
  let resolve
  endpoints.documentVersions.mockImplementation(() => new Promise(done => { resolve = done }))
  const view = render(<KnowledgePage />)
  await screen.findByRole('button', { name: 'qa.txt' })
  fireEvent.click(screen.getByRole('button', { name: '版本历史' }))
  await waitFor(() => expect(endpoints.documentVersions).toHaveBeenCalledTimes(1))
  const signal = endpoints.documentVersions.mock.calls[0][1].signal
  if (action === 'close') fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: '关闭 / Close' }))
  if (action === 'library switch') fireEvent.change(screen.getByRole('combobox', { name: '资料库' }), { target: { value: '2' } })
  if (action === 'unmount') view.unmount()
  await waitFor(() => expect(signal.aborted).toBe(true))
  await act(async () => resolve([{ version_number: 99, active: false }]))
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
})

test('an old version still restores once through the page entry point', async () => {
  const doc = { id: 7, fileName: 'qa.txt', status: 'ready' }
  endpoints.documents.mockResolvedValue([doc])
  endpoints.documentVersions.mockResolvedValue([{ version_number: 1, active: 0 }])
  endpoints.restoreDocumentVersion.mockResolvedValue({ ...doc, status: 'parsing' })
  render(<KnowledgePage />)
  await screen.findByRole('button', { name: 'qa.txt' })
  fireEvent.click(screen.getByRole('button', { name: '版本历史' }))
  fireEvent.click(await screen.findByRole('button', { name: /v1/ }))
  await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  expect(endpoints.restoreDocumentVersion).toHaveBeenCalledExactlyOnceWith(7, 1)
})
test('old library response is ignored after switching', async () => {
  let resolve
  endpoints.documents.mockImplementation(id => id === 1 ? new Promise(r => { resolve = r }) : Promise.resolve([{ id: 22, fileName: 'B.txt', status: 'ready' }]))
  render(<KnowledgePage />)
  await screen.findByRole('option', { name: '资料 B' })
  await waitFor(() => expect(resolve).toBeTypeOf('function'))
  fireEvent.change(screen.getByRole('combobox', { name: '资料库' }), { target: { value: '2' } })
  await screen.findByRole('button', { name: 'B.txt' })
  await act(async () => resolve([{ id: 11, fileName: 'A.txt', status: 'ready' }]))
  expect(screen.queryByText('A.txt')).not.toBeInTheDocument()
})
test('failed library deletion leaves the library available', async () => {
  endpoints.deleteKnowledgeBase.mockRejectedValue(new Error('删除失败'))
  render(<KnowledgePage />)
  await waitFor(() => expect(screen.getByRole('button', { name: '删除资料库' })).toBeEnabled())
  fireEvent.click(screen.getByRole('button', { name: '删除资料库' }))
  await screen.findByText('删除失败')
  expect(screen.getByRole('option', { name: '资料 A' })).toBeInTheDocument()
})

test('first library failure offers a read retry without claiming no libraries', async () => {
  endpoints.knowledgeBases.mockRejectedValueOnce(new Error('offline'))
  render(<KnowledgePage />)
  const reads = screen.getByRole('region', { name: '资料库读取' })
  await within(reads).findByRole('alert')
  expect(screen.queryByText('建立第一个资料库')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: '新建资料库' })).toBeDisabled()
  fireEvent.click(within(reads).getByRole('button', { name: '重试 / Retry' }))
  await waitFor(() => expect(screen.getByRole('button', { name: '导入资料' })).toBeEnabled())
  expect(endpoints.createKnowledgeBase).not.toHaveBeenCalled()
})

test.each([{ userId: false }, { status: {} }])('invalid library business fields use the existing read recovery (%j)', async fields => {
  endpoints.knowledgeBases.mockResolvedValueOnce([{ id: 1, name: '损坏资料库', ...fields }])
  render(<KnowledgePage />)
  const reads = screen.getByRole('region', { name: '资料库读取' })
  expect(await within(reads).findByRole('alert')).toHaveTextContent('资料库加载失败')
  expect(screen.getByRole('button', { name: '新建资料库' })).toBeDisabled()
  expect(screen.queryByRole('option', { name: '损坏资料库' })).not.toBeInTheDocument()
  fireEvent.click(within(reads).getByRole('button', { name: '重试 / Retry' }))
  await waitFor(() => expect(screen.getByRole('button', { name: '导入资料' })).toBeEnabled())
  expect(endpoints.knowledgeBases).toHaveBeenCalledTimes(2)
  expect(endpoints.createKnowledgeBase).not.toHaveBeenCalled()
  expect(endpoints.deleteKnowledgeBase).not.toHaveBeenCalled()
})

test('first document failure does not claim empty and has independent retry', async () => {
  endpoints.documents.mockRejectedValueOnce(new Error('offline'))
  render(<KnowledgePage />)
  const reads = await screen.findByRole('region', { name: '文档读取' })
  await within(reads).findByRole('alert')
  expect(screen.queryByText('这里还没有资料')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: '导入资料' })).toBeDisabled()
  fireEvent.click(within(reads).getByRole('button', { name: '重试 / Retry' }))
  await screen.findByText('这里还没有资料')
  expect(endpoints.knowledgeBases).toHaveBeenCalledTimes(1)
})

test('filters distinguish no match from an actually empty library', async () => {
  endpoints.documents.mockResolvedValue([{ id: 7, fileName: 'qa.txt', status: 'ready' }])
  render(<KnowledgePage />)
  await screen.findByRole('button', { name: 'qa.txt' })
  fireEvent.change(screen.getByRole('textbox', { name: '筛选文档' }), { target: { value: 'absent' } })
  expect(screen.getByText('没有符合筛选条件的资料')).toBeVisible()
  expect(screen.queryByText('这里还没有资料')).not.toBeInTheDocument()
})

test('a pending refresh keeps filtering the last successful snapshot without enabling writes', async () => {
  endpoints.documents.mockResolvedValueOnce([{ id: 7, fileName: 'qa.txt', status: 'ready' }])
  let resolve
  endpoints.documents.mockImplementationOnce(() => new Promise(done => { resolve = done }))
  render(<KnowledgePage />)
  await screen.findByRole('button', { name: 'qa.txt' })
  act(() => openNotificationStream.mock.calls[0][0]())
  await waitFor(() => expect(resolve).toBeTypeOf('function'))
  expect(screen.getByRole('region', { name: '文档读取' })).toHaveAttribute('aria-busy', 'true')
  fireEvent.change(screen.getByRole('textbox', { name: '筛选文档' }), { target: { value: 'absent' } })
  expect(screen.getByText('没有符合筛选条件的资料')).toBeVisible()
  expect(screen.queryByText('这里还没有资料')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: '导入资料' })).toBeDisabled()
  await act(async () => resolve([]))
  expect(screen.getByText('这里还没有资料')).toBeVisible()
  expect(screen.queryByText('没有符合筛选条件的资料')).not.toBeInTheDocument()
})

test.each(['null', '[]', '{"warnings":{}}', '{"warnings":[null]}', '{"warnings":[{"code":{}}]}', '{"parser_version":{}}'])(
  'an invalid nested parse report does not crash the document list: %s', async parseReport => {
    endpoints.documents.mockResolvedValue([{ id: 7, fileName: 'qa.txt', status: 'ready', parseReport }])
    render(<KnowledgePage />)
    expect(await screen.findByRole('button', { name: 'qa.txt' })).toBeInTheDocument()
    expect(screen.getByText('解析报告格式无效，请重新解析')).toBeInTheDocument()
  })

test('formula cache diagnostics show the formula location and calculation boundary', async () => {
  endpoints.documents.mockResolvedValue([{
    id: 7,
    fileName: 'formula.xlsx',
    status: 'partial',
    parseReport: JSON.stringify({
      parser_version: 'mneme-structured-v5',
      indexed_at: '2026-12-09T00:00:00Z',
      content_sha256: 'sha256',
      formula_calculation: 'cached_values_only',
      formula_count: 2,
      warnings: [{
        page: 0,
        code: 'formula_cache_missing',
        count: 1,
        examples: [{ sheet: 'Metrics', cell: 'D3', formula: '=C3/B3' }],
      }],
    }),
  }])
  render(<KnowledgePage />)
  const documentButton = await screen.findByRole('button', { name: 'formula.xlsx' })
  const row = documentButton.closest('.document-row')
  fireEvent.click(within(row).getByText('···'))
  fireEvent.click(within(row).getByText('解析报告'))

  expect(screen.getByText(/Excel 公式仅展示文件中保存的缓存结果/)).toBeVisible()
  expect(screen.getByText(/公式没有已保存的缓存结果/)).toBeVisible()
  expect(screen.getByText(/Metrics!D3: =C3\/B3/)).toBeVisible()
})


test('PowerPoint unsupported structures show specific parse-report diagnostics', async () => {
  endpoints.documents.mockResolvedValue([{
    id: 7, fileName: 'groups.pptx', status: 'partial',
    parseReport: JSON.stringify({ warnings: [
      { page: 1, code: 'pptx_chart_unsupported' },
      { page: 1, code: 'pptx_smartart_unsupported' },
      { page: 1, code: 'pptx_notes_unsupported' },
      { page: 2, code: 'pptx_group_transform_invalid' },
    ] }),
  }])
  render(<KnowledgePage />)
  const row = (await screen.findByRole('button', { name: 'groups.pptx' })).closest('.document-row')
  fireEvent.click(within(row).getByText('···'))
  fireEvent.click(within(row).getByText('解析报告'))
  expect(screen.getByText(/幻灯片图表需要核对原文/)).toBeVisible()
  expect(screen.getByText(/SmartArt 内容需要核对原文/)).toBeVisible()
  expect(screen.getByText(/演讲者备注未纳入正文/)).toBeVisible()
  expect(screen.getByText(/组合图形坐标无效/)).toBeVisible()
})

test('creation dialog has one heading and keeps its draft after closing and reopening', async () => {
  render(<KnowledgePage />)
  fireEvent.click(await screen.findByRole('button', { name: '新建资料库' }))
  let dialog = screen.getByRole('dialog', { name: '新建资料库' })
  expect(within(dialog).getAllByRole('heading', { name: '新建资料库' })).toHaveLength(1)
  fireEvent.change(within(dialog).getByPlaceholderText('例如：机器学习基础'), { target: { value: '边界回归草稿' } })
  fireEvent.keyDown(dialog, { key: 'Escape' })
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: '新建资料库' }))
  dialog = screen.getByRole('dialog', { name: '新建资料库' })
  expect(within(dialog).getByPlaceholderText('例如：机器学习基础')).toHaveValue('边界回归草稿')
  expect(endpoints.createKnowledgeBase).not.toHaveBeenCalled()
})
