import { expect, test } from 'vitest'
import contract from '../../../contracts/analytics.schema.json'
import cases from '../../../contracts/analytics.cases.json'
import { matchesSchema } from './schemaContract'
import { validAnalyticsSummary, validFeedbackReceipt, validFeedbackRequest } from '../features/analytics/analyticsValidation'

test.each(cases)('shares Java and browser analytics case $id', ({ schema, data, valid }) => {
  expect(matchesSchema(contract.$defs[schema], data, contract.$defs)).toBe(valid)
  if (schema === 'AnalyticsSummary') expect(validAnalyticsSummary(data, data.window_days ?? 30)).toBe(valid)
  if (schema === 'FeedbackRequest') expect(validFeedbackRequest(data)).toBe(valid)
  if (schema === 'FeedbackMutationReceipt') expect(validFeedbackReceipt(data, data.status)).toBe(valid)
})

test('requires the feedback receipt status to match the requested mutation', () => {
  expect(validFeedbackReceipt({ status: 'saved' }, 'deleted')).toBe(false)
  expect(validFeedbackReceipt({ status: 'deleted' }, 'deleted')).toBe(true)
})
