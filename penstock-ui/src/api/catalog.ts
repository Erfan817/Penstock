import { AdminError, adminRequest } from './admin'
import type {
  AdminChannelData, AdminChannelResponse, AdminChannelsData, AdminChannelsResponse,
  AdminLogicalModelData, AdminLogicalModelResponse, AdminLogicalModelsData, AdminLogicalModelsResponse,
  Channel, LogicalModel,
} from './generated'

const models: AdminLogicalModelsData['url'] = '/admin/api/v1/logical-models'
const channels: AdminChannelsData['url'] = '/admin/api/v1/channels'
const model: AdminLogicalModelData['url'] = '/admin/api/v1/logical-models/{id}'
const channel: AdminChannelData['url'] = '/admin/api/v1/channels/{id}'
const messages = {
  INVALID_REQUEST: '查询条件无效，请重新筛选。',
  RESOURCE_NOT_FOUND: '当前启动快照中找不到这条记录，请返回列表重新查询。',
  DEPENDENCY_UNAVAILABLE: '管理服务暂不可用，请稍后重试。',
}

function queryString(query: NonNullable<AdminLogicalModelsData['query'] | AdminChannelsData['query']>) {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined && value !== '') params.set(key, String(value))
  }
  return params.size ? `?${params}` : ''
}

function invalid(): never {
  throw new AdminError(0, '目录响应异常，请重试。')
}

const modelId = /^[A-Za-z0-9_-]{1,512}$/
const channelId = /^[A-Za-z0-9_-]{1,512}\.[A-Za-z0-9_-]{1,64}$/
function validModel(row: LogicalModel) {
  return row && typeof row.name === 'string' && row.name && typeof row.id === 'string' && modelId.test(row.id)
    && Number.isSafeInteger(row.channelCount) && row.channelCount >= 0
    && Number.isSafeInteger(row.maxOutputTokens) && row.maxOutputTokens > 0
}
function validChannel(row: Channel) {
  return row && typeof row.channelId === 'string' && typeof row.id === 'string' && channelId.test(row.id)
    && typeof row.logicalModelName === 'string' && typeof row.logicalModelId === 'string' && modelId.test(row.logicalModelId)
    && (row.protocol === 'OPENAI' || row.protocol === 'ANTHROPIC')
}

function validatePage(data: AdminLogicalModelsResponse['data'] | AdminChannelsResponse['data']) {
  if (!data || !Number.isSafeInteger(data.total) || data.total < 0 || !Number.isSafeInteger(data.page) || data.page < 1
    || !Number.isSafeInteger(data.size) || data.size < 1 || data.size > 100
    || !Array.isArray(data.items) || data.items.length > Math.min(data.size, data.total)) invalid()
}

export async function listModels(query: NonNullable<AdminLogicalModelsData['query']>, signal: AbortSignal) {
  const { data } = await adminRequest<AdminLogicalModelsResponse>(models + queryString(query), messages, { signal })
  validatePage(data)
  if (!data.items.every(validModel)) invalid()
  return data
}

export async function listChannels(query: NonNullable<AdminChannelsData['query']>, signal: AbortSignal) {
  const { data } = await adminRequest<AdminChannelsResponse>(channels + queryString(query), messages, { signal })
  validatePage(data)
  if (!data.items.every(validChannel)) invalid()
  return data
}

export async function getModel(id: AdminLogicalModelData['path']['id'], signal: AbortSignal) {
  if (!modelId.test(id)) invalid()
  const { data } = await adminRequest<AdminLogicalModelResponse>(model.replace('{id}', id), messages, { signal })
  if (!validModel(data) || data.id !== id) invalid()
  return data
}

export async function getChannel(id: AdminChannelData['path']['id'], signal: AbortSignal) {
  if (!channelId.test(id)) invalid()
  const { data } = await adminRequest<AdminChannelResponse>(channel.replace('{id}', id), messages, { signal })
  if (!validChannel(data) || data.id !== id) invalid()
  return data
}

// The gateway accepts at most 128 models. Fetch the selector only on the channel tab.
export async function modelOptions(signal: AbortSignal) {
  const first = await listModels({ page: 1, size: 100 }, signal)
  if (first.items.length === first.total) return first.items
  const second = await listModels({ page: 2, size: 100 }, signal)
  const all = [...first.items, ...second.items]
  if (all.length !== second.total) invalid()
  return all
}
