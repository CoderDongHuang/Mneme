import contract from '../../../../contracts/analytics.schema.json'
import { matchesSchema } from '../../api/schemaContract'

const definitions = contract.$defs

export function validAnalyticsSummary(value, days) {
  return matchesSchema(definitions.AnalyticsSummary, value, definitions)
    && (value.window_days == null || value.window_days === days)
}

export function validFeedbackRequest(value) {
  return matchesSchema(definitions.FeedbackRequest, value, definitions)
}

export function validFeedbackReceipt(value, expectedStatus) {
  return matchesSchema(definitions.FeedbackMutationReceipt, value, definitions)
    && value.status === expectedStatus
}
