import { expect, test } from 'vitest'
import contract from '../../../contracts/memory.schema.json'
import cases from '../../../contracts/memory.cases.json'
import { matchesSchema } from './schemaContract'
import { validManagedMemoryList, validMemoryVersions, validPendingMemoryList } from './memoryContract'

test.each(cases)('shares memory case $id', ({ schema, data, valid }) => {
  expect(matchesSchema(contract.$defs[schema], data, contract.$defs)).toBe(valid)
})

test('browser validators use the shared memory definitions', () => {
  expect(validPendingMemoryList([{ memoryId: 'p1', content: 'keep' }])).toBe(true)
  expect(validPendingMemoryList([{ memoryId: 'p1', content: '' }])).toBe(false)
  expect(validManagedMemoryList({ memories: [{ id: 'm1', content: 'keep' }] })).toBe(true)
  expect(validMemoryVersions({ memory_id: 'm1', versions: [{ version: 1, content: 'old' }] })).toBe(true)
})
