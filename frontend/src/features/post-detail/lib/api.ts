import type { CommentFilter } from './commentView'
import {
  toActiveAiJobs,
  toAiJob,
  toCreated,
  toReplyPage,
  toServerPost,
  toThreadPage,
  type AiJob,
  type CreatedComment,
  type ReplyPage,
  type PostWithCounts,
  type ThreadPage,
} from './adapters'

/** 서버 API 호출. 로컬 개발에서는 Vite 프록시가 /api 를 백엔드로 넘긴다(vite.config.ts). */
const BASE = '/api/v1'

export type ApiErrorKind = 'not-found' | 'network' | 'server' | 'bad-response'

export class ApiError extends Error {
  constructor(
    readonly kind: ApiErrorKind,
    readonly status: number | null,
    readonly code: string | null,
    readonly requestId: string | null,
  ) {
    super(`API ${kind}${status ? ` ${status}` : ''}${code ? ` ${code}` : ''}`)
    this.name = 'ApiError'
  }
}

/** 오류 본문에서 code 만 꺼낸다. 본문이 서버 형식이 아니면(프록시 오류 등) null. */
function errorCode(body: unknown): string | null {
  if (typeof body !== 'object' || body === null) return null
  const error = (body as { error?: unknown }).error
  if (typeof error !== 'object' || error === null) return null
  const code = (error as { code?: unknown }).code
  return typeof code === 'string' ? code : null
}

/**
 * 쓰기 요청이 응답 없이 오래 걸리면 끊는다. 끊어도 서버는 커밋했을 수 있어 같은 요청을 다시 보내는 것이 정답이다
 * (등록은 같은 Idempotency-Key 로, 삭제는 멱등이라 키 없이).
 */
const WRITE_TIMEOUT_MS = 15_000

interface ReqInit {
  method: 'GET' | 'POST' | 'DELETE'
  /** 중단 신호. 쓰기는 화면 이동으로 중단하지 않으므로 넘기지 않고 타임아웃만 건다. */
  signal?: AbortSignal
  headers?: Record<string, string>
  body?: string
}

export function isAbort(e: unknown): boolean {
  return e instanceof DOMException && e.name === 'AbortError'
}

async function request(path: string, init: ReqInit): Promise<unknown> {
  const signal = init.signal ?? AbortSignal.timeout(WRITE_TIMEOUT_MS)
  let response: Response
  try {
    response = await fetch(`${BASE}${path}`, {
      method: init.method,
      signal,
      headers: { Accept: 'application/json', ...init.headers },
      body: init.body,
    })
  } catch (e) {
    if (isAbort(e)) throw e
    throw new ApiError('network', null, null, null) // 타임아웃(TimeoutError)·연결 실패
  }
  const requestId = response.headers.get('X-Request-Id')
  // 204 는 본문이 없는 성공이다(삭제). 기존 JSON 응답(200·201)은 영향이 없고, 200 인데 JSON 이 아니면 아래에서 그대로 bad-response 다.
  if (response.status === 204) return null
  let body: unknown = null
  try {
    body = await response.json()
  } catch (e) {
    if (isAbort(e)) throw e
    if (response.ok) throw new ApiError('bad-response', response.status, null, requestId)
  }
  if (response.ok) return body
  const kind: ApiErrorKind = response.status === 404 ? 'not-found' : 'server'
  throw new ApiError(kind, response.status, errorCode(body), requestId)
}

const getJson = (path: string, signal: AbortSignal) => request(path, { method: 'GET', signal })

function query(params: Record<string, string | null | undefined>): string {
  const entries = Object.entries(params).filter((entry): entry is [string, string] => !!entry[1])
  return entries.length === 0 ? '' : `?${new URLSearchParams(entries)}`
}

export async function fetchPost(postId: string, signal: AbortSignal): Promise<PostWithCounts> {
  return toServerPost(await getJson(`/posts/${encodeURIComponent(postId)}`, signal))
}

export async function fetchThreads(
  postId: string,
  filter: CommentFilter,
  cursor: string | null,
  signal: AbortSignal,
): Promise<ThreadPage> {
  const authorKind = filter === 'all' ? null : filter.toUpperCase()
  return toThreadPage(
    await getJson(`/posts/${encodeURIComponent(postId)}/threads${query({ authorKind, cursor })}`, signal),
  )
}

export async function fetchReplies(rootId: string, cursor: string | null, signal: AbortSignal): Promise<ReplyPage> {
  return toReplyPage(await getJson(`/comments/${encodeURIComponent(rootId)}/replies${query({ cursor })}`, signal))
}

/**
 * 댓글·답글 등록(POST). 본문은 가공하지 않고 그대로 보낸다(서버가 정규화·검증의 권위).
 * 같은 key 로 같은 내용을 다시 보내면 서버가 첫 결과를 돌려준다(201 → 200).
 */
export async function createComment(
  postId: string,
  input: { body: string; replyToCommentId: string | null },
  idempotencyKey: string,
): Promise<CreatedComment> {
  return toCreated(
    await request(`/posts/${encodeURIComponent(postId)}/comments`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': idempotencyKey },
      body: JSON.stringify(input),
    }),
  )
}

/** AI 작업 단건 조회. 작업이 없거나 남의 작업이면 404 JOB_NOT_FOUND 로 같다(not-found). */
export async function fetchAiJob(jobId: string, signal: AbortSignal): Promise<AiJob> {
  return toAiJob(await getJson(`/ai-reply-jobs/${encodeURIComponent(jobId)}`, signal))
}

/**
 * 이 게시글에서 내 진행 중(QUEUED·RUNNING) 작업 목록. 새로고침 뒤 복구에 쓴다.
 * 이미 끝난 작업은 포함되지 않으므로 종료된 작업을 모두 복원하는 수단이 아니다(전체 이력 조회는 제공되지 않는다).
 */
export async function fetchActiveAiJobs(postId: string, signal: AbortSignal): Promise<AiJob[]> {
  return toActiveAiJobs(await getJson(`/posts/${encodeURIComponent(postId)}/ai-reply-jobs${query({ activeOnly: 'true' })}`, signal))
}

/** 댓글 삭제(DELETE). 본문·Content-Type 없이 보낸다(JSON 전용 필터는 본문이 없는 요청을 통과시킨다). 이미 삭제된 본인 댓글도 204 다. */
export async function deleteComment(commentId: string): Promise<void> {
  await request(`/comments/${encodeURIComponent(commentId)}`, { method: 'DELETE' })
}
