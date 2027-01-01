<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

import { createClient, listClients, rotateClient, scopes, updateClient, type Grant, type McpClient } from '@/api/mcpClients'
import { formatDateTime } from '@/utils/format'

const clients = ref<McpClient[]>([])
const operators = ref<number[]>([])
const failed = ref(false)
const loading = ref(false)
const busy = ref(false)
const editing = ref<McpClient>()
const form = ref<Grant>()
const token = ref('')
const expired = (c: McpClient) => !!c.expiresAt && Date.parse(c.expiresAt) <= Date.now()
const grantOf = (c: McpClient): Grant => ({
  clientName: c.clientName, operatorId: c.operatorId, scopes: [...c.scopes], enabled: c.enabled, expiresAt: c.expiresAt,
})

async function load() {
  loading.value = true
  failed.value = false
  try {
    const data = await listClients()
    clients.value = data.clients
    operators.value = data.operatorIds
  } catch {
    failed.value = true
    clients.value = []
    operators.value = []
  } finally {
    loading.value = false
  }
}

function edit(client?: McpClient) {
  editing.value = client
  form.value = client ? grantOf(client) : {
    clientName: '', operatorId: operators.value[0], scopes: [], enabled: true, expiresAt: null,
  }
}

// All mutations send the version seen by the administrator. Never persist an issued token.
async function save(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  try {
    await action()
    form.value = undefined
    if (!token.value) ElMessage.success('客户端授权已更新，下一次请求生效。')
    await load()
  } catch (error) {
    const status = (error as { response?: { status?: number } }).response?.status
    if (status === 400) {
      ElMessage.error('请检查客户端名称、有效账号和过期时间。')
    } else {
      form.value = undefined
      ElMessage.error(status === 409 ? '名称已存在或授权已变更，请刷新核对。' : status === 403
        ? '当前账号无权管理客户端。' : '未收到有效回执，请刷新核对。若新凭证未保存，请重新轮换。')
      await load()
    }
  } finally {
    busy.value = false
  }
}

async function submit() {
  if (!form.value) return
  const client = editing.value
  const data = { ...form.value, clientName: form.value.clientName.trim() }
  if (data.expiresAt) {
    // The native control is a wall time, independent of the browser's timezone.
    data.expiresAt = data.expiresAt.slice(0, 19) + (data.expiresAt.length === 16 ? ':00' : '') + '+08:00'
  } else data.expiresAt = null
  await save(async () => {
    if (client) await updateClient(client, data)
    else token.value = (await createClient(data)).token
  })
}

async function change(client: McpClient, rotate: boolean) {
  const label = rotate ? '轮换凭证' : client.enabled ? '禁用' : '启用'
  const warning = rotate ? '旧凭证将立即失效。请安全保存新凭证，并更新本地凭证文件。'
    : client.enabled ? '该客户端将无法再调用任何工具。' : '该客户端将恢复已配置的权限。'
  try {
    await ElMessageBox.confirm(`客户端 #${client.id}「${client.clientName}」\n${warning}`, label,
      { confirmButtonText: `确认${label}`, cancelButtonText: '取消', type: 'warning' })
  } catch { return }
  await save(async () => {
    if (rotate) token.value = (await rotateClient(client)).token
    else await updateClient(client, { ...grantOf(client), enabled: !client.enabled })
  })
}

onMounted(load)
</script>

