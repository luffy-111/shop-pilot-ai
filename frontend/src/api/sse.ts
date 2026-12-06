export interface SseFrame {
  event: string
  data: string
  id: string
}

// 公共流通常是小帧，给 Java 一次发布完整已提交正文的路径留出空间。
const MAX_FRAME_CHARS = 256 * 1024

export function createSseParser() {
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let pending = ''
  let skipLf = false
  let event = ''
  let id = ''
  let fields: string[] = []
  let size = 0

  function parse(text: string): SseFrame[] {
    const frames: SseFrame[] = []
    if (!text) return frames
    if (skipLf && text[0] === '\n') text = text.slice(1)
    skipLf = text.endsWith('\r')
    let start = 0
    for (const newline of text.matchAll(/\r\n|\r|\n/g)) {
      const line = pending + text.slice(start, newline.index)
      pending = ''
      start = newline.index + newline[0].length
      if (!line) {
        if (fields.length) frames.push({ event: event || 'message', data: fields.join('\n'), id })
        event = ''
        fields = []
        size = 0
        continue
      }
      size += line.length + 1
      if (size > MAX_FRAME_CHARS) throw new RangeError('SSE 帧超过读取上限。')
      if (line.startsWith(':')) continue
      const split = line.indexOf(':')
      const field = split < 0 ? line : line.slice(0, split)
      const raw = split < 0 ? '' : line.slice(split + 1)
      const value = raw.startsWith(' ') ? raw.slice(1) : raw
      if (field === 'data') fields.push(value)
      if (field === 'event') event = value
      if (field === 'id' && !value.includes('\0')) id = value
    }
    pending += text.slice(start)
    if (pending.length + size > MAX_FRAME_CHARS) throw new RangeError('SSE 帧超过读取上限。')
    return frames
  }

  return {
    push(chunk: Uint8Array) { return parse(decoder.decode(chunk, { stream: true })) },
    finish() {
      const frames = parse(decoder.decode())
      // EOF 不能替代分帧空行，丢弃尚未完整交付的事件。
      pending = ''
      event = ''
      fields = []
      return frames
    },
  }
}
