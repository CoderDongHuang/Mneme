import { expect, test } from '@playwright/test'

const ok = (data) => ({ status: 200, contentType: 'application/json', body: JSON.stringify({ code: 200, data }) })

test.beforeEach(async ({ page }) => {
  await page.addInitScript(() => {
    window.EventSource = class {
      addEventListener() {}
      close() {}
    }
  })
  await page.addInitScript(() => localStorage.setItem('mneme_auth', JSON.stringify({ userId: 1, username: 'tester', nickname: '测试用户' })))
  await page.route('**/api/v1/**', route => route.fulfill(ok(new URL(route.request().url()).pathname.endsWith('/preferences') ? { language: 'zh-CN', timezone: 'Asia/Shanghai', theme: 'light', notifications: true } : [])))
  await page.route('**/api/v1/profile', route => route.fulfill(ok({ userId: 1, username: 'tester', nickname: '测试用户', email: 'test@example.com', emailVerified: false, hasAvatar: false })))
  await page.route('**/api/v1/sessions', route => route.fulfill(ok([])))
  await page.route('**/api/v1/knowledge/base/list', route => route.fulfill(ok([{ id: 1, name: '验收资料库' }])))
  await page.route('**/api/v1/knowledge/base/1/documents', route => route.fulfill(ok([])))
})

test('头像进入用户中心并显示资料表单', async ({ page }) => {
  await page.goto('/profile')
  await expect(page.getByRole('heading', { name: '个人资料', exact: true })).toBeVisible()
  await expect(page.getByRole('textbox', { name: '昵称' })).toHaveValue('测试用户')
  await expect(page.getByRole('textbox', { name: '绑定邮箱' })).toHaveValue('test@example.com')
})

test('聊天输入框适配视口并展示资料范围', async ({ page }) => {
  await page.goto('/chat')
  const composer = page.getByRole('textbox', { name: '向忆知提问...' })
  await expect(composer).toBeVisible()
  await expect(page.getByRole('button', { name: '全部资料库', exact: true })).toBeVisible()
  const box = await composer.boundingBox()
  expect(box.width).toBeGreaterThan(page.viewportSize().width < 500 ? 180 : 380)
})

test('文档列表协议异常时仍能提问并看到错误提示', async ({ page }) => {
  await page.route('**/api/v1/knowledge/base/1/documents', route => route.fulfill({
    status: 200, contentType: 'text/html', body: '<html>proxy error</html>',
  }))
  await page.goto('/chat')
  await page.locator('summary').filter({ hasText: '检索范围' }).click()
  await expect(page.getByRole('alert')).toHaveText('服务返回的数据格式异常，请刷新核实后再操作')
  await expect(page.getByRole('textbox', { name: '向忆知提问...' })).toBeVisible()
  await expect(page.getByRole('button', { name: '全部资料库', exact: true })).toBeVisible()
})

test('文档列表数据异常时仍能提问并看到错误提示', async ({ page }) => {
  await page.route('**/api/v1/knowledge/base/1/documents', route => route.fulfill(ok({ documents: [] })))
  await page.goto('/chat')
  await page.locator('summary').filter({ hasText: '检索范围' }).click()
  await expect(page.getByRole('alert')).toHaveText('服务返回的数据格式异常，请刷新核实后再操作')
  await expect(page.getByRole('textbox', { name: '向忆知提问...' })).toBeVisible()
  await expect(page.getByRole('button', { name: '全部资料库', exact: true })).toBeVisible()
})

test('学习画像填满首屏且无横向溢出', async ({ page }) => {
  await page.route('**/api/v1/memory', route => route.fulfill(ok({ preferences: [], weakPoints: [], progress: null })))
  await page.goto('/memory')
  await expect(page.getByRole('heading', { name: '学习记忆' })).toBeVisible()
  const dimensions = await page.evaluate(() => ({ scroll: document.documentElement.scrollWidth, client: document.documentElement.clientWidth, height: document.querySelector('.standard-page')?.getBoundingClientRect().height }))
  expect(dimensions.scroll).toBe(dimensions.client)
  expect(dimensions.height).toBeGreaterThanOrEqual(page.viewportSize().height - 30)
})

test('文档版本历史可查看且当前版本不可重复恢复', async ({ page }) => {
  await page.route('**/api/v1/knowledge/base/1/documents', route => route.fulfill(ok([
    { id: 9, kbId: 1, fileName: 'guide.pdf', status: 'ready', chunkCount: 12, updatedAt: '2026-09-16T10:00:00' },
  ])))
  await page.route('**/api/v1/notifications', route => route.fulfill(ok([])))
  await page.route('**/api/v1/knowledge/document/9/versions', route => route.fulfill(ok([
    { version_number: 2, file_name: 'guide.pdf', sha256: 'abcdef0123456789', active: true, created_at: '2026-09-16T10:00:00' },
    { version_number: 1, file_name: 'guide-old.pdf', sha256: '1234567890abcdef', active: false, created_at: '2026-09-15T10:00:00' },
  ])))
  await page.goto('/knowledge')

  await page.locator('summary[aria-label="文档操作：guide.pdf"]').click()
  await page.getByRole('button', { name: '版本历史', exact: true }).click()

  await expect(page.getByRole('dialog', { name: '版本历史' })).toBeVisible()
  await expect(page.getByRole('dialog').getByRole('heading', { name: 'guide.pdf' })).toBeVisible()
  await expect(page.getByText('v2 · guide.pdf')).toBeVisible()
  await expect(page.getByRole('button', { name: /v2 · guide.pdf/ })).toBeDisabled()
  const dimensions = await page.evaluate(() => ({ scroll: document.documentElement.scrollWidth, client: document.documentElement.clientWidth }))
  expect(dimensions.scroll).toBe(dimensions.client)
})

