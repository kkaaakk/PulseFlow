import type { ApiEnvelope } from '@/types/api'
import { http, unwrapApiResponse } from './http'

export const scopes = [
  { id: 'metrics:read', name: '读取营销指标', description: '查询、比较和拆解授权范围内的汇总指标。' },
  { id: 'audience:estimate', name: '预估人群', description: '校验圈选条件并返回人数，不提供名单。' },
  { id: 'campaign:read', name: '查询活动与草稿', description: '查找活动，查看草稿版本、审批状态和绩效。' },
  { id: 'draft:write', name: '创建与修改草稿', description: '会写入新草稿或未提交草稿的新版本。送审和批准仍需人工操作。' },
] as const
type Scope = typeof scopes[number]['id']

export interface Grant {
  clientName: string
  operatorId: number
  scopes: Scope[]
  enabled: boolean
  expiresAt: string | null
}
export interface McpClient extends Grant {
  id: number
  createdAt: string
  updatedAt: string
  createdBy: number
  updatedBy: number
  version: number
  credentialVersion: number
}

interface Directory {
  clients: McpClient[]
  operatorIds: number[]
}

interface Issued {
  client: McpClient
  token: string
}

const path = '/system/mcp-clients'
export const listClients = async () =>
  unwrapApiResponse((await http.get<ApiEnvelope<Directory>>(path)).data)
export const createClient = async (grant: Grant) =>
  unwrapApiResponse((await http.post<ApiEnvelope<Issued>>(path, grant)).data)
export const updateClient = async (client: McpClient, grant: Grant) =>
  unwrapApiResponse((await http.put<ApiEnvelope<McpClient>>(`${path}/${client.id}`, { ...grant, version: client.version })).data)
export const rotateClient = async (client: McpClient) =>
  unwrapApiResponse((await http.post<ApiEnvelope<Issued>>(`${path}/${client.id}/rotate`, { version: client.version })).data)
