export interface Diagnosis {
  status: 'DIAGNOSED' | 'INSUFFICIENT_EVIDENCE'
  summary: string
  confidence: 'low' | 'medium' | 'high'
  findings: { claim: string; evidence_ids: string[] }[]
  evidence_ids: string[]
  unresolved_questions: string[]
  recommended_next_action: string | null
}
export interface Evidence {
  id: string; tool_name: string; source: string; observation: string
  query?: Record<string, unknown>
  java_query_id: string; data_version: string | null; collected_at: string
  warnings: string[]; scope_version: number
}
export interface Hypothesis {
  id: string; statement: string; status: string; reason: string | null
  supporting_evidence_ids: string[]; contradicting_evidence_ids: string[]; scope_version: number
}
export interface PromotionFact { type: string; threshold?: number; discount?: number; description?: string }
export interface AudienceCondition { field: string; operator: string; value: unknown; valueType?: string }
export interface CampaignDsl {
  schemaVersion?: number
  campaignName: string; objective: string; channel: string
  audience: { logic: string; conditions: AudienceCondition[] }
  messageContent?: string | null
  schedule: { type: string; sendAt?: string; timezone?: string }
  frequencyCap: { maxTimes: number; windowHours: number }
  promotionFacts?: PromotionFact[] | null
}
export type ApprovalStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | null
export interface CampaignDraft {
  draftId: number; rootId?: number | null; revision?: number; status: string; dsl: CampaignDsl
  errors: string[]; warnings: string[]; estimatedAudienceCount: number | null
  dataVersion: string | null; previewAt?: string | null
  approvalStatus?: ApprovalStatus; campaignId?: number | null; campaignStatus?: string | null
  reviewReason?: string | null; current?: boolean; own?: boolean; expiresAt?: string | null
}
export interface Investigation {
  id: string; goal: string; status: string; scope: string | null; scope_version: number
  messages: { role: 'USER' | 'ASSISTANT'; content: string }[]
  evidence: Evidence[]; hypotheses: Hypothesis[]; tool_trajectory: string[]
  final_diagnosis: Diagnosis | null
  proposals: {
    id: string; investigationId: string; scopeVersion: number
    status: 'GENERATED' | 'DRAFT_CREATED' | 'SUPERSEDED' | 'CANCELLED'; draftId: number | null
    proposal: {
      campaignName: string; objective: string; rationale: string; targetAudience: CampaignDsl['audience']
      messageContent?: string | null
      channel: string; schedule: CampaignDsl['schedule']; frequencyCap: CampaignDsl['frequencyCap']
      promotionFacts: PromotionFact[]; supportingEvidenceIds: string[]
    }
  }[]
}
