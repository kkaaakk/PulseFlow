// Run after verify.py --test --full. No traces or screenshots during credential entry or issuance.
import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { mkdir, readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const { chromium } = createRequire(new URL('../../pulseflow-web/package.json', import.meta.url))('@playwright/test')
const accounts = JSON.parse(await readFile(new URL('../../runtime/workbuddy-test/accounts.json', import.meta.url), 'utf8'))
const output = fileURLToPath(new URL('../../runtime/workbuddy-test/output/playwright/', import.meta.url))
await mkdir(output, { recursive: true })
const baseURL = 'http://127.0.0.1:18404'
const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL || 'chrome' })
const button = (page, name) => page.getByRole('button', { name, exact: true })
const panel = '/api/system/mcp-clients'

async function login(page, account) {
  await page.goto('/login')
  await page.getByLabel('Operator ID').fill(String(account.id))
  await page.getByLabel('本地访问口令').fill(account.password)
  await button(page, '进入控制台').click()
  await page.waitForURL('**/dashboard')
}

async function inspect(page, label, width) {
  await page.locator('.el-loading-mask:visible').first().waitFor({ state: 'hidden' })
  await page.evaluate(() => document.fonts.ready)
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth))
  assert(!await page.locator('textarea[aria-label="新凭证"]').count())
  await page.screenshot({ path: output + label + '-' + width + '.png', animations: 'disabled' })
}

async function change(page, name, method) {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.url().includes(panel) && r.request().method() === method),
    button(page, name).click(),
  ])
  assert.equal(response.status(), 200)
}

async function grantCycle(page) {
  const name = '界面验证' + randomBytes(8).toString('hex').replace(/\d/g, n => 'ghijklmnop'[Number(n)])
  await button(page, '创建客户端').click()
  await page.getByLabel('客户端名称').fill(name)
  const checkbox = page.getByRole('checkbox', { name: '创建与修改草稿' })
  assert(!await checkbox.isChecked())
  await page.getByRole('checkbox', { name: '查询活动与草稿' }).check()
  await page.locator('input[type=datetime-local]').fill('2035-01-01T10:00')
  await change(page, '保存授权', 'POST')
  const secret = page.getByLabel('新凭证')
  const issued = await secret.inputValue()
  assert(/^[0-9a-f]{64}$/.test(issued))
  await button(page, '已保存，关闭').click()
  const row = page.locator('.el-table__row').filter({ hasText: name })
  await button(row, '修改授权').click()
  await checkbox.check()
  await change(page, '保存授权', 'PUT')
  await row.getByText('创建与修改草稿').waitFor()
  await button(row, '轮换凭证').click()
  await change(page, '确认轮换凭证', 'POST')
  const rotated = await secret.inputValue()
  assert(/^[0-9a-f]{64}$/.test(rotated) && issued !== rotated)
  await button(page, '已保存，关闭').click()
  for (const toggle of ['禁用', '启用', '禁用']) {
    await button(row, toggle).click()
    await change(page, '确认' + toggle, 'PUT')
    await row.getByText('已' + toggle).waitFor()
  }
  await page.reload()
  await row.getByText('已禁用').waitFor()
  assert(!await secret.count())
  const text = await page.locator('body').innerText()
  assert(!text.includes(issued) && !text.includes(rotated))
}

try {
  for (const [width, height] of [[1366, 768], [1920, 1080]]) {
    const page = await browser.newPage({ baseURL, viewport: { width, height } })
    page.setDefaultTimeout(12000)
    const errors = []
    page.on('pageerror', e => errors.push(e.name))
    await login(page, accounts.operator)
    await page.getByText(/今日发送成功率.*暂无尝试任务/).waitFor()
    await page.goto('/system')
    await page.locator('.system-grid').waitFor()
    assert(!await button(page, '创建客户端').count())
    await page.goto('/campaigns')
    await page.getByText('已激活，尚未到执行时间', { exact: true }).first().waitFor()
    await inspect(page, 'campaigns', width)
    await page.getByText('我的方案草稿', { exact: true }).click()
    await page.getByText(/自动化召回/).first().waitFor()
    await inspect(page, 'drafts', width)
    await page.goto('/campaigns/7301')
    await page.getByText('触达表现', { exact: true }).first().waitFor()
    await inspect(page, 'detail', width)
    await page.close()
    const admin = await browser.newPage({ baseURL, viewport: { width, height } })
    admin.setDefaultTimeout(12000)
    admin.on('pageerror', e => errors.push(e.name))
    await login(admin, accounts.admin)
    await admin.goto('/system')
    await admin.getByText('WorkBuddy', { exact: true }).first().waitFor()
    await inspect(admin, 'system', width)
    await grantCycle(admin)
    await admin.close()
    assert.deepEqual(errors, [])
    console.log('PASS Web operator and administrator', width, height)
  }
} finally {
  await browser.close()
}
