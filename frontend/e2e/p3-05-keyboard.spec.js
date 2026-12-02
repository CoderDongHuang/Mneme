import { Buffer } from 'node:buffer'
import { expect, test } from '@playwright/test'

const ok = data => ({ status: 200, contentType: 'application/json', body: JSON.stringify({ code: 200, data }) })

test.beforeEach(async ({ page }) => {
  await page.addInitScript(() => {
    localStorage.setItem('mneme_auth', JSON.stringify({ userId: 1, username: 'tester', nickname: '测试用户' }))
    window.EventSource = class { addEventListener() {} close() {} }
  })
  await page.route('**/api/v1/**', route => {
    const path = new URL(route.request().url()).pathname
    const fixtures = {
      '/api/v1/profile': { userId: 1, username: 'tester', nickname: '测试用户', email: null, emailVerified: false, role: 'admin', hasAvatar: false },
      '/api/v1/workspace/tasks': [],
      '/api/v1/workspace/operations': [],
      '/api/v1/sessions': [],
      '/api/v1/knowledge/base/list': [{ id: 1, name: '键盘验收资料库' }],
      '/api/v1/privacy': { providers: ['DeepSeek'], sending_scope: ['检索片段'], cloud_allowed: true, trace_days: 30, trace_max_days: 30, offline_embeddings: true },
      '/api/v1/settings/preferences': { language: 'zh-CN', timezone: 'Asia/Shanghai', theme: 'light', notifications: true },
      '/api/v1/settings/models': { provider: 'deepseek', model: 'deepseek-chat', enabled: false, hasKey: false, keyMask: '', baseUrl: 'https://api.deepseek.com/v1' },
      '/api/v1/health/config': { status: 'available', storage: { backend: 'local' } },
      '/api/v1/admin/recovery/site': { configured: false, archives: [], jobs: [] },
      '/api/v1/admin/recovery': { runs: [] },
    }
    return route.fulfill(ok(fixtures[path] ?? []))
  })
})

test('个人恢复向导可键盘选择归档、预览并进入确认步骤', async ({ page }) => {
  await page.route('**/api/v1/workspace/import/archive/preview', route => route.fulfill(ok({
    sha256: 'a'.repeat(64), bytes: 12, version: 1, created_at: '2026-12-01T12:00:00Z',
    encrypted: false, compatible: true, scope: 'all', counts: { knowledge_bases: 1 },
    missing_files: 0, same_name_libraries: [], mode: 'additive', overwritten: 0,
  })))
  await page.route('**/api/v1/workspace/import/archive', route => route.fulfill(ok({
    status: 'imported', message: '归档恢复完成', workspace: { status: 'imported', version: 1, counts: { knowledge_bases: 1 } },
    original_files: 'restored',
    documents: { restored: 1, skipped: 0 },
  })))
  await page.goto('/recovery')

  const wizard = page.getByRole('region', { name: '个人恢复向导', exact: true })
  const archive = wizard.getByLabel('个人归档 ZIP（最多 50 MiB）')
  await archive.focus()
  const chooserPromise = page.waitForEvent('filechooser')
  await page.keyboard.press('Enter')
  await (await chooserPromise).setFiles({ name: 'personal.zip', mimeType: 'application/zip', buffer: Buffer.from('test archive') })
  await expect(wizard.getByRole('button', { name: '验证清单与文件完整性', exact: true })).toBeEnabled()

  const validate = wizard.getByRole('button', { name: '验证清单与文件完整性', exact: true })
  await validate.focus()
  await page.keyboard.press('Enter')
  const previewHeading = wizard.getByRole('heading', { name: '恢复预览', exact: true })
  await expect(previewHeading).toBeFocused()

  const continueButton = wizard.getByRole('button', { name: '继续确认', exact: true })
  await continueButton.focus()
  await page.keyboard.press('Enter')
  const confirmation = wizard.getByLabel('输入 RESTORE MY DATA 确认新增副本')
  await expect(confirmation).toBeFocused()
  await confirmation.fill('RESTORE MY DATA')
  const execute = wizard.getByRole('button', { name: '执行个人恢复', exact: true })
  await expect(execute).toBeEnabled()
  await execute.focus()
  await page.keyboard.press('Enter')
  const resultHeading = wizard.getByRole('heading', { name: '恢复结果', exact: true })
  await expect(resultHeading).toBeFocused()
  await expect(wizard.getByRole('status')).toContainText('归档恢复完成')
})

test('复习卡翻面保留键盘焦点并向辅助技术报告展开状态', async ({ page }) => {
  await page.route('**/api/v1/workspace/reviews', route => route.fulfill(ok([{
    id: 12, prompt: '键盘问题', answer: '键盘答案', due_at: '2000-01-01T00:00:00Z', review_count: 0,
  }])))
  await page.route('**/api/v1/workspace/plans', route => route.fulfill(ok([])))
  await page.goto('/review')

  const flip = page.locator('.flip-button')
  await expect(flip).toHaveAccessibleName('查看答案')
  await expect(flip).toBeEnabled()
  await flip.focus()
  await page.keyboard.press('Space')

  await expect(page.locator('.answer-panel')).toContainText('键盘答案')
  await expect(flip).toBeFocused()
  await expect(flip).toHaveAttribute('aria-expanded', 'true')
  await expect(flip).toHaveAccessibleName('隐藏答案')
  await page.keyboard.press('Space')
  await expect(page.locator('.answer-panel')).toBeHidden()
  await expect(flip).toHaveAttribute('aria-expanded', 'false')
  await expect(flip).toHaveAccessibleName('查看答案')
})

