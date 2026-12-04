import { vi } from 'vitest'

/** 시험용 가짜 서버. fetch 를 가로채 경로별 핸들러로 응답하고, 요청마다 호출 기록을 남긴다. */

export interface FakeCall {
  method: string
  /** 쿼리 문자열을 포함한 /api/v1 이후 경로. */
  path: string
  headers: Record<string, string>
  body: unknown
  signal: AbortSignal | undefined
}

export type FakeHandler = (call: FakeCall) => Response | Promise<Response>

export const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

export const noContent = () => new Response(null, { status: 204 })

export const apiError = (status: number, code: string) => json({ error: { code, message: code } }, status)

/** 호출한 쪽이 직접 풀어 주는 응답. 응답이 도착하는 순서를 시험이 정한다. 중단 신호가 오면 AbortError 로 끝난다. */
export function deferred(): { handler: FakeHandler; resolve: (response: Response) => void; reject: (error: unknown) => void } {
  let resolve!: (response: Response) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<Response>((res, rej) => {
    resolve = res
    reject = rej
  })
  return {
    handler: ({ signal }) => {
      signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true })
      return promise
    },
    resolve,
    reject,
  }
}

/**
 * routes 의 키는 `METHOD /경로`(쿼리 제외). 값이 배열이면 호출 순서대로 하나씩 쓰고, 마지막 것을 반복한다.
 * 등록되지 않은 요청은 시험의 오류이므로 500 이 아니라 예외로 드러낸다.
 */
export function installFakeApi(routes: Record<string, FakeHandler | FakeHandler[]>) {
  const calls: FakeCall[] = []
  const used = new Map<string, number>()
  vi.stubGlobal('fetch', async (url: string, init: RequestInit = {}) => {
    const path = url.replace(/^\/api\/v1/, '')
    const method = init.method ?? 'GET'
    const key = `${method} ${path.split('?')[0]}`
    const entry = routes[key]
    if (!entry) throw new Error(`가짜 서버에 없는 요청: ${key}`)
    const n = used.get(key) ?? 0
    used.set(key, n + 1)
    const handler = Array.isArray(entry) ? entry[Math.min(n, entry.length - 1)] : entry
    const call: FakeCall = {
      method,
      path,
      headers: (init.headers ?? {}) as Record<string, string>,
      body: typeof init.body === 'string' ? JSON.parse(init.body) : undefined,
      signal: init.signal ?? undefined,
    }
    calls.push(call)
    return handler(call)
  })
  return { calls, callsTo: (method: string, pathPrefix: string) => calls.filter((c) => c.method === method && c.path.startsWith(pathPrefix)) }
}
