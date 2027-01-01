import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { createPinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'

import Login from '@/views/Login.vue'

vi.mock('vue-router', () => ({
  useRouter: () => ({ replace: vi.fn() }),
  useRoute: () => ({ query: {} }),
}))

afterEach(() => vi.unstubAllEnvs())

it('directs WorkBuddy users to their generated credentials without suggesting a shared password', () => {
  vi.stubEnv('MODE', 'workbuddy')
  const page = mount(Login, { global: { plugins: [createPinia(), ElementPlus] } })
  expect(page.get<HTMLInputElement>('input[type="password"]').element.value).toBe('')
  expect(page.text()).not.toContain('pulseflow-local')
  expect(page.text()).toContain('accounts.json')
  expect(page.text()).toContain('operator.password')
  expect(page.text()).toContain('admin.password')
  page.unmount()
})
