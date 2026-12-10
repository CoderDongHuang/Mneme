import { expect, expectTypeOf, test } from 'vitest'
import { readChatStream } from './chatStream'
import type { ChatStreamPayloads } from './generated/chat-stream'

test('typed SSE dispatch narrows payloads after runtime validation', async () => {
  const received: string[] = []
  const encoder = new TextEncoder()
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(encoder.encode('event: token\ndata: {"content":"evidence"}\n\nevent: done\ndata: {"ok":true}\n\n'))
      controller.close()
    },
  })
  const result = await readChatStream(body, (name, data) => {
    if (name === 'token') {
      expectTypeOf(data).toEqualTypeOf<ChatStreamPayloads['token']>()
      received.push(data.content)
    }
  })
  expect(result.status).toBe('completed')
  expect(received).toEqual(['evidence'])
})
