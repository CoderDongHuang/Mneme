import contract from '../../../contracts/chat-stream.schema.json'

import { matchesSchema } from './schemaContract'

/** @param {string} event */
export function validChatEvent(event, payload) {
  return !contract.agent_only_events.includes(event) && Object.hasOwn(contract.events, event) && matchesSchema(contract.events[event], payload, contract.$defs)
}
