import { describe, expect, it } from 'vitest'
import { ApiShapeError, appendUnique, toActiveAiJobs, toAiJob, toComment, toCreated, toReplyPage, toServerPost, toThreadPage } from './adapters'

const author = { id: 'a1', name: '나사', kind: 'AI', avatarUrl: null }

function commentDto(p: Record<string, unknown> = {}) {
  return {
    id: 'c1',
    postId: 'p1',
    rootCommentId: null,
    replyToCommentId: null,
    replyToAuthor: null,
    author,
    body: '본문',
    status: 'ACTIVE',
    createdAt: '2026-10-30T05:00:00.123456Z',
    canDelete: false,
    ...p,
  }
}

function postDto(p: Record<string, unknown> = {}) {
  return {
    id: 'p1',
    title: '제목',
    category: '취미·기기',
    body: '작성자 의견',
    isSample: true,
    author: { id: 'u1', name: '주말감자', kind: 'HUMAN', avatarUrl: null },
    source: null,
    createdAt: '2026-10-26T23:30:00.000000Z',
    commentCounts: { human: 2, ai: 1, total: 3 },
    threadCounts: { all: 2, human: 1, ai: 1 },
    ...p,
  }
}

describe('toComment', () => {
  it('createdAt 의 마이크로초를 문자열 그대로 유지하고 likeCount 는 만들지 않는다', () => {
    const c = toComment(commentDto())
    expect(c.createdAt).toBe('2026-10-30T05:00:00.123456Z')
    expect(c.likeCount).toBeUndefined()
    expect(c.author).toEqual({ id: 'a1', name: '나사', kind: 'AI' })
  })

  it('삭제 자리표시자는 body null·DELETED 로 받고 작성자는 그대로 둔다', () => {
    const c = toComment(commentDto({ status: 'DELETED', body: null }))
    expect(c.status).toBe('DELETED')
    expect(c.body).toBeNull()
    expect(c.author.name).toBe('나사')
  })

  it('답글의 rootCommentId·replyToCommentId·replyToAuthor 를 옮기고 canDelete 는 true 일 때만 true 다', () => {
    const c = toComment(
      commentDto({ rootCommentId: 'r', replyToCommentId: 'p', replyToAuthor: { id: 'h', name: '초록컵', kind: 'HUMAN' }, canDelete: true }),
    )
    expect(c).toMatchObject({ rootCommentId: 'r', replyToCommentId: 'p', replyToAuthor: { name: '초록컵', kind: 'HUMAN' }, canDelete: true })
  })

  it('형태가 계약과 다르면 ApiShapeError: 필드 누락·알 수 없는 kind·status·객체 아님', () => {
    expect(() => toComment(commentDto({ id: undefined }))).toThrow(ApiShapeError)
    expect(() => toComment(commentDto({ author: { ...author, kind: 'ROBOT' } }))).toThrow(ApiShapeError)
    expect(() => toComment(commentDto({ status: 'HIDDEN' }))).toThrow(ApiShapeError)
    expect(() => toComment(commentDto({ createdAt: 123 }))).toThrow(ApiShapeError)
    expect(() => toComment(null)).toThrow(ApiShapeError)
    expect(() => toComment([])).toThrow(ApiShapeError)
  })

  it('오류 메시지에 본문이나 값은 담지 않고 필드 경로만 담는다', () => {
    try {
      toComment(commentDto({ status: '비밀 본문' }))
      expect.unreachable()
    } catch (e) {
      expect((e as Error).message).toContain('comment.status')
      expect((e as Error).message).not.toContain('비밀')
    }
  })
})

describe('toServerPost', () => {
  it('body 를 그대로 쓰고 source 는 null, isSample·건수를 옮긴다', () => {
    const s = toServerPost(postDto())
    expect(s.post).toMatchObject({ id: 'p1', body: '작성자 의견', source: null, isSample: true, category: '취미·기기' })
    expect(s.commentTotal).toBe(3)
    expect(s.threadCounts).toEqual({ all: 2, human: 1, ai: 1 })
  })

  it('source 가 객체로 와도 화면 모델에는 null 이다(계약 §3.1: 응답 source 는 항상 null)', () => {
    expect(toServerPost(postDto({ source: { label: 'x', summary: 'y' } })).post.source).toBeNull()
  })

  it('필수 필드가 없으면 ApiShapeError', () => {
    expect(() => toServerPost(postDto({ body: undefined }))).toThrow(ApiShapeError)
    expect(() => toServerPost(postDto({ threadCounts: { all: 1 } }))).toThrow(ApiShapeError)
    expect(() => toServerPost(postDto({ commentCounts: {} }))).toThrow(ApiShapeError)
  })
})

