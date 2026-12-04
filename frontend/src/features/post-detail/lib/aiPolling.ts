import { ApiError } from './api'
import { ApiShapeError, type AiJob, type AiJobStatus } from './adapters'

/**
 * AI 답글 진행 상태 폴링의 정책과 문구(CEO 승인 2026-11-11). 숫자·문구를 한곳에 둔다.
 * - 진행 중(QUEUED·RUNNING)인 작업만 약 3초 간격으로 읽고, 최종 상태가 되면 멈춘다.
 * - 숨겨진 탭에서는 일시중지하고(TanStack Query 의 refetchIntervalInBackground 기본값 false), 탭에 돌아오면 바로 다시 읽는다.
 * - 작업마다 실제 폴링 활성 누적 시간이 5분에 닿으면 그 작업의 자동 폴링을 멈춘다. 이것은 서버 작업의 실패가 아니다.
 *   시간은 작업이 추적되기 시작한 때부터 작업별로 센다: 새 댓글 등록(새 작업)이 다른 작업의 제한 시간을 되돌리지 않는다.
 * - 연결 오류·408·429·5xx 가 한 작업에서 연속 3회면 그 작업의 자동 폴링을 멈춘다(작업별로 센다). 쿼리의 자체 재시도(retry)는 끄고,
 *   연속 실패 횟수는 이 정책이 따로 센다. 사용자 안내는 게시글 단위로 하나로 묶는다.
 * - 401·403·404(JOB_NOT_FOUND)·그 밖의 4xx 는 자동으로 다시 시도하지 않고 그 작업의 추적을 끝내며 상태 안내를 보인다.
 */
export const POLL_INTERVAL_MS = 3_000
export const MAX_ACTIVE_POLL_MS = 5 * 60 * 1_000
export const MAX_CONSECUTIVE_FAILURES = 3

export type PauseReason = 'timeout' | 'errors'

/** 작업별 폴링 정책 상태. 멈춘 작업은 사용자가 상태 확인 버튼으로만 다시 시작한다. */
export interface JobPolicy {
  failures: number
  paused: PauseReason | null
}

export const FRESH_POLICY: JobPolicy = { failures: 0, paused: null }

/** 연속 실패 한 번을 더한다. 3회째면 이 작업의 자동 폴링을 멈춘다. */
export function afterFailure(policy: JobPolicy): JobPolicy {
  const failures = policy.failures + 1
  return { failures, paused: policy.paused ?? (failures >= MAX_CONSECUTIVE_FAILURES ? 'errors' : null) }
}

/** 성공하면 이 작업의 연속 실패를 0 으로 되돌린다(다른 작업의 횟수는 건드리지 않는다). */
export function afterSuccess(policy: JobPolicy): JobPolicy {
  return { ...policy, failures: 0 }
}

/** 게시글 단위 안내를 위해 멈춘 작업들을 하나로 묶는다. 연결 실패로 멈춘 작업이 있으면 그 안내를 먼저 보이고 횟수는 가장 큰 값을 쓴다. */
export function summarizePauses(policies: readonly JobPolicy[]): { paused: PauseReason | null; failures: number } {
  const paused = policies.filter((p) => p.paused !== null)
  if (paused.length === 0) return { paused: null, failures: 0 }
  const errors = paused.filter((p) => p.paused === 'errors')
  return errors.length > 0
    ? { paused: 'errors', failures: Math.max(...errors.map((p) => p.failures)) }
    : { paused: 'timeout', failures: 0 }
}

export function isActiveStatus(status: AiJobStatus): boolean {
  return status === 'QUEUED' || status === 'RUNNING'
}

export function isTerminalStatus(status: AiJobStatus): boolean {
  return !isActiveStatus(status)
}

/** 이 작업을 더 확인하지 않는 이유(자동 재시도 없음). 사용자에게 상태 안내를 보인다. */
export type StopReason = 'forbidden' | 'not-found' | 'unexpected'

/**
 * 폴링 중 오류가 어떻게 다뤄지는지.
 * - abort: 화면 이동·취소로 끝난 요청. 세지 않는다.
 * - count: 연결 실패·408·429·5xx·응답 형태 이상. 그 작업의 연속 실패로 센다.
 * - forbidden(401·403)·not-found(404)·unexpected(그 밖의 4xx): 자동으로 다시 시도하지 않고 추적을 끝낸다.
 */
export type PollErrorKind = 'abort' | 'count' | StopReason

export function classifyPollError(error: unknown): PollErrorKind {
  if (error instanceof DOMException && error.name === 'AbortError') return 'abort'
  if (error instanceof Error && error.name === 'CancelledError') return 'abort'
  if (error instanceof ApiShapeError) return 'count'
  if (error instanceof ApiError) {
    if (error.kind === 'network' || error.kind === 'bad-response') return 'count'
    if (error.status !== null && (error.status >= 500 || error.status === 429 || error.status === 408)) return 'count' // 429·408 은 멈출 일이 아니라 늦춰 다시 볼 일이다
    if (error.status === 401 || error.status === 403) return 'forbidden'
    if (error.kind === 'not-found') return 'not-found'
    return 'unexpected'
  }
  return 'count'
}

const FAILED_COPY: Record<string, string> = {
  BUDGET_LIMIT: '오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요.',
  GENERATION_FAILED: 'AI 답글을 불러오지 못했어요.',
}

/** 진행 안내 문구는 IMPLEMENTATION-v01.md §6.5 "상태별 UI"의 QUEUED/RUNNING 문구를 그대로 쓴다. */
export const PROGRESS_COPY = '나사가 답글을 준비하고 있어요.'
/** 등록 시점에 작업이 만들어지지 않은 경우(NOT_SCHEDULED/BUDGET_LIMIT). 접수 뒤 한도로 실패한 FAILED(BUDGET_LIMIT) 문구와 서로 다른 상태라 따로 둔다(계약 stage3-r-p1 §문구). */
export const NOT_SCHEDULED_COPY = '지금은 AI 답글을 제공하지 않아요.'

/** 최종 상태의 안내. SUCCEEDED 는 결과 댓글이 목록에 붙는 것이 신호라 별도 안내가 없고(IMPLEMENTATION §5.5 "상태 안내 제거"), SKIPPED·CANCELLED 는 실패가 아니므로 안내를 표시하지 않는다(null). */
export function outcomeNotice(job: Pick<AiJob, 'status' | 'failureCode'>): string | null {
  if (job.status === 'FAILED') return FAILED_COPY[job.failureCode ?? ''] ?? FAILED_COPY.GENERATION_FAILED
  return null
}

export function stoppedNotice(reason: StopReason): string {
  const what = { forbidden: 'AI 답글 상태를 확인할 권한이 없어요.', 'not-found': 'AI 답글 작업을 찾을 수 없어요.', unexpected: 'AI 답글 상태를 확인하지 못했어요.' }[reason]
  return `${what} 자동으로 다시 확인하지 않아요.`
}

export function pausedNotice(reason: PauseReason, failures: number): string {
  return reason === 'timeout'
    ? 'AI 답글 확인이 오래 걸리고 있어요. 서버 작업이 실패했다는 뜻은 아니에요. 아래 버튼으로 상태를 확인할 수 있어요.'
    : `AI 답글 상태를 확인하지 못했어요(연속 ${failures}회 실패). 자동 확인을 멈췄어요. 아래 버튼으로 다시 확인할 수 있어요.`
}
