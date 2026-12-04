import type { Comment } from '../../../types/post'
import type { ServerThread } from './adapters'
import { ApiError } from './api'

/** 서버 모드 삭제의 순수 규칙: 목록 패치, 오류 문구. 화면 상태와 분리해 vitest 로 시험한다. */

/** onDelete 의 결과. 실패 문구는 화면에 그대로 보인다(서버 message 가 아니라 아래 고정 문구). */
export type DeleteResult = { ok: true } | { ok: false; message: string }

function markDeleted(comment: Comment): Comment {
  // 계약 §3.3·ADR 0004: 본문은 비우고 id·작성자·답글 관계·시각은 유지한다.
  return { ...comment, status: 'DELETED', body: null, canDelete: false }
}

/** 삭제된 id 에 해당하는 댓글을 자리표시자로 바꾼다. 해당 없으면 같은 배열 항목을 그대로 둔다. */
export function markDeletedInList(comments: readonly Comment[], ids: ReadonlySet<string>): Comment[] {
  return comments.map((c) => (ids.has(c.id) && c.status !== 'DELETED' ? markDeleted(c) : c))
}

/**
 * 스레드 목록에서 삭제된 댓글을 자리표시자로 바꾼다(원댓글·답글 모두). 위치·커서·replyCount 는 건드리지 않는다:
 * 삭제된 원댓글도 서버가 같은 분류·자리에 두고 replyCount 는 자리표시자를 포함한다(계약 §3.2).
 */
export function markCommentsDeleted(threads: readonly ServerThread[], ids: ReadonlySet<string>): ServerThread[] {
  if (ids.size === 0) return [...threads]
  return threads.map((t) => {
    const root = markDeletedInList([t.root], ids)[0]
    const replies = markDeletedInList(t.replies, ids)
    return root === t.root && replies.every((r, i) => r === t.replies[i]) ? t : { ...t, root, replies }
  })
}

export interface DeleteFailure {
  message: string
  /** 목록이 서버와 어긋났다(권한·존재 여부가 화면과 다르다). 목록과 건수를 다시 읽는다. */
  refetch: boolean
}

const RETRY = '삭제하지 못했어요. 다시 시도해 주세요.'

/**
 * 서버가 보낸 message 는 쓰지 않고 상황별 고정 문구로 바꾼다. 연결 실패·타임아웃·5xx 는 같은 요청을 다시 보내도 안전하다
 * (삭제는 멱등이라 응답이 유실돼 다시 보내면 204 로 흡수된다).
 */
export function mapDeleteError(error: unknown): DeleteFailure {
  if (!(error instanceof ApiError)) return { message: RETRY, refetch: false }
  const { status, code } = error
  if (status === null || status >= 500 || error.kind === 'bad-response') return { message: RETRY, refetch: false }
  if (status === 403) return { message: '삭제할 수 없는 댓글이에요.', refetch: true }
  if (status === 404 && code === 'COMMENT_NOT_FOUND') return { message: '이미 없는 댓글이에요.', refetch: true }
  if (status === 401) return { message: '지금은 삭제할 수 없어요.', refetch: false }
  return { message: RETRY, refetch: false }
}
