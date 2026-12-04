import { useQueries, useQuery } from '@tanstack/react-query'
import { useEffect, useRef, useState } from 'react'
import type { Comment } from '../../../types/post'
import type { AiJob, AiReply } from './adapters'
import { fetchActiveAiJobs, fetchAiJob } from './api'
import {
  NOT_SCHEDULED_COPY,
  FRESH_POLICY,
  MAX_ACTIVE_POLL_MS,
  POLL_INTERVAL_MS,
  afterFailure,
  afterSuccess,
  classifyPollError,
  isTerminalStatus,
  outcomeNotice,
  stoppedNotice,
  summarizePauses,
  type JobPolicy,
  type PauseReason,
} from './aiPolling'
import { queryKeys } from './queryKeys'

export interface AiReplyTracking {
  /** 폴링 중인(멈추지 않은) 진행 작업이 있다. */
  inProgress: boolean
  /** 마지막으로 끝난 작업의 실패 안내와 등록 응답의 한도 안내(NOT_SCHEDULED). 성공에는 별도 안내가 없다. 없으면 null. */
  outcome: string | null
  /** 어떤 작업을 더 확인하지 않는 이유 안내(권한·찾을 수 없음 등). 없으면 null. */
  stopped: string | null
  /** 자동 폴링이 멈춘 작업이 있을 때의 이유(게시글 단위로 하나로 묶음). 없으면 null. */
  paused: PauseReason | null
  /** 멈춘 작업들의 연속 실패 횟수 중 가장 큰 값(사용자에게 보여 줄 값). */
  failures: number
  /** 등록 응답의 aiReply 를 추적하기 시작한다. */
  track: (aiReply: AiReply | null) => void
  /** 멈춘 작업을 사용자가 직접 다시 시작한다. 그 작업들의 시간·실패 횟수만 0 으로 되돌리고 바로 한 번 읽는다. */
  checkNow: () => void
}

/**
 * AI 답글 진행 상태 추적(폴링 + 새로고침 후 복구). 백엔드 계약은 그대로이고 전역 QueryClient 기본값은 바꾸지 않는다 — 쿼리별 옵션으로만 켠다.
 * - 새로고침 복구: 마운트 때 진행 중 작업 목록(activeOnly)을 한 번 읽어 이어서 추적한다. 이미 끝난 작업(FAILED·SKIPPED·CANCELLED 등)은
 *   이 목록에 없어 복원되지 않는다(3단계에서 수용한 제한, 4단계 실제 AI 연동 전에 재검토).
 * - 작업별 폴링·정책: 5분 활성 시간과 연속 실패 횟수는 작업마다 따로 센다. 새 작업이 다른 작업의 제한을 되돌리지 않는다.
 * - 쿼리의 retry 는 끈다(명시). 연속 실패(연결·408·429·5xx·응답 이상)는 작업별로 따로 세어 3회면 그 작업을 멈춘다.
 * - 401·403·404 등은 자동으로 다시 시도하지 않고 추적을 끝내며 안내를 보인다.
 * - `refetchOnWindowFocus: 'always'` 는 이 폴링 쿼리에만 건다: 숨겨진 탭에서 돌아오면 즉시 다시 읽는다. 전역 기본값(꺼짐)은 그대로라
 *   게시글·댓글 조회는 포커스로 몰래 다시 읽지 않는다(ADR 0011).
 */