for (const failure of ['damaged', 'rate-limited']) test(`文档版本 ${failure} 留在弹窗内并仅以 GET 重试`, async ({ page }) => {
  await page.setViewportSize({ width: 760, height: 900 })
  const errors = []
  const requests = []
  page.on('pageerror', error => errors.push(error.message))
  await page.route('**/api/v1/knowledge/base/1/documents', route => route.fulfill(ok([
    { id: 9, kbId: 1, fileName: 'guide.pdf', status: 'ready' },
  ])))
  await page.route('**/api/v1/knowledge/document/9/versions', route => {
    requests.push(route.request().method())
    if (requests.length === 1 && failure === 'rate-limited') return route.fulfill({
      status: 429, headers: { 'Retry-After': '1' }, contentType: 'application/json',
      body: JSON.stringify({ code: 429, message: '请求过于频繁，请在 1 秒后重试' }),
    })
    return route.fulfill(ok(requests.length === 1 ? null : [
      { version_number: 2, file_name: 'guide.pdf', active: 1, sha256: 'abc123' },
      { version_number: 1, active: 0 },
    ]))
  })
  await page.goto('/knowledge')
  await page.locator('summary[aria-label="文档操作：guide.pdf"]').click()
  const trigger = page.getByRole('button', { name: '版本历史', exact: true })
  await trigger.click()
  const dialog = page.getByRole('dialog', { name: '版本历史' })
  await expect(dialog.getByRole('alert')).toContainText('文档版本加载失败，请重试。')
  await expect(dialog.getByText('暂无历史版本。')).toHaveCount(0)
  await dialog.getByRole('button', { name: '重试 / Retry' }).click()
  await expect(dialog.getByRole('button', { name: /v2/ })).toBeDisabled()
  await expect(dialog.getByRole('button', { name: /v1 · guide.pdf/ })).toBeEnabled()
  expect(await dialog.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true)
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(trigger).toBeFocused()
  expect(requests).toEqual(['GET', 'GET'])
  expect(errors).toEqual([])
})

test('资料库创建和删除损坏回执只通过列表核对', async ({ page }) => {
  let bases = [{ id: 1, name: '验收资料库' }]
  let listReads = 0
  await page.route('**/api/v1/knowledge/base/1/documents', route => route.fulfill(ok([])))
  await page.route('**/api/v1/knowledge/base/list', route => {
    listReads += 1
    return route.fulfill(ok(bases))
  })
  await page.route('**/api/v1/knowledge/base', async route => {
    if (route.request().method() === 'POST') {
      bases = [...bases, { id: 2, name: '核对资料库' }]
      return route.fulfill(ok(null))
    }
    return route.continue()
  })
  await page.route('**/api/v1/knowledge/base/2', async route => {
    expect(route.request().method()).toBe('DELETE')
    bases = bases.filter(item => item.id !== 2)
    await route.fulfill(ok(null))
  })
  await page.goto('/knowledge')
  await page.getByRole('button', { name: '新建资料库', exact: true }).click()
  const createDialog = page.getByRole('dialog', { name: '新建资料库' })
  await createDialog.getByPlaceholder('例如：机器学习基础').fill('核对资料库')
  await createDialog.getByRole('button', { name: '创建资料库', exact: true }).click()
  await expect(createDialog.getByText('创建结果尚未确认', { exact: false })).toBeVisible()
  await createDialog.getByRole('button', { name: '核对资料库', exact: true }).click()
  await expect(page.getByRole('combobox', { name: '资料库' })).toHaveValue('2')
  await page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '删除资料库', exact: true }).click()
  await expect(page.getByText('删除结果尚未确认', { exact: false })).toBeVisible()
  await page.getByRole('button', { name: '核对删除结果', exact: true }).click()
  await expect(page.getByRole('combobox', { name: '资料库' })).not.toContainText('核对资料库')
  expect(listReads).toBeGreaterThanOrEqual(3)
})

test('学习分析反馈可保存和删除且空数据不伪造', async ({ page }) => {
  let feedback = []
  await page.route('**/api/v1/analytics?days=*', route => route.fulfill(ok({
    topics: [], daily: [], feedback_summary: [], feedback,
    answers: [{ id: 44, excerpt: '可评价的回答' }], trace_quality: { status: 'unavailable' },
  })))
  await page.route('**/api/v1/analytics/feedback', async route => {
    const body = route.request().postDataJSON()
    expect(body.message_id).toBe(44)
    feedback = [{ ...body, id: 7 }]
    await route.fulfill(ok({ status: 'saved' }))
  })
  await page.route('**/api/v1/analytics/feedback/7', async route => {
    expect(route.request().method()).toBe('DELETE')
    feedback = []
    await route.fulfill(ok({ status: 'deleted' }))
  })
  await page.goto('/analytics')
  await page.getByText('检索质量与回答反馈', { exact: true }).click()
  await expect(page.getByText('Trace 数据源不可用')).toBeVisible()
  await page.getByLabel('回答', { exact: true }).selectOption('44')
  await page.getByLabel('回答评价', { exact: true }).selectOption('refusal')
  await page.getByLabel('原因', { exact: true }).selectOption('no_evidence')
  await page.getByRole('button', { name: '保存反馈' }).click()
  await expect(page.getByText('反馈已保存')).toBeVisible()
  await page.getByTitle('删除反馈 7').click()
  await expect(page.getByText('反馈已删除')).toBeVisible()
  const dimensions = await page.evaluate(() => ({ scroll: document.documentElement.scrollWidth, client: document.documentElement.clientWidth }))
  expect(dimensions.scroll).toBe(dimensions.client)
})
