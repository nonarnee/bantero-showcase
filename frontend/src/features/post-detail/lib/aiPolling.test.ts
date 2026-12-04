import { describe, expect, it } from 'vitest'
import { ApiShapeError } from './adapters'
import { ApiError } from './api'
import {
  NOT_SCHEDULED_COPY,
  FRESH_POLICY,
  MAX_ACTIVE_POLL_MS,
  MAX_CONSECUTIVE_FAILURES,
  POLL_INTERVAL_MS,
  classifyPollError,
  isActiveStatus,
  isTerminalStatus,
  outcomeNotice,
  pausedNotice,
  afterFailure,
  afterSuccess,
  stoppedNotice,
  summarizePauses,
} from './aiPolling'

describe('폴링 정책 값', () => {
  it('약 3초, 활성 누적 5분, 연속 실패 3회(CEO 승인 2026-11-11)', () => {
    expect(POLL_INTERVAL_MS).toBe(3_000)
    expect(MAX_ACTIVE_POLL_MS).toBe(300_000)
    expect(MAX_CONSECUTIVE_FAILURES).toBe(3)
  })

  it('진행 중은 QUEUED·RUNNING 뿐이고 나머지는 모두 최종 상태다', () => {
    expect((['QUEUED', 'RUNNING'] as const).every(isActiveStatus)).toBe(true)
    expect((['SUCCEEDED', 'SKIPPED', 'CANCELLED', 'FAILED'] as const).every(isTerminalStatus)).toBe(true)
  })
})

describe('classifyPollError', () => {
  it('연결 실패·응답 이상·5xx 는 연속 실패로 센다', () => {
    expect(classifyPollError(new ApiError('network', null, null, null))).toBe('count')
    expect(classifyPollError(new ApiError('bad-response', 200, null, null))).toBe('count')
    expect(classifyPollError(new ApiError('server', 500, 'INTERNAL', null))).toBe('count')
    expect(classifyPollError(new ApiError('server', 503, null, null))).toBe('count')
    expect(classifyPollError(new ApiShapeError('aiJob.status'))).toBe('count')
  })

  it('429·408 은 멈출 일이 아니라 늦춰 다시 볼 일이라 연속 실패로 센다', () => {
    expect(classifyPollError(new ApiError('server', 429, 'TOO_MANY', null))).toBe('count')
    expect(classifyPollError(new ApiError('server', 408, null, null))).toBe('count')
  })

  it('401·403 은 forbidden, 404 는 not-found, 그 밖의 4xx 는 unexpected — 자동으로 다시 시도하지 않는 종료다', () => {
    expect(classifyPollError(new ApiError('server', 401, 'UNAUTHENTICATED', null))).toBe('forbidden')
    expect(classifyPollError(new ApiError('server', 403, 'FORBIDDEN', null))).toBe('forbidden')
    expect(classifyPollError(new ApiError('not-found', 404, 'JOB_NOT_FOUND', null))).toBe('not-found')
    expect(classifyPollError(new ApiError('server', 400, 'VALIDATION_ERROR', null))).toBe('unexpected')
    expect(classifyPollError(new ApiError('server', 409, null, null))).toBe('unexpected')
  })

  // 비교 연산자·범위 경계가 바뀌어도 잡히도록 분류 경계 바로 옆 상태 코드를 확인한다
  it.each([402, 405, 407, 410, 428, 430, 451, 499])('경계 옆 4xx %i 는 unexpected — 재시도·forbidden 으로 새지 않는다', (status) => {
    expect(classifyPollError(new ApiError('server', status, null, null))).toBe('unexpected')
  })

  it.each([500, 501, 599])('5xx 범위 %i 는 연속 실패로 센다', (status) => {
    expect(classifyPollError(new ApiError('server', status, null, null))).toBe('count')
  })

  it('중단·취소는 세지 않는다(abort)', () => {
    expect(classifyPollError(new DOMException('x', 'AbortError'))).toBe('abort')
    const cancelled = new Error('c')
    cancelled.name = 'CancelledError'
    expect(classifyPollError(cancelled)).toBe('abort')
  })
})

