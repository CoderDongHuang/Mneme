import schema from '../../../contracts/memory.schema.json'
import { matchesSchema } from './schemaContract'

const valid = (name, value) => matchesSchema(schema.$defs[name], value, schema.$defs)
export const validMemoryRead = value => valid('MemoryReadResult', value)
export const validMemoryOperation = value => valid('MemoryOperationResult', value)
export const validPendingMemoryList = value => valid('PendingMemoryList', value)
export const validManagedMemoryList = value => valid('ManagedMemoryList', value)
export const validManagedMemoryMutation = value => valid('ManagedMemoryMutation', value)
export const validMemoryRestore = value => valid('MemoryRestoreReceipt', value)
export const validMemoryVersions = value => valid('MemoryVersions', value)
