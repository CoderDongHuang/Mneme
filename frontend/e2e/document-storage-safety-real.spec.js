import { expect, request, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { Buffer } from 'node:buffer'
import process from 'node:process'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

test.skip(process.env.MNEME_REAL_E2E !== 'true', '需要真实 Gateway、解析服务和 MySQL')
test.use({ trace: 'off', screenshot: 'off', video: 'off' })

test('十次替换恢复旧版后离线留存清理保护引用且可继续上传', async ({ page }, testInfo) => {
  test.setTimeout(300000)
  let account, cleanup, maintenanceWriters
  const projectFilter = process.env.MNEME_E2E_COMPOSE_PROJECT
    ? ['--filter', `label=com.docker.compose.project=${process.env.MNEME_E2E_COMPOSE_PROJECT}`] : []
  const mysql = execFileSync('docker', ['ps', ...projectFilter, '--filter', 'label=com.docker.compose.service=mysql', '--filter', 'label=com.docker.compose.container-number=1', '--format', '{{.ID}}'], { encoding: 'utf8' }).trim()
  expect(mysql).toMatch(/^[a-f0-9]+$/)
  const sql = query => execFileSync('docker', ['exec', '-i', mysql, 'sh', '-c', 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N -B mneme'], { input: query, encoding: 'utf8', timeout: 15000 }).trim()
  async function api(method, path, options = {}, context = page.request) {
    for (let attempt = 0; attempt < 5; attempt++) {
      const response = await context[method]('/api/v1' + path, { ...options, timeout: 45000 })
      if (response.status() === 429 && attempt < 4) {
        const seconds = Number(response.headers()['retry-after'])
        expect(seconds > 0 && seconds <= 60).toBe(true)
        await delay(seconds * 1000 + 250); continue
      }
      expect(response.status(), `${method} ${path}`).toBe(200)
      const body = await response.json(); expect(body.code).toBe(200); return body.data
    }
    throw new Error('Rate limit did not recover')
  }
  try {
    const suffix = randomUUID().replaceAll('-', '')
    account = await api('post', '/auth/register', { data: { username: `storageqa_${suffix.slice(0, 12)}`, password: `Storage!${suffix}` } })
    cleanup = await request.newContext({ baseURL: testInfo.project.use.baseURL, storageState: await page.context().storageState(), timeout: 45000 })
    await page.addInitScript(value => localStorage.setItem('mneme_auth', JSON.stringify(value)), account)
    const kb = await api('post', '/knowledge/base', { data: { name: 'Storage lifecycle QA' } })
    const upload = index => ({ name: `version-${index}.txt`, mimeType: 'text/plain', buffer: Buffer.from(`Storage lifecycle evidence. Version ${index}. Original marker QZ-7294-${index}.`) })
    const document = await api('post', '/knowledge/document/upload', { multipart: { kbId: String(kb.id), file: upload(0) } })
    const ready = () => expect.poll(async () => (await api('get', `/knowledge/document/${document.id}/status`)).status, { timeout: 60000, intervals: [500, 1000] }).toMatch(/^(ready|partial)$/)
    await ready()
    for (let index = 1; index <= 10; index++) {
      await api('post', `/knowledge/document/${document.id}/replace`, { multipart: { file: upload(index) } })
      await ready()
    }
    const versions = await api('get', `/knowledge/document/${document.id}/versions`)
    expect(versions.map(version => version.version_number)).toEqual([11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1])
    expect(versions.filter(version => version.active).map(version => version.version_number)).toEqual([11])
    expect(new Set(versions.map(version => version.sha256)).size).toBe(11)
    const dialog = page.getByRole('dialog', { name: '版本历史', exact: true })
    async function readVersions() {
      let action = () => page.getByRole('button', { name: '版本历史', exact: true }).click()
      for (let attempt = 0; attempt < 3; attempt++) {
        const [response] = await Promise.all([
          page.waitForResponse(response => response.request().method() === 'GET'
            && new URL(response.url()).pathname === `/api/v1/knowledge/document/${document.id}/versions`),
          action(),
        ])
        if (response.status() !== 429) {
          expect(response.status(), 'Version history read must succeed').toBe(200)
          return
        }
        // Ten rapid replacements share the production read limiter with polling.
        // Exercise the existing GET-only recovery after its explicit Retry-After.
        const seconds = Number(response.headers()['retry-after'])
        expect(seconds > 0 && seconds <= 60).toBe(true)
        await expect(dialog.getByRole('alert')).toContainText('文档版本加载失败，请重试。')
        await delay(seconds * 1000 + 250)
        action = () => dialog.getByRole('button', { name: '重试 / Retry', exact: true }).click()
      }
      throw new Error('Version history read remained rate limited')
    }
    await page.goto('/knowledge')
    await expect(page.getByLabel('资料库', { exact: true })).toHaveValue(String(kb.id))
    await page.getByLabel('文档操作：version-10.txt', { exact: true }).click()
    await readVersions()
    await expect(dialog.getByRole('button', { name: /v11 · version-10.txt/ })).toBeDisabled()
    page.once('dialog', confirmation => confirmation.accept())
    await dialog.getByRole('button', { name: /v1 · version-0.txt/ }).click()
    await expect(dialog).toBeHidden()
    await ready()
    const restored = await api('get', `/knowledge/document/${document.id}/versions`)
    expect(restored.filter(version => version.active).map(version => version.version_number)).toEqual([1])
    const preview = await api('get', `/workspace/documents/${document.id}/preview`)
    expect(preview.parse_report.chunks.some(chunk => chunk.content.includes('QZ-7294-0'))).toBe(true)
    expect(preview.parse_report.chunks.some(chunk => chunk.content.includes('QZ-7294-10'))).toBe(false)
    expect(sql(`SELECT COUNT(*) FROM knowledge_document_version WHERE document_id=${document.id};`)).toBe('11')
    await page.reload()
    await page.getByLabel('文档操作：version-0.txt', { exact: true }).click()
    await readVersions()
    await expect(dialog.getByRole('button', { name: /v1 · version-0.txt/ })).toBeDisabled()
    await expect(dialog.getByRole('button', { name: '关闭 / Close', exact: true })).toHaveCount(1)
    expect(await dialog.evaluate(panel => panel.scrollWidth <= panel.clientWidth + 1), 'Version dialog must fit its content width').toBe(true)
    expect(await dialog.locator('.version-list').evaluate(list => list.scrollWidth <= list.clientWidth + 1), 'Version rows must fit the scroll area').toBe(true)
    expect(await dialog.locator('button:not(.icon-button)').count()).toBe(11)
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)).toBe(true)
    await page.screenshot({ path: testInfo.outputPath('storage-versions.png'), fullPage: true, animations: 'disabled' })
    const deployment = execFileSync('docker', ['inspect', mysql, '--format', '{{index .Config.Labels "com.docker.compose.project"}}'], { encoding: 'utf8' }).trim()
    const peers = execFileSync('docker', ['ps', '--filter', `label=com.docker.compose.project=${deployment}`, '-q'], { encoding: 'utf8' }).trim().split(/\s+/)
    const deploymentPeers = JSON.parse(execFileSync('docker', ['inspect', ...peers], { encoding: 'utf8' }))
    maintenanceWriters = deploymentPeers
      .filter(peer => ['java-gateway', 'python-agent'].includes(peer.Config.Labels['com.docker.compose.service']))
      .map(peer => peer.Id)
    const gateway = deploymentPeers.find(peer => peer.Config.Labels['com.docker.compose.service'] === 'java-gateway')
    expect(maintenanceWriters.length).toBeGreaterThanOrEqual(2)
    const receipt = JSON.parse(execFileSync(process.env.MNEME_MAINTENANCE_PYTHON || 'python',
      [fileURLToPath(new URL('../../scripts/check_retention.py', import.meta.url)), String(account.userId), String(document.id), '--container', gateway.Id],
      { encoding: 'utf8', timeout: 240000 }))
    expect(receipt).toMatchObject({ status: 'completed', versions: 7, caches: 0 })
    expect([0, 7]).toContain(receipt.objects)
    await expect.poll(async () => {
      try { return (await page.request.get('/api/v1/health')).status() } catch { return 0 }
    }, { timeout: 90000, intervals: [1000, 2000] }).toBe(200)
    const retained = await api('get', `/knowledge/document/${document.id}/versions`)
    expect(retained.map(version => version.version_number)).toEqual([11, 10, 2, 1])
    expect(retained.filter(version => version.active).map(version => version.version_number)).toEqual([1])
    const after = await api('get', `/workspace/documents/${document.id}/preview`)
    expect(after.parse_report.chunks.some(chunk => chunk.content.includes('QZ-7294-0'))).toBe(true)
    await api('post', `/knowledge/document/${document.id}/replace`, { multipart: { file: upload(11) } })
    await ready()
    expect((await api('get', `/knowledge/document/${document.id}/versions`))[0].version_number).toBe(12)
  } finally {
    test.setTimeout(testInfo.timeout + 300000)
    if (account) {
      cleanup ||= await request.newContext({ baseURL: testInfo.project.use.baseURL, storageState: await page.context().storageState(), timeout: 45000 })
      await page.close()
      try {
        if (maintenanceWriters) {
          // The parent owns restoration too: an OS-killed helper cannot execute
          // its Python finally block. Restore only IDs captured before shutdown.
          execFileSync(process.env.MNEME_MAINTENANCE_PYTHON || 'python', ['-c',
            'import sys,json; sys.path.insert(0,sys.argv[1]); import check_retention as c; c.restart_exact(json.loads(c.retention.docker("inspect",*sys.argv[2:])))',
            fileURLToPath(new URL('../../scripts/', import.meta.url)), ...maintenanceWriters],
          { encoding: 'utf8', timeout: 210000 })
        }
        // A failed offline-maintenance assertion still restarts the services.
        // Wait for readiness here too, so cleanup preserves the primary failure.
        await expect.poll(async () => {
          try { return (await cleanup.get('/api/v1/health')).status() } catch { return 0 }
        }, { timeout: 90000, intervals: [1000, 2000] }).toBe(200)
        await api('delete', '/profile/account', {}, cleanup)
        expect(String(account.userId)).toMatch(/^\d+$/)
        await expect.poll(() => sql(`SELECT (SELECT COUNT(*) FROM user WHERE id=${account.userId})+(SELECT COUNT(*) FROM auth_session WHERE user_id=${account.userId});`), { timeout: 60000, intervals: [1000, 2000] }).toBe('0')
      } finally { await cleanup.dispose() }
    }
  }
})
