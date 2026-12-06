import { createServer } from 'vite'

export default async function setup() {
  const server = await createServer({ mode: 'mock', server: { port: 4175, strictPort: true } })
  try {
    await server.listen()
  } catch (error) {
    await server.close()
    throw error
  }
  return () => server.close()
}
