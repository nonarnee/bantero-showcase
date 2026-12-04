import type { Comment } from '../../../types/post'
import type { ServerThread } from './adapters'
import { ApiError } from './api'
import type { CommentFilter } from './commentView'
import type { ServerDraft } from './draftStorage'

/** 서버 모드 등록의 순수 규칙: 멱등 키 재사용, 등록 후 병합 대 재조회, 오류 문구. 화면 상태와 분리해 vitest 로 시험한다. */

export interface SubmitKey {
  key: string
  /** 이 키로 보낸(또는 보내려던) 내용. 달라지면 같은 키를 재사용하지 않는다. */
  body: string
  replyToCommentId: string | null
}

/**
 * 같은 내용(본문·답글 대상)이면 저장된 키를 재사용하고, 편집했거나 키가 없으면 새로 만든다(IMPLEMENTATION §5.2).
 * 비교는 서버 정규화 이전의 원문 기준이다. 편집으로 새 키를 쓰면 새 댓글이 되지만 사용자가 편집한 것이라 의도와 맞다.
 */
export function resolveSubmitKey(
  saved: SubmitKey | null,
  current: { body: string; replyToCommentId: string | null },
  newKey: () => string,
): SubmitKey {
  if (saved && saved.body === current.body && saved.replyToCommentId === current.replyToCommentId) return saved
  return { key: newKey(), body: current.body, replyToCommentId: current.replyToCommentId }
}

export type CreatedPlan =
  | { kind: 'merge'; threads: ServerThread[] }
  /** resetFilter: 필터를 '전체'로 바꿔 처음부터 다시 읽는다. */
  | { kind: 'refetch'; resetFilter: boolean }

/**
 * 등록 응답을 지금 목록에 병합할지 다시 읽을지 정한다(계약 §3.2).
 * 병합은 받은 구간이 끝까지 이어져 있을 때만 서버 순서와 어긋나지 않는다:
 * - 원댓글: 필터가 '전체'가 아니면 항상 '전체'로 바꿔 처음부터 다시 읽는다(IMPLEMENTATION §1.1: 제출 성공 시 필터를 전체로).
 *   '전체'에서는 목록 끝이어야 병합할 수 있다(nextCursor 없음).
 * - 답글: 그 스레드의 답글이 끝까지 와 있고(nextRepliesCursor 없음) 직접 부모가 로드돼 있어야 한다.
 * 답글은 필터를 바꾸지 않는다: 필터는 원댓글 작성자 기준이라 답글은 어떤 필터에서든 자기 스레드 안에 보이고, 보던 대화에 머문다.
 * 이미 목록에 있는 id(같은 키 재생 등)는 그대로 둔다.
 */
export function planAfterCreate(
  threads: readonly ServerThread[],
  nextCursor: string | null,
  filter: CommentFilter,
  created: Comment,
): CreatedPlan {
  if (created.rootCommentId === null) {
    if (filter !== 'all') return { kind: 'refetch', resetFilter: true }
    if (nextCursor !== null) return { kind: 'refetch', resetFilter: false }
    if (threads.some((t) => t.root.id === created.id)) return { kind: 'merge', threads: [...threads] }
    return {
      kind: 'merge',
      threads: [...threads, { root: created, replies: [], replyCount: 0, nextRepliesCursor: null }],
    }
  }
  const thread = threads.find((t) => t.root.id === created.rootCommentId)
  if (!thread || thread.nextRepliesCursor !== null) return { kind: 'refetch', resetFilter: false }
  const loadedIds = new Set([thread.root.id, ...thread.replies.map((r) => r.id)])
  if (loadedIds.has(created.id)) return { kind: 'merge', threads: [...threads] }
  if (created.replyToCommentId === null || !loadedIds.has(created.replyToCommentId)) {
    return { kind: 'refetch', resetFilter: false }
  }
  return {
    kind: 'merge',
    threads: threads.map((t) =>
      t === thread ? { ...t, replies: [...t.replies, created], replyCount: t.replyCount + 1 } : t,
    ),
  }
}

export interface SubmitFailure {
  message: string
  /** 같은 키로 다시 보내도 되는 일시적 실패(연결·타임아웃·5xx). 아니면 키를 버리고 새 키로 보낸다. */
  keepKey: boolean
  /** 답글 대상이 없어졌다. 대상 해제를 안내한다(등록 버튼은 그대로 두고, 자동으로 원댓글로 바꾸지도 않는다). */
  targetGone: boolean
}

const RETRY = '등록하지 못했어요. 다시 시도해 주세요.'

/** 서버가 보낸 message 는 쓰지 않고 상황별 고정 문구로 바꾼다. */
export function mapSubmitError(error: unknown): SubmitFailure {
  if (!(error instanceof ApiError)) return { message: RETRY, keepKey: false, targetGone: false }
  const { status, code } = error
  if (status === null || status >= 500 || error.kind === 'bad-response') {
    return { message: RETRY, keepKey: true, targetGone: false }
  }
  if (code === 'REPLY_TARGET_NOT_FOUND' || code === 'REPLY_TARGET_DELETED') {
    return {
      message: '답글을 달려던 댓글이 삭제됐거나 없어요. 대상을 해제하면 일반 댓글로 등록할 수 있어요.',
      keepKey: false,
      targetGone: true,
    }
  }
  if (code === 'VALIDATION_ERROR') {
    return {
      message: '내용을 확인해 주세요. 1~1,000자까지 입력할 수 있고, 보이지 않는 문자는 쓸 수 없어요.',
      keepKey: false,
      targetGone: false,
    }
  }
  if (code === 'UNAUTHENTICATED') return { message: '지금은 댓글을 쓸 수 없어요.', keepKey: false, targetGone: false }
  if (code === 'POST_NOT_FOUND') return { message: '게시글을 찾을 수 없어요.', keepKey: false, targetGone: false }
  return { message: RETRY, keepKey: false, targetGone: false }
}

/**
 * 등록이 성공한 뒤의 초안. 제출한 내용 그대로면 비우고, 요청 중에 더 입력했거나 답글 대상을 바꿨다면 그 입력은 남기고 키만 지운다.
 */
export function draftAfterCreate(draft: ServerDraft, submitted: SubmitKey): ServerDraft {
  const unchanged = draft.body === submitted.body && (draft.replyTo?.id ?? null) === submitted.replyToCommentId
  return unchanged ? { body: '', replyTo: null, submit: null } : { ...draft, submit: null }
}
