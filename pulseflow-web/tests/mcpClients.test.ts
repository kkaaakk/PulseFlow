import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ElementPlus, { ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'

import System from '@/views/System.vue'
import { useAuthStore } from '@/stores/auth'
import * as api from '@/api/mcpClients'

vi.mock('@/api/system', () => ({ getSystemStatus: vi.fn().mockResolvedValue({ backend: 'UP' }) }))
vi.mock('@/api/mcpClients', async importOriginal => ({
  ...await importOriginal<typeof api>(),
  listClients: vi.fn(), createClient: vi.fn(), updateClient: vi.fn(), rotateClient: vi.fn(),
}))

const client: api.McpClient = {
  id: 8, operatorId: 1024, clientName: '运营工作站', enabled: true, version: 3, credentialVersion: 2,
  scopes: ['campaign:read'], createdBy: 1, updatedBy: 1, expiresAt: null,
  createdAt: '2026-12-30T22:00:00+08:00', updatedAt: '2026-12-31T19:00:00+08:00',
}
const render = (role: 'OPERATOR' | 'ADMIN') => {
  setActivePinia(createPinia())
  useAuthStore().session = { operatorId: role === 'ADMIN' ? 1 : 1024, role, displayName: role }
  return mount(System, { global: { plugins: [ElementPlus], stubs: { teleport: true } } })
}
const button = (wrapper: ReturnType<typeof render>, name: string) =>
  wrapper.findAll('button').find(b => b.text() === name)!

beforeEach(() => {
  vi.clearAllMocks()
  vi.mocked(api.listClients).mockResolvedValue({ clients: [client], operatorIds: [1024] })
  vi.mocked(api.createClient).mockResolvedValue({ client, token: 'single-use-sentinel' })
})
afterEach(() => vi.restoreAllMocks())

it('does not mount or request the directory for operators', async () => {
  const page = render('OPERATOR')
  await flushPromises()
  expect(api.listClients).not.toHaveBeenCalled()
  expect(page.text()).not.toContain('MCP 客户端')
  page.unmount()
})

it('creates a grant without automatic scopes and clears the issued secret when dismissed', async () => {
  const page = render('ADMIN')
  await flushPromises()
  expect(page.text()).toContain('#8 · 凭证 v2')
  await button(page, '创建客户端').trigger('click')
  await flushPromises()
  expect(page.findAll('input[type=checkbox]:checked')).toHaveLength(0)
  await page.get('.grant-form input[maxlength]').setValue('新工作站')
  await page.get('input[aria-label="预估人群"]').setValue(true)
  await page.get('form').trigger('submit')
  await flushPromises()
  expect(api.createClient).toHaveBeenCalledWith({
    clientName: '新工作站', operatorId: 1024, enabled: true, expiresAt: null, scopes: ['audience:estimate'],
  })
  expect(page.get<HTMLTextAreaElement>('textarea').element.value).toBe('single-use-sentinel')
  await button(page, '已保存，关闭').trigger('click')
  await flushPromises()
  expect(page.find('textarea').exists()).toBe(false)
  expect(page.html()).not.toContain('single-use-sentinel')
  page.unmount()
})

it('retains operator binding and updates the reviewed version with selected scopes', async () => {
  const page = render('ADMIN')
  await flushPromises()
  await button(page, '修改授权').trigger('click')
  await flushPromises()
  expect(page.get('select').attributes('disabled')).toBeDefined()
  await page.get('input[aria-label="创建与修改草稿"]').setValue(true)
  await page.get('form').trigger('submit')
  await flushPromises()
  expect(api.updateClient).toHaveBeenCalledWith(client, expect.objectContaining({
    operatorId: 1024, scopes: ['campaign:read', 'draft:write'],
  }))
  expect(api.listClients).toHaveBeenCalledTimes(2)
  page.unmount()
})

it('requires confirmation for both disable and rotation', async () => {
  const page = render('ADMIN')
  await flushPromises()
  const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
  await button(page, '禁用').trigger('click')
  await button(page, '轮换凭证').trigger('click')
  await flushPromises()
  expect(confirm).toHaveBeenCalledTimes(2)
  expect(api.updateClient).not.toHaveBeenCalled()
  expect(api.rotateClient).not.toHaveBeenCalled()
  page.unmount()
})
