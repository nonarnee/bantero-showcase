/** 서버 응답(계약 stage2-api-db.md §3)과 같은 모양의 시험 데이터. 어댑터가 읽는 형식 그대로 둔다. */

type Kind = 'HUMAN' | 'AI'

export const author = (id: string, name: string, kind: Kind = 'HUMAN') => ({ id, name, kind })

export const ME = author('me', '나')
export const OTHER = author('other', '다른 사람')
export const BOT = author('bot', '반테로봇', 'AI')

export interface CommentOptions {
  id: string
  body?: string | null
  by?: ReturnType<typeof author>
  rootCommentId?: string | null
  replyToCommentId?: string | null
  status?: 'ACTIVE' | 'DELETED'
  canDelete?: boolean
  createdAt?: string
}

export function comment({ id, body = `${id} 본문`, by = OTHER, rootCommentId = null, replyToCommentId = null, status = 'ACTIVE', canDelete = false, createdAt = '2026-10-30T00:00:00.000000Z' }: CommentOptions) {
  return { id, rootCommentId, replyToCommentId, replyToAuthor: null, author: by, body, status, createdAt, canDelete }
}

export function thread(root: ReturnType<typeof comment>, replies: ReturnType<typeof comment>[] = [], nextRepliesCursor: string | null = null) {
  return { root, replies, replyCount: replies.length, nextRepliesCursor }
}

export const threadPage = (items: ReturnType<typeof thread>[], nextCursor: string | null = null) => ({ items, nextCursor })

export const replyPage = (items: ReturnType<typeof comment>[], nextCursor: string | null = null) => ({ items, nextCursor })

export function postBody(total = 1, threadCounts = { all: 1, human: 1, ai: 0 }) {
  return {
    id: 'p1',
    title: '시험 게시글',
    category: '취미·기기',
    author: OTHER,
    createdAt: '2026-10-30T00:00:00.000000Z',
    body: '게시글 본문',
    isSample: false,
    commentCounts: { total },
    threadCounts,
  }
}