describe('안내 문구(기존 승인 문구 유지)', () => {
  it('NOT_SCHEDULED(등록 시점 한도 도달)와 FAILED(BUDGET_LIMIT)(접수 뒤 한도 실패)의 문구는 서로 다르다', () => {
    expect(NOT_SCHEDULED_COPY).toBe('지금은 AI 답글을 제공하지 않아요.')
    expect(outcomeNotice({ status: 'FAILED', failureCode: 'BUDGET_LIMIT' })).toBe('오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요.')
    expect(NOT_SCHEDULED_COPY).not.toBe(outcomeNotice({ status: 'FAILED', failureCode: 'BUDGET_LIMIT' }))
  })

  it('성공은 별도 안내가 없고(결과 댓글이 신호), 실패는 공개 코드별 문구', () => {
    expect(outcomeNotice({ status: 'SUCCEEDED', failureCode: null })).toBeNull()
    expect(outcomeNotice({ status: 'FAILED', failureCode: 'BUDGET_LIMIT' })).toBe('오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요.')
    expect(outcomeNotice({ status: 'FAILED', failureCode: 'GENERATION_FAILED' })).toBe('AI 답글을 불러오지 못했어요.')
    expect(outcomeNotice({ status: 'FAILED', failureCode: 'SOMETHING_NEW' })).toBe('AI 답글을 불러오지 못했어요.')
  })

  it('SKIPPED·CANCELLED 에는 실패 안내를 표시하지 않는다', () => {
    expect(outcomeNotice({ status: 'SKIPPED', failureCode: null })).toBeNull()
    expect(outcomeNotice({ status: 'CANCELLED', failureCode: null })).toBeNull()
  })

  it('5분 중지 안내는 서버 작업 실패를 뜻하지 않는다고 밝히고, 연속 실패 안내는 횟수를 보여 준다', () => {
    expect(pausedNotice('timeout', 0)).toContain('실패했다는 뜻은 아니에요')
    expect(pausedNotice('errors', 3)).toContain('연속 3회')
  })
})

describe('작업별 정책 상태', () => {
  it('연속 실패는 3회째에 그 작업을 멈추고, 성공하면 0 으로 되돌아간다', () => {
    const two = afterFailure(afterFailure(FRESH_POLICY))
    expect(two).toEqual({ failures: 2, paused: null })
    expect(afterFailure(two)).toEqual({ failures: 3, paused: 'errors' })
    expect(afterSuccess(two)).toEqual({ failures: 0, paused: null })
  })

  it('이미 시간 초과로 멈춘 작업의 멈춤 이유는 실패가 쌓여도 바뀌지 않는다', () => {
    expect(afterFailure({ failures: 5, paused: 'timeout' }).paused).toBe('timeout')
  })

  it('멈춘 작업들은 게시글 단위 안내 하나로 묶인다: 연결 실패가 있으면 그 안내와 가장 큰 횟수, 아니면 시간 초과', () => {
    expect(summarizePauses([FRESH_POLICY, { failures: 1, paused: null }])).toEqual({ paused: null, failures: 0 })
    expect(summarizePauses([{ failures: 0, paused: 'timeout' }])).toEqual({ paused: 'timeout', failures: 0 })
    expect(summarizePauses([{ failures: 0, paused: 'timeout' }, { failures: 3, paused: 'errors' }, { failures: 4, paused: 'errors' }])).toEqual({
      paused: 'errors',
      failures: 4,
    })
  })

  it('종료 안내는 이유별 문구이고 자동으로 다시 확인하지 않는다고 밝힌다', () => {
    expect(stoppedNotice('forbidden')).toContain('권한')
    expect(stoppedNotice('not-found')).toContain('찾을 수 없어요')
    expect(stoppedNotice('unexpected')).toContain('확인하지 못했어요')
    for (const r of ['forbidden', 'not-found', 'unexpected'] as const) expect(stoppedNotice(r)).toContain('자동으로 다시 확인하지 않아요')
  })
})
