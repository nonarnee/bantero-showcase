import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, createComment, deleteComment, fetchPost } from './api'

function stubFetch(handler: (url: string, init: RequestInit) => Response | Promise<Response>) {
  const calls: { url: string; init: RequestInit }[] = []
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push({ url, init })
    return handler(url, init)
  })
  return calls
}

afterEach(() => vi.unstubAllGlobals())

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json', 'X-Request-Id': 'req-1' } })

async function catchError(p: Promise<unknown>): Promise<ApiError> {
  try {
    await p
  } catch (e) {
    return e as ApiError
  }
  throw new Error('예외가 나야 한다')
}

describe('deleteComment / request 의 204 처리', () => {
  it('204(본문 없음)는 성공이다: DELETE 로 /comments/{id} 를 호출하고 본문·Content-Type 을 보내지 않는다', async () => {
    const calls = stubFetch(() => new Response(null, { status: 204 }))
    await expect(deleteComment('c 1')).resolves.toBeUndefined()
    expect(calls).toHaveLength(1)
    expect(calls[0].url).toBe('/api/v1/comments/c%201')
    expect(calls[0].init.method).toBe('DELETE')
    expect(calls[0].init.body).toBeUndefined()
    expect(Object.keys(calls[0].init.headers as Record<string, string>).map((k) => k.toLowerCase())).not.toContain('content-type')
    expect(calls[0].init.signal).toBeInstanceOf(AbortSignal) // 15초 타임아웃
  })

  it('403·404 는 상태와 코드를 담은 ApiError 다', async () => {
    stubFetch(() => json({ error: { code: 'FORBIDDEN' } }, 403))
    expect(await catchError(deleteComment('a'))).toMatchObject({ kind: 'server', status: 403, code: 'FORBIDDEN', requestId: 'req-1' })
    stubFetch(() => json({ error: { code: 'COMMENT_NOT_FOUND' } }, 404))
    expect(await catchError(deleteComment('a'))).toMatchObject({ kind: 'not-found', status: 404, code: 'COMMENT_NOT_FOUND' })
  })

  it('연결 실패는 network, 5xx 는 server 다', async () => {
    stubFetch(() => {
      throw new TypeError('Failed to fetch')
    })
    expect(await catchError(deleteComment('a'))).toMatchObject({ kind: 'network', status: null })
    stubFetch(() => new Response('', { status: 502 }))
    expect(await catchError(deleteComment('a'))).toMatchObject({ kind: 'server', status: 502, code: null })
  })
})

describe('기존 JSON 요청은 204 변경의 영향을 받지 않는다', () => {
  it('200 JSON 은 그대로 파싱해 어댑터로 간다', async () => {
    stubFetch(() =>
      json({
        id: 'p', title: 't', category: 'c', body: 'b', isSample: false,
        author: { id: 'u', name: 'n', kind: 'HUMAN' }, source: null, createdAt: '2026-10-30T05:00:00.000000Z',
        commentCounts: { human: 0, ai: 0, total: 0 }, threadCounts: { all: 0, human: 0, ai: 0 },
      }),
    )
    const out = await fetchPost('p', new AbortController().signal)
    expect(out.post.id).toBe('p')
  })

  it('200 인데 JSON 이 아니면 여전히 bad-response 다(204 와 구분)', async () => {
    stubFetch(() => new Response('not json', { status: 200 }))
    expect(await catchError(fetchPost('p', new AbortController().signal))).toMatchObject({ kind: 'bad-response', status: 200 })
  })

  it('등록(POST)은 본문·Idempotency-Key·Content-Type 을 보내고 201 { comment } 를 받는다', async () => {
    const calls = stubFetch(() =>
      json({ comment: { id: 'n', rootCommentId: null, replyToCommentId: null, replyToAuthor: null, author: { id: 'u', name: 'n', kind: 'HUMAN' }, body: 'b', status: 'ACTIVE', createdAt: '2026-10-30T05:00:00Z', canDelete: true } }, 201),
    )
    const c = await createComment('p', { body: 'b', replyToCommentId: null }, 'key-1')
    expect(c.comment).toMatchObject({ id: 'n', canDelete: true })
    expect(c.aiReply).toBeNull()
    expect(calls[0].init.method).toBe('POST')
    expect(calls[0].init.body).toBe(JSON.stringify({ body: 'b', replyToCommentId: null }))
    expect(calls[0].init.headers).toMatchObject({ 'Content-Type': 'application/json', 'Idempotency-Key': 'key-1' })
  })

  it('POST 가 204 를 받으면 어댑터가 형태 오류로 알린다(null 은 댓글이 아니다)', async () => {
    stubFetch(() => new Response(null, { status: 204 }))
    expect(await catchError(createComment('p', { body: 'b', replyToCommentId: null }, 'k'))).toMatchObject({ name: 'ApiShapeError' })
  })
})
