import { expect, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import fs from 'node:fs'
import process from 'node:process'

test.skip(process.env.MNEME_REAL_E2E !== 'true', '需要实际运行的完整服务')
test.use({ trace: 'off', screenshot: 'off', video: 'off' })

test('独立解析阶段保留多格式、OCR、页码、表格与实际预览', async ({ page }) => {
  test.setTimeout(300_000)
  let account
  async function api(method, path, options = {}) {
    for (let attempt = 0; attempt < 5; attempt++) {
      const response = await page.request[method]('/api/v1' + path, options)
      if (response.status() === 429 && attempt < 4) {
        const seconds = Number(response.headers()['retry-after'])
        expect(seconds > 0 && seconds <= 60).toBe(true)
        await page.waitForTimeout(seconds * 1000 + 250)
        continue
      }
      expect(response.ok(), `${method} ${path}: ${response.status()}`).toBe(true)
      const body = await response.json()
      expect(body.code).toBe(200)
      return body.data
    }
  }
  try {
    const suffix = randomUUID().replaceAll('-', '')
    account = await api('post', '/auth/register', { data: { username: `parserqa_${suffix.slice(0, 12)}`, password: `ParserQA!${suffix}` } })
    await page.addInitScript(value => localStorage.setItem('mneme_auth', JSON.stringify(value)), account)
    const kb = await api('post', '/knowledge/base', { data: { name: 'Parser boundary QA' } })
    let pdf
    for (const extension of ['txt', 'md', 'pdf', 'docx', 'pptx', 'xlsx', 'csv', 'html']) {
      const name = `rag-fixture.${extension}`
      const doc = await api('post', '/knowledge/document/upload', { multipart: {
        kbId: String(kb.id), file: { name, mimeType: 'application/octet-stream', buffer: fs.readFileSync(`../test-fixtures/${name}`) },
      } })
      await expect.poll(async () => (await api('get', `/knowledge/document/${doc.id}/status`)).status,
        { timeout: 90_000, intervals: [1000, 2000] }).toMatch(/^(ready|partial)$/)
      const preview = await api('get', `/workspace/documents/${doc.id}/preview`)
      expect(preview.parse_report.parser_version).toBe('mneme-structured-v7')
      expect(preview.parse_report.chunks.length).toBeGreaterThan(0)
      expect(preview.parse_report.chunks.some(chunk => chunk.content.includes('QZ-7294'))).toBe(true)
      expect(preview.parse_report.pages.every(page => page.page > 0)).toBe(true)
      if (['xlsx', 'csv'].includes(extension)) expect(preview.parse_report.chunks.some(chunk => chunk.type === 'table')).toBe(true)
      if (extension === 'pdf') pdf = doc
    }
    const formulaDocument = await api('post', '/knowledge/document/upload', { multipart: {
      kbId: String(kb.id), file: {
        name: 'formula-cache-missing.xlsx', mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        buffer: fs.readFileSync('../python-agent/evaluation/fixtures/formula-chart.xlsx'),
      },
    } })
    await expect.poll(async () => (await api('get', `/knowledge/document/${formulaDocument.id}/status`)).status,
      { timeout: 90_000, intervals: [1000, 2000] }).toBe('partial')
    const formulaPreview = await api('get', `/workspace/documents/${formulaDocument.id}/preview`)
    expect(formulaPreview.parse_report.formula_calculation).toBe('cached_values_only')
    expect(formulaPreview.parse_report.formula_count).toBe(3)
    expect(formulaPreview.parse_report.warnings).toContainEqual(expect.objectContaining({
      code: 'formula_cache_missing', count: 3,
      examples: expect.arrayContaining([expect.objectContaining({ sheet: 'FormulaChart', cell: 'D2', formula: '=C2/B2' })]),
    }))
    expect(formulaPreview.parse_report.chunks.some(chunk => chunk.content.includes('D2 =C2/B2 [无缓存结果]'))).toBe(true)
    const orderedDocument = await api('post', '/knowledge/document/upload', { multipart: {
      kbId: String(kb.id), file: {
        name: 'docx-body-order.docx', mimeType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        buffer: fs.readFileSync('../test-fixtures/docx-body-order.docx'),
      },
    } })
    await expect.poll(async () => (await api('get', `/knowledge/document/${orderedDocument.id}/status`)).status,
      { timeout: 90_000, intervals: [1000, 2000] }).toBe('ready')
    const orderedPreview = await api('get', `/workspace/documents/${orderedDocument.id}/preview`)
    const orderedContents = [
      'Alpha storage policy', 'Alpha introduction before the limit table.', 'Alpha limit | 17 units',
      'Alpha explanation after the limit table.', 'Alpha exception | 3 units',
      'Cell before nested table\nNested evidence | NEST-8421\nCell after nested table',
      'Beta storage policy', 'Beta introduction before the limit table.', 'Beta limit | 29 units', 'Beta closing paragraph.',
    ]
    expect(orderedPreview.parse_report.chunks.map(chunk => chunk.content)).toEqual(orderedContents)
    expect(orderedPreview.parse_report.pages.flatMap(page => page.blocks).map(block => block.section)).toEqual([
      ...Array(6).fill('Alpha storage policy'), ...Array(4).fill('Beta storage policy'),
    ])
    const retrieval = await api('get', `/workspace/retrieval/debug?kbId=${kb.id}&query=NEST-8421&documentIds=${orderedDocument.id}`)
    const evidence = retrieval.chunks.find(chunk => chunk.content.includes('NEST-8421'))
    expect(evidence.content).toBe(orderedContents[5])
    expect(evidence.metadata.section).toBe('Alpha storage policy')
    expect(evidence.metadata.content_sha256).toMatch(/^[a-f0-9]{64}$/)
    const quiz = await api('post', '/workspace/quizzes/generate', { data: { kb_id: kb.id, topic: 'NEST-8421' } })
    const submission = await api('post', `/workspace/quizzes/${quiz.id}/submit`, { data: { request_id: randomUUID(), answers: [] } })
    const quizEvidence = submission.feedback.find(item => item.evidence.includes('NEST-8421'))
    expect(quizEvidence.evidence).toBe(orderedContents[5])
    expect(quizEvidence.source.section).toBe('Alpha storage policy')
    expect(quizEvidence.source.document_id).toBe(`doc_${orderedDocument.id}`)
    expect(quizEvidence.source.content_sha256).toBe(evidence.metadata.content_sha256)
    const attempts = await api('get', `/workspace/quizzes/${quiz.id}/attempts`)
    expect(JSON.parse(attempts[0].feedback_json)).toEqual(submission.feedback)
    const groupedDocument = await api('post', '/knowledge/document/upload', { multipart: {
      kbId: String(kb.id), file: {
        name: 'pptx-groups.pptx', mimeType: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
        buffer: fs.readFileSync('../test-fixtures/pptx-groups.pptx'),
      },
    } })
    await expect.poll(async () => (await api('get', `/knowledge/document/${groupedDocument.id}/status`)).status,
      { timeout: 90_000, intervals: [1000, 2000] }).toBe('partial')
    const groupedPreview = await api('get', `/workspace/documents/${groupedDocument.id}/preview`)
    expect(groupedPreview.parse_report.chunks.map(chunk => chunk.content)).toEqual([
      'Group coordinate evidence', 'GROUPED-EVIDENCE', 'NESTED-EVIDENCE',
      'Table key | TABLE-8421', 'Second slide', 'SECOND-GROUP',
    ])
    expect(groupedPreview.parse_report.warnings).toEqual([
      { page: 1, code: 'pptx_chart_unsupported' }, { page: 1, code: 'pptx_smartart_unsupported' },
      { page: 1, code: 'pptx_notes_unsupported' },
    ])
    const groupRetrieval = await api('get', `/workspace/retrieval/debug?kbId=${kb.id}&query=TABLE-8421&documentIds=${groupedDocument.id}`)
    const groupEvidence = groupRetrieval.chunks.find(chunk => chunk.content.includes('TABLE-8421'))
    expect(groupEvidence.metadata.page).toBe(1)
    expect(groupEvidence.metadata.visual_page).toBe(1)
    expect(groupEvidence.metadata.section).toBe('Group coordinate evidence')
    expect(groupEvidence.metadata.visual_region).toBe('0.2000,0.4000,0.6000,0.6000')
    const scan = await api('post', '/knowledge/document/upload', { multipart: {
      kbId: String(kb.id), file: { name: 'scanned-acceptance.pdf', mimeType: 'application/pdf', buffer: fs.readFileSync('../test-fixtures/scanned-acceptance.pdf') },
    } })
    await expect.poll(async () => (await api('get', `/knowledge/document/${scan.id}/status`)).status,
      { timeout: 90_000, intervals: [1000, 2000] }).toMatch(/^(ready|partial)$/)
    const scanned = await api('get', `/workspace/documents/${scan.id}/preview`)
    expect(scanned.parse_report.pages[0].text).toContain('SCAN-ALPHA')
    expect(scanned.parse_report.pages[0].ocr_regions.length).toBeGreaterThan(0)
    expect(scanned.parse_report.pages[0].ocr_regions.every(region => region.confidence >= 0 && region.confidence <= 1)).toBe(true)
    const image = await page.request.get(`/api/v1/workspace/documents/${pdf.id}/pages/1`)
    expect(image.ok()).toBe(true)
    expect((await image.body()).subarray(0, 8).toString('hex')).toBe('89504e470d0a1a0a')
    await page.goto(`/workspace?document=${scan.id}`)
    const previewImage = page.getByRole('img', { name: '第 1 页 OCR 区域预览' })
    await expect(previewImage).toBeVisible()
    await expect.poll(() => previewImage.evaluate(img => img.naturalWidth)).toBeGreaterThan(0)
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)).toBe(true)
  } finally {
    if (account) await api('delete', '/profile/account')
  }
})