test('测验提交后键盘焦点到达可读结果', async ({ page }) => {
  const question = { type: 'short', prompt: '键盘提交题目', answer: '键盘结果', evidence: '原文依据' }
  await page.route('**/api/v1/workspace/quizzes', route => route.fulfill(ok([{
    id: 7, title: '键盘验收测验', questions_json: [question],
  }])))
  await page.route('**/api/v1/workspace/quizzes/7/draft', route => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON()
      return route.fulfill(ok({ answers_json: body.answers, current_question: body.current_question }))
    }
    return route.fulfill(ok({ answers_json: [], current_question: 0 }))
  })
  await page.route('**/api/v1/workspace/quizzes/7/attempts', route => route.fulfill(ok([])))
  await page.route('**/api/v1/workspace/quizzes/7/submit', route => route.fulfill(ok({
    score: 100, raw_score: 100, feedback: [{ correct: true, expected: '键盘结果', evidence: '原文依据' }],
  })))
  let reportBody
  await page.route('**/api/v1/workspace/quizzes/7/reports', route => {
    reportBody = route.request().postDataJSON()
    return route.fulfill(ok({ status: 'recorded' }))
  })
  await page.goto('/quiz')

  await page.getByRole('button', { name: /键盘验收测验/ }).focus()
  await page.keyboard.press('Enter')
  const answer = page.getByRole('textbox', { name: '你的答案', exact: true })
  await expect(answer).toBeVisible()
  await answer.fill('键盘结果')
  await expect(page.getByRole('status')).toContainText('草稿已保存')

  const submit = page.getByRole('button', { name: '提交测验（已答 1 题）', exact: true })
  await submit.focus()
  await page.keyboard.press('Space')
  const result = page.getByText(/本次原始得分 100/)
  await expect(result).toBeVisible()
  await expect(result).toBeFocused()

  const reportTrigger = page.getByRole('button', { name: '报告题目问题', exact: true })
  await reportTrigger.focus()
  await page.keyboard.press('Enter')
  const reportDialog = page.getByRole('dialog', { name: '报告题目问题', exact: true })
  const reason = reportDialog.getByRole('textbox', { name: '问题说明', exact: true })
  await expect(reportDialog.getByRole('button', { name: '关闭 / Close', exact: true })).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(reportDialog).toHaveCount(0)
  await expect(reportTrigger).toBeFocused()

  await page.keyboard.press('Enter')
  await page.keyboard.press('Tab')
  await expect(reason).toBeFocused()
  await reason.fill('题目表述需要澄清')
  await page.keyboard.press('Tab')
  await page.keyboard.press('Enter')
  await expect(reportDialog).toHaveCount(0)
  await expect.poll(() => reportBody).toEqual({ question: 0, reason: '题目表述需要澄清' })
  await expect(reportTrigger).toBeFocused()
  await expect(page.getByRole('status').filter({ hasText: '问题已记录，感谢反馈' })).toBeVisible()
})

test('头像上传按钮可键盘打开文件选择并播报完成状态', async ({ page }) => {
  await page.route('**/api/v1/profile/avatar', route => {
    if (route.request().method() !== 'POST') return route.fulfill({ status: 200, contentType: 'image/png', body: Buffer.from('') })
    return route.fulfill(ok({ userId: 1, username: 'tester', nickname: '测试用户', email: null, emailVerified: false, role: 'admin', hasAvatar: true }))
  })
  await page.goto('/profile')

  const changeAvatar = page.getByRole('button', { name: '更换头像', exact: true })
  await changeAvatar.focus()
  const chooserPromise = page.waitForEvent('filechooser')
  await page.keyboard.press('Enter')
  await (await chooserPromise).setFiles({ name: 'avatar.png', mimeType: 'image/png', buffer: Buffer.from('image') })
  await expect(page.getByRole('status').filter({ hasText: '头像已更新' })).toBeVisible()
  await expect(changeAvatar).toBeFocused()
})

test('危险操作确认支持键盘取消、重新打开和确认', async ({ page }) => {
  let deletions = 0
  await page.route('**/api/v1/profile/account', route => {
    deletions++
    return route.fulfill(ok({ operation_id: 'keyboard-delete-test', status: 'queued' }))
  })
  await page.route('**/api/v1/auth/logout', route => route.fulfill(ok(null)))
  page.on('dialog', dialog => dialog.accept())
  await page.goto('/privacy')

  const trigger = page.getByRole('button', { name: '删除我的账号', exact: true })
  await trigger.focus()
  await page.keyboard.press('Enter')
  const dialog = page.getByRole('dialog', { name: '删除账号及全部关联数据', exact: true })
  const confirmation = dialog.getByRole('textbox', { name: '确认文字 / Confirmation', exact: true })
  await expect(dialog.getByRole('button', { name: '关闭 / Close', exact: true })).toBeFocused()
  const confirm = dialog.getByRole('button', { name: '删除我的账号', exact: true })
  await expect(confirm).toBeDisabled()
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(trigger).toBeFocused()
  expect(deletions).toBe(0)

  await page.keyboard.press('Enter')
  await page.keyboard.press('Tab')
  await expect(confirmation).toBeFocused()
  await confirmation.fill('DELETE MY ACCOUNT')
  await page.keyboard.press('Tab')
  await page.keyboard.press('Tab')
  await expect(confirm).toBeFocused()
  await page.keyboard.press('Enter')
  await expect.poll(() => deletions).toBe(1)
  await expect(dialog).toHaveCount(0)
})
