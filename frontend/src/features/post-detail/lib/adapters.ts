import type { Author, AuthorKind, Comment, CommentStatus, Post } from '../../../types/post'

/** 서버 응답을 화면 모델로 바꾼다(계약 stage2-api-db.md §3). 응답 형태가 계약과 다르면 ApiShapeError 로 알린다. */
export class ApiShapeError extends Error {
  constructor(what: string) {
    super(`서버 응답 형태가 올바르지 않아요: ${what}`)
    this.name = 'ApiShapeError'
  }
}

export interface Counts {
  all: number
  human: number
  ai: number
}

export interface PostWithCounts {
  post: Post
  /** 삭제되지 않은 모든 댓글(원댓글+답글) 수. */
  commentTotal: number
  /** 원댓글 작성자 기준 대화 수. */
  threadCounts: Counts
}

export interface ServerThread {
  root: Comment
  replies: Comment[]
  /** 삭제된 자리표시자를 포함한 스레드 답글 수. */
  replyCount: number
  nextRepliesCursor: string | null
}

export interface ThreadPage {
  threads: ServerThread[]
  nextCursor: string | null
}

export interface ReplyPage {
  replies: Comment[]
  nextCursor: string | null
}

type Obj = Record<string, unknown>

function obj(value: unknown, what: string): Obj {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) throw new ApiShapeError(what)
  return value as Obj
}

function str(o: Obj, key: string, what: string): string {
  const v = o[key]
  if (typeof v !== 'string') throw new ApiShapeError(`${what}.${key}`)
  return v
}

function strOrNull(o: Obj, key: string, what: string): string | null {
  const v = o[key]
  if (v === null || v === undefined) return null
  if (typeof v !== 'string') throw new ApiShapeError(`${what}.${key}`)
  return v
}

function num(o: Obj, key: string, what: string): number {
  const v = o[key]
  if (typeof v !== 'number' || !Number.isFinite(v)) throw new ApiShapeError(`${what}.${key}`)
  return v
}

function list(o: Obj, key: string, what: string): unknown[] {
  const v = o[key]
  if (!Array.isArray(v)) throw new ApiShapeError(`${what}.${key}`)
  return v
}

function toAuthor(value: unknown, what: string): Author {
  const o = obj(value, what)
  const kind = str(o, 'kind', what)
  if (kind !== 'HUMAN' && kind !== 'AI') throw new ApiShapeError(`${what}.kind`)
  // avatarUrl 은 쓰지 않는다(화면은 이니셜 아바타).
  return { id: str(o, 'id', what), name: str(o, 'name', what), kind: kind as AuthorKind }
}

/** createdAt 은 문자열 그대로 둔다. 마이크로초 값을 Date 로 바꾸면 정밀도가 사라지고, 정렬은 서버 순서를 쓴다. */
export function toComment(value: unknown): Comment {
  const what = 'comment'
  const o = obj(value, what)
  const status = str(o, 'status', what)
  if (status !== 'ACTIVE' && status !== 'DELETED') throw new ApiShapeError(`${what}.status`)
  const replyTo = o.replyToAuthor
  return {
    id: str(o, 'id', what),
    rootCommentId: strOrNull(o, 'rootCommentId', what),
    replyToCommentId: strOrNull(o, 'replyToCommentId', what),
    replyToAuthor: replyTo === null || replyTo === undefined ? null : toAuthor(replyTo, `${what}.replyToAuthor`),
    author: toAuthor(o.author, `${what}.author`),
    // 삭제된 댓글은 본문이 null 이다. 작성자는 응답에 있어도 화면은 자리표시자만 보여 준다.
    body: strOrNull(o, 'body', what),
    status: status as CommentStatus,
    createdAt: str(o, 'createdAt', what),
    canDelete: o.canDelete === true,
  }
}

function toCounts(value: unknown, what: string): Counts {
  const o = obj(value, what)
  return { all: num(o, 'all', what), human: num(o, 'human', what), ai: num(o, 'ai', what) }
}

export function toServerPost(value: unknown): PostWithCounts {
  const what = 'post'
  const o = obj(value, what)
  const commentCounts = obj(o.commentCounts, `${what}.commentCounts`)
  return {
    post: {
      id: str(o, 'id', what),
      title: str(o, 'title', what),
      category: str(o, 'category', what),
      author: toAuthor(o.author, `${what}.author`),
      createdAt: str(o, 'createdAt', what),
      // 응답의 source 는 항상 null 이다(계약 §3.1). 샘플 표시는 isSample 로 한다.
      source: null,
      isSample: o.isSample === true,
      body: str(o, 'body', what),
    },
    commentTotal: num(commentCounts, 'total', `${what}.commentCounts`),
    threadCounts: toCounts(o.threadCounts, `${what}.threadCounts`),
  }
}

