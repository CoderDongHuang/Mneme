import { expect, test } from 'vitest'
import contract from '../../../contracts/rest-aux.schema.json'
import cases from '../../../contracts/rest-aux.cases.json'
import { matchesSchema } from './schemaContract'

test.each(cases)('shares auxiliary REST case $id', ({ schema, data, valid }) => {
  expect(matchesSchema(contract.$defs[schema], data, contract.$defs)).toBe(valid)
})
