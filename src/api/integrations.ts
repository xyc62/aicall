import { apiRequest } from './http'
import type {
  AssignableUserItem,
  IntegrationAllResponse,
  IntegrationSectionKey,
  IntegrationSectionResponse,
  PushDeliveryLogItem
} from '@/types/domain'

export const integrationApi = {
  getAll() {
    return apiRequest<IntegrationAllResponse>('/api/v1/integrations')
  },
  updateSection(section: IntegrationSectionKey, payload: Record<string, unknown>) {
    return apiRequest<IntegrationSectionResponse & { validPhoneToken?: string }>(`/api/v1/integrations/${section}`, {
      method: 'PUT',
      body: payload
    })
  },
  listSubordinates() {
    return apiRequest<AssignableUserItem[]>('/api/v1/integrations/subordinates')
  },
  rotateValidPhoneToken() {
    return apiRequest<{ validPhoneToken: string }>('/api/v1/integrations/valid-phone-token/rotate', {
      method: 'POST'
    })
  },
  testWebhook(payload: { targetType: 'call_finish' | 'crm_move'; url?: string; signingSecret?: string }) {
    return apiRequest<PushDeliveryLogItem>('/api/v1/integrations/test-webhook', {
      method: 'POST',
      body: payload
    })
  },
  testWecom(payload?: { corpId?: string; corpSecret?: string; agentId?: string }) {
    return apiRequest<PushDeliveryLogItem>('/api/v1/integrations/test-wecom', {
      method: 'POST',
      body: payload || {}
    })
  },
  listLogs(limit = 20) {
    return apiRequest<PushDeliveryLogItem[]>(`/api/v1/integrations/logs?limit=${limit}`)
  },
  clearLogs() {
    return apiRequest<{ cleared: boolean }>('/api/v1/integrations/logs', {
      method: 'DELETE'
    })
  }
}
