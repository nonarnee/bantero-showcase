import { describe, expect, it } from 'vitest'
import type { Comment } from '../../../types/post'
import type { ServerThread } from './adapters'
import { markDeletedInPages, selectThreads, withMergedThreads, withMoreReplies, type ThreadPages } from './threadsCache'

function comment(id: string, p: Partial<Comment> = {}): Comment {
  return {
    id,
    rootCommentId: null,
    replyToCommentId: null,
    replyToAuthor: null,
    author: { id: 'h', name: '주말감자', kind: 'HUMAN' },
    body: `본문 ${id}`,
    status: 'ACTIVE',
    createdAt: '2026-10-30T05:00:00.123456Z',
    canDelete: false,
    ...p,
  }
}

function thread(id: string, replies: Comment[] = [], nextRepliesCursor: string | null = null): ServerThread {
  return { root: comment(id), replies, replyCount: replies.length, nextRepliesCursor }
}

const pages = (...list: { threads: ServerThread[]; nextCursor: string | null }[]): ThreadPages => ({
  pages: list,
  pageParams: list.map((_, i) => (i === 0 ? null : `c${i}`)),
})

describe('selectThreads', () => {
  it('페이지를 서버 순서로 잇고 마지막 페이지의 커서를 다음 커서로 쓴다', () => {
    const view = selectThreads(pages({ threads: [thread('a')], nextCursor: 'c1' }, { threads: [thread('b')], nextCursor: null }))
    expect(view.threads.map((t) => t.root.id)).toEqual(['a', 'b'])
    expect(view.nextCursor).toBeNull()
  })

  it('구간이 겹쳐 같은 원댓글이 두 번 오면 먼저 온 것만 둔다', () => {
    const first = thread('a')
    const view = selectThreads(pages({ threads: [first], nextCursor: 'c1' }, { threads: [thread('a'), thread('b')], nextCursor: 'c2' }))
    expect(view.threads.map((t) => t.root.id)).toEqual(['a', 'b'])
    expect(view.threads[0]).toBe(first)
    expect(view.nextCursor).toBe('c2')
  })
})

describe('markDeletedInPages', () => {
  it('모든 페이지의 원댓글·답글에 삭제를 적용하고 커서와 페이지 구조는 그대로 둔다', () => {
    const data = pages(
      { threads: [thread('a')], nextCursor: 'c1' },
      { threads: [thread('b', [comment('r', { rootCommentId: 'b' })], 'rc')], nextCursor: null },
    )
    const next = markDeletedInPages(data, new Set(['a', 'r']))
    expect(next.pages[0].threads[0].root).toMatchObject({ status: 'DELETED', body: null })
    expect(next.pages[1].threads[0].replies[0]).toMatchObject({ status: 'DELETED', body: null })
    expect(next.pages[1].threads[0].nextRepliesCursor).toBe('rc')
    expect(next.pages.map((p) => p.nextCursor)).toEqual(['c1', null])
    expect(next.pageParams).toBe(data.pageParams)
  })
})

describe('withMergedThreads', () => {
  it('기존 원댓글은 제자리에서 교체하고 새 원댓글은 마지막 페이지 끝에 붙인다', () => {
    const data = pages({ threads: [thread('a')], nextCursor: 'c1' }, { threads: [thread('b')], nextCursor: null })
    const reply = comment('r', { rootCommentId: 'a', replyToCommentId: 'a' })
    const merged = [thread('a', [reply]), thread('b'), thread('n')]
    const next = withMergedThreads(data, merged)
    expect(next.pages[0].threads[0].replies).toEqual([reply])
    expect(next.pages[1].threads.map((t) => t.root.id)).toEqual(['b', 'n'])
    expect(next.pages[0].nextCursor).toBe('c1')
  })
})

describe('withMoreReplies', () => {
  const data = pages({ threads: [thread('a', [comment('r1', { rootCommentId: 'a' })], 'rc1'), thread('b')], nextCursor: null })

  it('요청한 커서가 지금 스레드의 다음 커서와 같으면 해당 스레드에만 붙이고 커서를 갱신한다', () => {
    const next = withMoreReplies(data, 'a', 'rc1', { replies: [comment('r2', { rootCommentId: 'a' })], nextCursor: null })
    const [a, b] = next.pages[0].threads
    expect(a.replies.map((c) => c.id)).toEqual(['r1', 'r2'])
    expect(a.nextRepliesCursor).toBeNull()
    expect(b).toBe(data.pages[0].threads[1])
  })

  it('이미 있는 답글 id 는 건너뛴다', () => {
    const next = withMoreReplies(data, 'a', 'rc1', { replies: [comment('r1', { rootCommentId: 'a' }), comment('r2', { rootCommentId: 'a' })], nextCursor: 'rc2' })
    expect(next.pages[0].threads[0].replies.map((c) => c.id)).toEqual(['r1', 'r2'])
    expect(next.pages[0].threads[0].nextRepliesCursor).toBe('rc2')
  })

  it('목록을 다시 읽어 커서가 달라졌다면 낡은 응답은 버린다', () => {
    const next = withMoreReplies(data, 'a', 'old-cursor', { replies: [comment('r2', { rootCommentId: 'a' })], nextCursor: null })
    expect(next.pages[0].threads[0].replies.map((c) => c.id)).toEqual(['r1'])
    expect(next.pages[0].threads[0].nextRepliesCursor).toBe('rc1')
  })
})