describe('toThreadPage / toReplyPage', () => {
  it('스레드를 서버 순서대로, 커서는 가공하지 않고 옮긴다', () => {
    const page = toThreadPage({
      items: [
        { root: commentDto({ id: 'r2' }), replies: [commentDto({ id: 'x', rootCommentId: 'r2' })], replyCount: 25, nextRepliesCursor: 'dGVzdA' },
        { root: commentDto({ id: 'r1' }), replies: [], replyCount: 0, nextRepliesCursor: null },
      ],
      nextCursor: 'bmV4dA',
    })
    expect(page.threads.map((t) => t.root.id)).toEqual(['r2', 'r1'])
    expect(page.threads[0]).toMatchObject({ replyCount: 25, nextRepliesCursor: 'dGVzdA' })
    expect(page.nextCursor).toBe('bmV4dA')
  })

  it('items 가 배열이 아니면 ApiShapeError, nextCursor 없음은 null', () => {
    expect(() => toThreadPage({ items: 'x', nextCursor: null })).toThrow(ApiShapeError)
    expect(toReplyPage({ items: [] }).nextCursor).toBeNull()
  })
})

describe('appendUnique', () => {
  it('이미 있는 id 는 건너뛰고 서버 순서를 유지한다', () => {
    const merged = appendUnique([{ id: 'a' }, { id: 'b' }], [{ id: 'b' }, { id: 'c' }], (x) => x.id)
    expect(merged.map((x) => x.id)).toEqual(['a', 'b', 'c'])
  })
})

describe('toCreated', () => {
  it('{ comment } 응답에서 댓글을 꺼내고 마이크로초 시각을 그대로 둔다. aiReply 가 없으면 null', () => {
    const c = toCreated({ comment: commentDto({ id: 'new', canDelete: true }) })
    expect(c.comment).toMatchObject({ id: 'new', canDelete: true, createdAt: '2026-10-30T05:00:00.123456Z' })
    expect(c.aiReply).toBeNull()
  })

  it('comment 가 없거나 형태가 다르면 ApiShapeError', () => {
    expect(() => toCreated({})).toThrow(ApiShapeError)
    expect(() => toCreated(commentDto())).toThrow(ApiShapeError)
  })

  it('aiReply: 작업 상태 6종과 NOT_SCHEDULED(BUDGET_LIMIT)를 읽고, 알 수 없는 상태는 ApiShapeError', () => {
    const base = { comment: commentDto({ id: 'n' }) }
    expect(toCreated({ ...base, aiReply: { jobId: 'j1', status: 'QUEUED', reason: null } }).aiReply).toEqual({ jobId: 'j1', status: 'QUEUED', reason: null })
    expect(toCreated({ ...base, aiReply: { jobId: null, status: 'NOT_SCHEDULED', reason: 'BUDGET_LIMIT' } }).aiReply).toEqual({
      jobId: null,
      status: 'NOT_SCHEDULED',
      reason: 'BUDGET_LIMIT',
    })
    expect(toCreated({ ...base, aiReply: { jobId: 'j2', status: 'FAILED', reason: 'GENERATION_FAILED' } }).aiReply?.reason).toBe('GENERATION_FAILED')
    expect(() => toCreated({ ...base, aiReply: { jobId: 'j', status: 'WEIRD', reason: null } })).toThrow(ApiShapeError)
  })
})

describe('toAiJob·toActiveAiJobs', () => {
  const job = (over: Record<string, unknown> = {}) => ({ id: 'j1', triggerCommentId: 't1', status: 'RUNNING', resultComment: null, failureCode: null, ...over })

  it('공개 필드 다섯 개를 읽는다. SUCCEEDED 의 결과 댓글은 댓글 모델로 바뀐다', () => {
    expect(toAiJob(job())).toEqual({ id: 'j1', triggerCommentId: 't1', status: 'RUNNING', resultComment: null, failureCode: null })
    const done = toAiJob(job({ status: 'SUCCEEDED', resultComment: commentDto({ id: 'r1' }) }))
    expect(done.resultComment).toMatchObject({ id: 'r1' })
    expect(toAiJob(job({ status: 'FAILED', failureCode: 'BUDGET_LIMIT' })).failureCode).toBe('BUDGET_LIMIT')
  })

  it('알 수 없는 상태·빠진 필드는 ApiShapeError. 목록은 items 를 읽는다', () => {
    expect(() => toAiJob(job({ status: 'DONE' }))).toThrow(ApiShapeError)
    expect(() => toAiJob({ id: 'j' })).toThrow(ApiShapeError)
    expect(toActiveAiJobs({ items: [job(), job({ id: 'j2' })] }).map((j) => j.id)).toEqual(['j1', 'j2'])
    expect(() => toActiveAiJobs({})).toThrow(ApiShapeError)
  })
})