export function useAiReplyTracking(postId: string, onResultComment: (comment: Comment) => void): AiReplyTracking {
  const [activeIds, setActiveIds] = useState<string[]>([])
  const [policies, setPolicies] = useState<Record<string, JobPolicy>>({})
  const [outcome, setOutcome] = useState<string | null>(null)
  const [stopped, setStopped] = useState<string | null>(null)
  /** 작업별로 보이는 탭에서 폴링한 누적 시간. 5분에 닿을 때만 상태(paused)를 올리므로 매초 화면을 다시 그리지 않는다. */
  const elapsedMs = useRef(new Map<string, number>())
  /** 이 화면에서 이미 끝까지 처리한 작업 id. 목록 복구가 같은 작업을 다시 추적하지 않게 한다. */
  const handled = useRef(new Set<string>())
  const onResultRef = useRef(onResultComment)
  useEffect(() => {
    onResultRef.current = onResultComment
  })
  const activeRef = useRef(activeIds)
  const policiesRef = useRef(policies)
  useEffect(() => {
    activeRef.current = activeIds
    policiesRef.current = policies
  })

  const policyOf = (jobId: string): JobPolicy => policies[jobId] ?? FRESH_POLICY
  const patchPolicy = (jobId: string, change: (p: JobPolicy) => JobPolicy) =>
    setPolicies((all) => ({ ...all, [jobId]: change(all[jobId] ?? FRESH_POLICY) }))

  /** 이미 추적 중이거나 끝난 작업은 건드리지 않는다(그 작업의 시간·실패 횟수를 되돌리지 않는다). */
  function startTracking(ids: string[]) {
    const fresh = ids.filter((id) => !handled.current.has(id) && !activeRef.current.includes(id))
    if (fresh.length === 0) return
    fresh.forEach((id) => elapsedMs.current.set(id, 0))
    setActiveIds((current) => [...current, ...fresh.filter((id) => !current.includes(id))])
    setPolicies((all) => ({ ...all, ...Object.fromEntries(fresh.map((id) => [id, FRESH_POLICY])) }))
    activeRef.current = [...activeRef.current, ...fresh]
  }

  // 새로고침 복구: 진행 중 작업 목록을 한 번만 읽는다(폴링하지 않는다).
  const recovery = useQuery({
    queryKey: queryKeys.aiJobsActive(postId),
    queryFn: ({ signal }) => fetchActiveAiJobs(postId, signal),
    retry: false,
    refetchOnWindowFocus: false,
  })
  useEffect(() => {
    if (recovery.data) startTracking(recovery.data.map((job) => job.id))
    // startTracking 은 setState 와 ref 만 쓰는 지역 함수다. 목록이 바뀔 때만 실행한다.
  }, [recovery.data])

  const jobQueries = useQueries({
    queries: activeIds.map((jobId) => ({
      queryKey: queryKeys.aiJob(postId, jobId),
      queryFn: async ({ signal }: { signal: AbortSignal }): Promise<AiJob> => {
        try {
          const job = await fetchAiJob(jobId, signal)
          patchPolicy(jobId, afterSuccess)
          return job
        } catch (error) {
          if (classifyPollError(error) === 'count') patchPolicy(jobId, afterFailure) // 이 작업의 연속 실패만 센다
          throw error
        }
      },
      retry: false,
      refetchIntervalInBackground: false, // 숨겨진 탭에서는 멈춘다(라이브러리 기본값에 기대지 않고 명시)
      enabled: policyOf(jobId).paused === null,
      refetchInterval: (query: { state: { data: AiJob | undefined } }) =>
        query.state.data && isTerminalStatus(query.state.data.status) ? false : POLL_INTERVAL_MS,
      // 폴링 쿼리에만 건다(전역 기본값은 꺼진 채): 숨겨진 탭에서 돌아오면 지연 없이 최신 진행 상태를 보인다. 이유는 ADR 0011 "추가 결정".
      refetchOnWindowFocus: 'always' as const,
    })),
  })

  // 최종 상태에 닿았거나 더 확인할 수 없는 작업을 정리한다. 작업마다 한 번만 처리한다.
  useEffect(() => {
    activeIds.forEach((jobId, index) => {
      const query = jobQueries[index]
      if (!query || handled.current.has(jobId)) return
      const job = query.data
      if (job && isTerminalStatus(job.status)) {
        handled.current.add(jobId)
        setActiveIds((ids) => ids.filter((id) => id !== jobId))
        const notice = outcomeNotice(job)
        if (notice) setOutcome(notice) // 안내가 없는 종료(SUCCEEDED·SKIPPED·CANCELLED)가 다른 작업의 실패 안내를 지우지 않게 한다
        if (job.status === 'SUCCEEDED' && job.resultComment) onResultRef.current(job.resultComment)
        return
      }
      const kind = query.error ? classifyPollError(query.error) : null
      if (kind === 'forbidden' || kind === 'not-found' || kind === 'unexpected') {
        handled.current.add(jobId) // 자동으로 다시 시도하지 않는다
        setActiveIds((ids) => ids.filter((id) => id !== jobId))
        setStopped(stoppedNotice(kind))
      }
    })
  })

  // 작업별 활성 시간: 보이는 탭에서 폴링 중인(멈추지 않은) 작업만 센다. 5분에 닿은 작업만 멈춘다.
  const polling = activeIds.some((id) => policyOf(id).paused === null)
  useEffect(() => {
    if (!polling) return
    const timer = setInterval(() => {
      if (document.visibilityState !== 'visible') return
      const due: string[] = []
      activeRef.current.forEach((id) => {
        if (policiesRef.current[id]?.paused) return
        const ms = (elapsedMs.current.get(id) ?? 0) + 1_000
        elapsedMs.current.set(id, ms)
        if (ms >= MAX_ACTIVE_POLL_MS) due.push(id)
      })
      if (due.length > 0) setPolicies((all) => ({ ...all, ...Object.fromEntries(due.map((id) => [id, { ...(all[id] ?? FRESH_POLICY), paused: 'timeout' as const }])) }))
    }, 1_000)
    return () => clearInterval(timer)
  }, [polling])

  function track(aiReply: AiReply | null) {
    // 이미 끝까지 처리한 작업의 멱등 재생 응답(복구 목록이 먼저 처리한 뒤 같은 jobId 가 늦게 오는 경우): 새 정보가 없으므로
    // 기존 안내와 추적 상태를 그대로 둔다(추가 조회 없음). 일반 댓글(aiReply 없음)과 새 jobId 는 아래 정상 경로를 탄다.
    if (aiReply?.jobId && handled.current.has(aiReply.jobId)) return
    // 새 댓글 등록(AI 와 무관한 댓글, aiReply 없음 포함)마다 이전 종료 안내를 지운다. 추적 중인 작업·폴링 상태(policies)는 건드리지 않는다.
    setOutcome(null)
    setStopped(null)
    if (!aiReply) return
    if (aiReply.status === 'NOT_SCHEDULED') {
      setOutcome(aiReply.reason === 'BUDGET_LIMIT' ? NOT_SCHEDULED_COPY : null)
      return
    }
    // 재생 응답의 최종 상태(SUCCEEDED 등)도 작업을 한 번 읽어 결과를 얻는다.
    if (aiReply.jobId) startTracking([aiReply.jobId])
  }

  /** 멈춘 작업만 다시 시작한다(다른 작업의 시간·실패 횟수는 그대로). */
  function checkNow() {
    const pausedIds = activeIds.filter((id) => policyOf(id).paused !== null)
    pausedIds.forEach((id) => elapsedMs.current.set(id, 0))
    setPolicies((all) => ({ ...all, ...Object.fromEntries(pausedIds.map((id) => [id, FRESH_POLICY])) }))
    activeIds.forEach((id, index) => {
      if (pausedIds.includes(id)) void jobQueries[index]?.refetch()
    })
  }

  const summary = summarizePauses(activeIds.map(policyOf))
  return { inProgress: polling, outcome, stopped, paused: summary.paused, failures: summary.failures, track, checkNow }
}
