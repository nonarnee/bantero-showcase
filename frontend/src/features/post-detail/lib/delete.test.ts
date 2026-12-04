import { describe, expect, it } from 'vitest'
import type { Author, Comment } from '../../../types/post'
import type { ServerThread } from './adapters'
import { ApiError } from './api'
import { mapDeleteError, markCommentsDeleted, markDeletedInList } from './delete'

const human: Author = { id: 'h', name: '주말감자', kind: 'HUMAN' }
const ai: Author = { id: 'a', name: '나사', kind: 'AI' }

function comment(id: string, p: Partial<Comment> = {}): Comment {
  return {
    id,
    rootCommentId: null,
    replyToCommentId: null,
    replyToAuthor: null,
    author: human,
    body: `본문 ${id}`,
    status: 'ACTIVE',
    createdAt: '2026-10-30T05:00:00.123456Z',
    canDelete: true,
    ...p,
  }
}

function thread(root: Comment, replies: Comment[] = [], p: Partial<ServerThread> = {}): ServerThread {
  return { root, replies, replyCount: replies.length, nextRepliesCursor: null, ...p }
}

/** 한 댓글을 지운 것과 같은 호출. */
const markCommentDeleted = (threads: readonly ServerThread[], id: string) => markCommentsDeleted(threads, new Set([id]))

describe('markCommentsDeleted: 한 댓글 삭제', () => {
  it('원댓글을 삭제 자리표시자로 바꾸되 id·작성자·시각·답글은 유지하고 본문은 비운다', () => {
    const r = comment('r', { replyToAuthor: ai })
    const child = comment('c', { rootCommentId: 'r', replyToCommentId: 'r', replyToAuthor: human })
    const [t] = markCommentDeleted([thread(r, [child], { replyCount: 1, nextRepliesCursor: 'cur' })], 'r')
    expect(t.root).toMatchObject({
      id: 'r', status: 'DELETED', body: null, canDelete: false, author: human, replyToAuthor: ai, createdAt: r.createdAt,
    })
    expect(t.replies[0]).toBe(child) // 자식 답글은 그대로(연결 유지)
    expect(t.replyCount).toBe(1)
    expect(t.nextRepliesCursor).toBe('cur') // 커서·replyCount 는 건드리지 않는다
  })

  it('깊은 답글도 찾아서 바꾸고 replyToAuthor(삭제된 부모의 작성자)와 관계는 유지한다', () => {
    const r = comment('r')
    const a = comment('a', { rootCommentId: 'r', replyToCommentId: 'r' })
    const b = comment('b', { rootCommentId: 'r', replyToCommentId: 'a', replyToAuthor: human })
    const [t] = markCommentDeleted([thread(r, [a, b])], 'a')
    expect(t.replies[0]).toMatchObject({ id: 'a', status: 'DELETED', body: null, canDelete: false })
    expect(t.replies[1]).toBe(b)
    expect(t.root).toBe(r)
  })

  it('다른 스레드는 같은 객체이고, 없는 id 는 아무것도 바꾸지 않는다', () => {
    const t1 = thread(comment('r1'))
    const t2 = thread(comment('r2'))
    const out = markCommentDeleted([t1, t2], 'r1')
    expect(out[1]).toBe(t2)
    const unchanged = markCommentDeleted([t1, t2], 'nope')
    expect(unchanged[0]).toBe(t1)
    expect(unchanged[1]).toBe(t2)
  })

  it('이미 삭제된 댓글은 다시 바꾸지 않는다(멱등)', () => {
    const deleted = comment('d', { status: 'DELETED', body: null, canDelete: false })
    const t = thread(deleted)
    expect(markCommentDeleted([t], 'd')[0]).toBe(t)
  })
})

describe('markCommentsDeleted(경합 방어: 삭제 전에 시작한 목록 응답에 이미 삭제한 댓글의 본문이 실려 와도 자리표시자로 되돌린다)', () => {
  it('여러 id 를 한 번에 적용한다', () => {
    const r = comment('r')
    const a = comment('a', { rootCommentId: 'r' })
    const [t] = markCommentsDeleted([thread(r, [a])], new Set(['r', 'a']))
    expect(t.root.status).toBe('DELETED')
    expect(t.root.body).toBeNull()
    expect(t.replies[0].status).toBe('DELETED')
  })

  it('빈 집합이면 내용은 그대로다', () => {
    const t = thread(comment('r'))
    expect(markCommentsDeleted([t], new Set())).toEqual([t])
  })

  it('답글 페이지(댓글 배열)에도 적용된다', () => {
    const [a, b] = markDeletedInList([comment('a'), comment('b')], new Set(['a']))
    expect(a).toMatchObject({ status: 'DELETED', body: null })
    expect(b.status).toBe('ACTIVE')
  })
})

describe('mapDeleteError', () => {
  const api = (kind: ApiError['kind'], status: number | null, code: string | null = null) => new ApiError(kind, status, code, 'req-1')

  it('403 은 고정 문구이고 목록을 다시 읽는다(canDelete 가 낡은 경우)', () => {
    expect(mapDeleteError(api('server', 403, 'FORBIDDEN'))).toEqual({ message: '삭제할 수 없는 댓글이에요.', refetch: true })
  })

  it('404 COMMENT_NOT_FOUND 는 이미 없는 댓글이라 안내하고 목록을 다시 읽는다', () => {
    expect(mapDeleteError(api('not-found', 404, 'COMMENT_NOT_FOUND'))).toEqual({ message: '이미 없는 댓글이에요.', refetch: true })
  })

  it('코드 없는 404(프록시·라우팅 오류)는 일반 재시도 문구다', () => {
    expect(mapDeleteError(api('not-found', 404, null))).toEqual({ message: '삭제하지 못했어요. 다시 시도해 주세요.', refetch: false })
  })

  it('401 은 재시도 문구가 아니라 삭제할 수 없다는 안내다', () => {
    expect(mapDeleteError(api('server', 401, 'UNAUTHENTICATED'))).toEqual({ message: '지금은 삭제할 수 없어요.', refetch: false })
  })

  it('연결 실패·타임아웃·5xx·잘못된 응답·알 수 없는 예외는 같은 요청을 다시 보내도 되는 일반 문구다', () => {
    for (const e of [api('network', null), api('server', 500, 'INTERNAL_ERROR'), api('server', 502), api('bad-response', 200), new TypeError('x')]) {
      expect(mapDeleteError(e)).toEqual({ message: '삭제하지 못했어요. 다시 시도해 주세요.', refetch: false })
    }
  })

  it('그 밖의 4xx(400·413·415)도 일반 문구이고 서버 message·requestId 를 쓰지 않는다', () => {
    for (const status of [400, 413, 415]) {
      const out = mapDeleteError(api('server', status, 'VALIDATION_ERROR'))
      expect(out.message).toBe('삭제하지 못했어요. 다시 시도해 주세요.')
      expect(out.message).not.toContain('req-1')
    }
  })
})
