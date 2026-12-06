import assert from 'node:assert/strict'
import test from 'node:test'
import { createSseParser } from '../../src/api/sse'

const bytes = (text: string) => new TextEncoder().encode(text)

test('reconstructs UTF-8 and CRLF across byte boundaries', () => {
  const parser = createSseParser()
  const frames = [...bytes('event: delta\r\ndata: 你好，商家🚀\r\n\r\n')]
    .flatMap((byte) => parser.push(Uint8Array.of(byte)))
  assert.deepEqual(frames, [{ event: 'delta', data: '你好，商家🚀', id: '' }])
  assert.deepEqual(parser.finish(), [])
})

test('separates combined events and joins consecutive data lines', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push(bytes('event: delta\ndata: 第一行\ndata:  第二行\n\nevent: done\ndata: {}\n\n')), [
    { event: 'delta', data: '第一行\n 第二行', id: '' }, { event: 'done', data: '{}', id: '' },
  ])
})

test('handles split lines, CR-only delimiters, comments and inherited id', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push(bytes(': heartbeat\r\r\nid: 7\revent: sta')), [])
  assert.deepEqual(parser.push(bytes('tus\rdata: {}\r\rdata: 继续\r\r')), [
    { event: 'status', data: '{}', id: '7' }, { event: 'message', data: '继续', id: '7' },
  ])
})

test('does not emit an unterminated last event at EOF', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push(bytes('event: delta\ndata: 完整\n\nevent: done\ndata: {}\n')), [
    { event: 'delta', data: '完整', id: '' },
  ])
  assert.deepEqual(parser.finish(), [])
})

test('ignores unknown fields and IDs with NUL and supports UTF-8 BOM', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push(bytes('\ufeffid: 1\nid: a\0b\nretry: 300\ndata: x\n\n')), [
    { event: 'message', data: 'x', id: '1' },
  ])
})

test('reports incomplete UTF-8 at EOF without emitting a replacement character', () => {
  const parser = createSseParser()
  assert.deepEqual(parser.push(bytes('data: 你').subarray(0, -1)), [])
  assert.throws(() => parser.finish(), TypeError)
})

test('bounds a frame with no blank line', () => {
  const parser = createSseParser()
  assert.throws(() => parser.push(bytes('data: ' + 'x'.repeat(256 * 1024))), RangeError)
})
