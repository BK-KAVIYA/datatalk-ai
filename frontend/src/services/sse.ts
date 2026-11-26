export interface ServerEvent {
  event: string
  data: string
}

export async function readEvents(stream: ReadableStream<Uint8Array>, onEvent: (message: ServerEvent) => void) {
  const reader = stream.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let event = 'message'
  let data: string[] = []

  const consume = (line: string) => {
    if (line === '') {
      if (data.length) onEvent({ event, data: data.join('\n') })
      event = 'message'
      data = []
      return
    }
    const separator = line.indexOf(':')
    if (separator === 0) return
    const field = separator < 0 ? line : line.slice(0, separator)
    const value = separator < 0 ? '' : line.slice(separator + 1).replace(/^ /, '')
    if (field === 'event') event = value || 'message'
    if (field === 'data') data.push(value)
  }

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const lines = buffer.split(/\r?\n/)
      buffer = lines.pop() ?? ''
      lines.forEach(consume)
    }
    buffer += decoder.decode()
    if (buffer) consume(buffer)
    consume('')
  } finally {
    await reader.cancel().catch(() => undefined)
    reader.releaseLock()
  }
}