<template>
  <section class="panel mcp-panel">
    <div class="panel-header">
      <h2 class="panel-title">MCP 客户端</h2>
      <div class="page-actions">
        <button class="text-button" :disabled="loading || busy" @click="load">刷新列表</button>
        <button class="primary-button" :disabled="loading || busy || !operators.length" @click="edit()">创建客户端</button>
      </div>
    </div>
    <p v-if="failed" role="alert">无法加载授权信息，请确认管理员身份后重试。</p>
    <template v-else>
      <p>每个客户端绑定一名运营人员，权限变更在下一次请求生效。界面时间均为上海时间。</p>
      <p v-if="!operators.length && !loading" role="alert">没有可绑定的运营账号。请先检查账号状态。</p>
      <el-table v-loading="loading" :data="clients" row-key="id" empty-text="暂无客户端">
        <el-table-column label="客户端 / 凭证" min-width="160">
          <template #default="{ row }">
            <strong class="client-name">{{ row.clientName }}</strong>
            <small>#{{ row.id }} · 凭证 v{{ row.credentialVersion }}</small>
          </template>
        </el-table-column>
        <el-table-column label="运营账号" width="96">
          <template #default="{ row }">{{ row.operatorId }} <small v-if="!operators.includes(row.operatorId)">不可用</small></template>
        </el-table-column>
        <el-table-column label="业务权限" min-width="205">
          <template #default="{ row }">
            <div class="scope-tags">
              <span v-if="!row.scopes.length" class="muted">未授权</span>
              <template v-for="s in scopes" :key="s.id">
                <span v-if="row.scopes.includes(s.id)" class="status-tag" :class="s.id === 'draft:write' ? 'warning' : 'info'">{{ s.name }}</span>
              </template>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态 / 过期时间" min-width="148">
          <template #default="{ row }">
            <span class="status-tag" :class="!row.enabled ? 'neutral' : expired(row) ? 'danger' : 'success'">
              {{ !row.enabled ? '已禁用' : expired(row) ? '已过期' : '已启用' }}
            </span>
            <small>{{ row.expiresAt ? formatDateTime(row.expiresAt) : '长期有效' }}</small>
          </template>
        </el-table-column>
        <el-table-column label="最近更新" min-width="145">
          <template #default="{ row }">管理员 #{{ row.updatedBy }}<small>{{ formatDateTime(row.updatedAt) }}</small></template>
        </el-table-column>
        <el-table-column label="操作" width="210" fixed="right">
          <template #default="{ row }">
            <div class="action-row">
              <button class="text-button" :disabled="busy" @click="edit(row)">修改授权</button>
              <button class="text-button" :disabled="busy" @click="change(row, true)">轮换凭证</button>
              <button class="text-button" :class="{ disable: row.enabled }" :disabled="busy" @click="change(row, false)">{{ row.enabled ? '禁用' : '启用' }}</button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </template>
  </section>

  <el-dialog
    :model-value="!!form" :title="editing ? '修改授权' : '创建客户端'" width="min(550px, 94vw)"
    top="6vh" :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" @close="form = undefined"
  >
    <form v-if="form" class="grant-form" @submit.prevent="submit">
      <label>客户端名称<input v-model="form.clientName" required maxlength="64" placeholder="例如：运营工作站" /></label>
      <div class="grant-grid">
        <label>绑定运营账号
          <select v-model.number="form.operatorId" :disabled="!!editing" required>
            <option v-if="editing" :value="editing.operatorId">{{ editing.operatorId }}</option>
            <template v-else><option v-for="id in operators" :key="id" :value="id">{{ id }}</option></template>
          </select>
        </label>
        <label>过期时间（上海）
          <input
            type="datetime-local" step="1" :value="form.expiresAt?.slice(0, 19)"
            @input="form.expiresAt = ($event.target as HTMLInputElement).value || null"
          />
        </label>
      </div>
      <small>时间留空为长期有效。更换运营账号需禁用旧客户端并重新创建。</small>
      <fieldset>
        <legend>业务权限</legend>
        <label v-for="s in scopes" :key="s.id" class="permission" :class="{ write: s.id === 'draft:write' }">
          <input v-model="form.scopes" type="checkbox" :aria-label="s.name" :value="s.id" />
          <span>{{ s.name }} <code>{{ s.id }}</code><small>{{ s.description }}</small></span>
        </label>
      </fieldset>
      <div class="form-actions">
        <button type="button" class="secondary-button" :disabled="busy" @click="form = undefined">取消</button>
        <button type="submit" class="primary-button" :disabled="busy || !form.clientName.trim()">保存授权</button>
      </div>
    </form>
  </el-dialog>

  <el-dialog
    :model-value="!!token" title="凭证仅展示一次" width="min(510px, 94vw)" destroy-on-close
    :close-on-click-modal="false" :close-on-press-escape="false" :show-close="false"
  >
    <p>请立即安全保存凭证。关闭后无法找回，遗失时需重新轮换。请勿发送到对话或截图中。</p>
    <textarea v-if="token" aria-label="新凭证" :value="token" readonly rows="3" spellcheck="false" @focus="($event.target as HTMLTextAreaElement).select()" />
    <template #footer><button class="primary-button" @click="token = ''">已保存，关闭</button></template>
  </el-dialog>
</template>

<style scoped>
.mcp-panel { margin-bottom: 18px; overflow: hidden; }
.mcp-panel p { margin: 14px 18px; color: var(--pf-muted); font-size: 13px; }
.mcp-panel .primary-button { min-height: 32px; padding: 0 12px; }
small { display: block; font-size: 12px; color: var(--pf-muted); font-weight: 400; }
.client-name { overflow-wrap: anywhere; }
.scope-tags, .action-row, .form-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; }
.action-row button { font-size: 13px; min-height: 32px; }
.disable { color: var(--pf-danger); }
button:disabled { cursor: not-allowed; opacity: .6; }
.grant-form { display: grid; gap: 10px; line-height: 1.55; max-height: 74vh; overflow-y: auto; padding: 2px; }
.grant-grid { display: grid; grid-template-columns: 1fr 1.4fr; gap: 14px; }
input:not([type="checkbox"]), select, textarea { display: block; margin-top: 5px; width: 100%; min-width: 0; border: 1px solid var(--pf-border); background: white; border-radius: 6px; padding: 8px; color: var(--pf-ink); }
label { font-weight: 600; min-width: 0; }
fieldset { margin: 0; border: 1px solid var(--pf-border); border-radius: 8px; padding: 6px 10px; }
legend { font-weight: 600; }
.permission { display: flex; gap: 8px; padding: 6px; cursor: pointer; }
.permission input { margin: 4px 0 0; align-self: flex-start; accent-color: var(--pf-primary); }
.permission code { font-size: 12px; color: var(--pf-muted); font-weight: 400; }
.write { background: var(--pf-warning-soft); border-radius: 6px; color: #7c5018; }
.write small { color: inherit; }
.form-actions { justify-content: flex-end; }
</style>
