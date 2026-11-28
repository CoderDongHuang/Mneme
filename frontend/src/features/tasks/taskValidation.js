import contract from '../../../../contracts/task-center.schema.json'
import { matchesSchema } from '../../api/schemaContract'

const definitions = contract.$defs
const record = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const token = value => typeof value === 'string' && /^[\w.-]{1,100}$/.test(value)
const count = value => value == null || (Number.isSafeInteger(value) && value >= 0)

function validTaskRecord(item) {
  return matchesSchema(definitions.TaskRecord, item, definitions)
    && token(item.task_id) && token(item.task_type) && token(item.status)
    && count(item.attempt_count) && count(item.max_attempts) && count(item.aggregate_id)
}

function validTaskOperation(item) {
  return matchesSchema(definitions.TaskOperation, item, definitions)
    && token(item.operation_id) && token(item.step) && token(item.status)
}

export function validTasks(value) {
  return Array.isArray(value)
    && new Set(value.map(item => item?.task_id)).size === value.length
    && value.every(validTaskRecord)
}

export function validOperations(value) {
  return Array.isArray(value)
    && value.every(validTaskOperation)
}

export function validTaskActionReceipt(value) {
  return record(value) && matchesSchema(definitions.TaskActionReceipt, value, definitions)
    && token(value.task_id) && token(value.status)
}
