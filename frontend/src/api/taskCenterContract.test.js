import { expect, test } from 'vitest'
import contract from '../../../contracts/task-center.schema.json'
import cases from '../../../contracts/task-center.cases.json'
import { matchesSchema } from './schemaContract'
import { validOperations, validTaskActionReceipt, validTasks } from '../features/tasks/taskValidation'

test.each(cases)('shares Java and browser task-center case $id', ({ schema, data, valid }) => {
  expect(matchesSchema(contract.$defs[schema], data, contract.$defs)).toBe(valid)
  if (schema === 'TaskRecord') expect(validTasks([data])).toBe(valid)
  if (schema === 'TaskOperation') expect(validOperations([data])).toBe(valid)
  if (schema === 'TaskActionReceipt') expect(validTaskActionReceipt(data)).toBe(valid)
})

test('rejects duplicate task identities and invalid records in a list', () => {
  const task = cases.find(item => item.id === 'task-with-nullable-values').data
  expect(validTasks([task, task])).toBe(false)
  expect(validTasks([task, { ...task, attempt_count: -1 }])).toBe(false)
})
