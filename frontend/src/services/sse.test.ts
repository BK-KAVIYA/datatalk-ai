import { describe, expect, it } from 'vitest'
import { readEvents, type ServerEvent } from './sse'

describe('readEvents', () => {
  it('reads fragmented UTF-8 events and ignores keepalive comments', async () => {
    const response = new TextEncoder().encode(
      ': keepalive\r\n\r\nevent: progress\r\ndata: {"message":"Planning…"}\r\n\r\n' +
      'event: result\ndata: {"summary":\ndata: "Revenue by region"}\n\n' +
      'data: done\n\n',
    )
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        for (const byte of response) controller.enqueue(Uint8Array.of(byte))
        controller.close()
      },
    })
    const events: ServerEvent[] = []

    await readEvents(body, (event) => events.push(event))

    expect(events).toEqual([
      { event: 'progress', data: '{"message":"Planning…"}' },
      { event: 'result', data: '{"summary":\n"Revenue by region"}' },
      { event: 'message', data: 'done' },
    ])
    expect(body.locked).toBe(false)
  })

  it('cancels the stream and releases its reader when event handling fails', async () => {
    let cancelled = false
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('event: failure\ndata: unavailable\n\n'))
      },
      cancel() {
        cancelled = true
      },
    })

    await expect(readEvents(body, ({ data }) => { throw new Error(data) })).rejects.toThrow('unavailable')
    expect(cancelled).toBe(true)
    expect(body.locked).toBe(false)
  })
})