/** AI 작업 상태. 등록 응답의 aiReply 에서만 작업이 만들어지지 않은 NOT_SCHEDULED 가 추가로 온다. */
export type AiJobStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'SKIPPED' | 'CANCELLED' | 'FAILED'

const AI_JOB_STATUSES: readonly string[] = ['QUEUED', 'RUNNING', 'SUCCEEDED', 'SKIPPED', 'CANCELLED', 'FAILED']

/** 등록 응답의 aiReply(ADR 0009). reason 은 FAILED 의 공개 코드 또는 NOT_SCHEDULED 의 BUDGET_LIMIT 이다. */
export interface AiReply {
  status: AiJobStatus | 'NOT_SCHEDULED'
  jobId: string | null
  reason: string | null
}

export interface CreatedComment {
  comment: Comment
  /** 트리거가 아니거나 AI 모드가 꺼져 있으면 null. */
  aiReply: AiReply | null
}

function toAiJobStatus(o: Obj, what: string): AiJobStatus {
  const status = str(o, 'status', what)
  if (!AI_JOB_STATUSES.includes(status)) throw new ApiShapeError(`${what}.status`)
  return status as AiJobStatus
}

function toAiReply(value: unknown): AiReply | null {
  if (value === null || value === undefined) return null
  const what = 'aiReply'
  const o = obj(value, what)
  const status = str(o, 'status', what)
  if (status !== 'NOT_SCHEDULED' && !AI_JOB_STATUSES.includes(status)) throw new ApiShapeError(`${what}.status`)
  return { status: status as AiReply['status'], jobId: strOrNull(o, 'jobId', what), reason: strOrNull(o, 'reason', what) }
}

export function toCreated(value: unknown): CreatedComment {
  const o = obj(value, 'created')
  return { comment: toComment(o.comment), aiReply: toAiReply(o.aiReply) }
}

/** AI 작업 조회 응답(공개 필드 다섯 개). resultComment 는 SUCCEEDED 일 때만, failureCode 는 FAILED 일 때만 값이 있다. */
export interface AiJob {
  id: string
  triggerCommentId: string
  status: AiJobStatus
  resultComment: Comment | null
  failureCode: string | null
}

export function toAiJob(value: unknown): AiJob {
  const what = 'aiJob'
  const o = obj(value, what)
  return {
    id: str(o, 'id', what),
    triggerCommentId: str(o, 'triggerCommentId', what),
    status: toAiJobStatus(o, what),
    resultComment: o.resultComment === null || o.resultComment === undefined ? null : toComment(o.resultComment),
    failureCode: strOrNull(o, 'failureCode', what),
  }
}

export function toActiveAiJobs(value: unknown): AiJob[] {
  return list(obj(value, 'aiJobs'), 'items', 'aiJobs').map(toAiJob)
}

function toThread(value: unknown): ServerThread {
  const what = 'thread'
  const o = obj(value, what)
  return {
    root: toComment(o.root),
    replies: list(o, 'replies', what).map(toComment),
    replyCount: num(o, 'replyCount', what),
    nextRepliesCursor: strOrNull(o, 'nextRepliesCursor', what),
  }
}

export function toThreadPage(value: unknown): ThreadPage {
  const what = 'threads'
  const o = obj(value, what)
  return { threads: list(o, 'items', what).map(toThread), nextCursor: strOrNull(o, 'nextCursor', what) }
}

export function toReplyPage(value: unknown): ReplyPage {
  const what = 'replies'
  const o = obj(value, what)
  return { replies: list(o, 'items', what).map(toComment), nextCursor: strOrNull(o, 'nextCursor', what) }
}

/** 이미 있는 id 는 건너뛰고 서버 순서대로 덧붙인다(같은 커서 구간이 겹쳐 와도 중복 표시하지 않는다). */
export function appendUnique<T>(current: readonly T[], incoming: readonly T[], idOf: (item: T) => string): T[] {
  const seen = new Set(current.map(idOf))
  return [...current, ...incoming.filter((item) => !seen.has(idOf(item)))]
}
