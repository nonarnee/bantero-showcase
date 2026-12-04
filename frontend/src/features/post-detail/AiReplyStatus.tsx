import { PROGRESS_COPY, pausedNotice } from './lib/aiPolling'
import type { AiReplyTracking } from './lib/useAiReplyTracking'
import styles from './AiReplyStatus.module.css'

/**
 * AI 답글 진행 상태 안내. 댓글 등록·삭제 안내(announcement)와 별개의 알림 영역이라 서로 덮어쓰지 않는다.
 * 자동 확인이 멈추면(5분 경과 또는 연속 3회 실패) 사용자가 직접 상태를 확인하는 버튼을 보인다. 이것은 서버 작업의 실패를 뜻하지 않는다.
 */
type Props = Pick<AiReplyTracking, 'inProgress' | 'outcome' | 'stopped' | 'paused' | 'failures' | 'checkNow'>

/** 안내 줄의 종류. React key 로 쓴다 — 문구가 같아도 종류가 다르면 서로 다른 줄이다. */
type NoticeKind = 'progress' | 'outcome' | 'paused' | 'stopped'

/**
 * 게시글 단위 안내 줄 목록. 한 줄이 다른 줄을 가리지 않는다: 지금 진행 중인 작업과 끝난 작업의 안내(실패·한도)가 먼저,
 * 그 다음에 자동 확인이 멈췄다는 안내(버튼 포함)와 더 확인하지 않는 이유가 온다. 오래된 종료 안내는 새 댓글 등록 때 지워진다.
 * 종류마다 최대 한 줄이다(여러 작업의 상태는 훅이 게시글 단위 하나로 묶어 넘긴다). 그래서 key 는 문구가 아니라 종류다.
 */
function noticeLines({ paused, failures, stopped, inProgress, outcome }: Props): { kind: NoticeKind; text: string }[] {
  const lines: { kind: NoticeKind; text: string | null }[] = [
    { kind: 'progress', text: inProgress ? PROGRESS_COPY : null },
    { kind: 'outcome', text: outcome },
    { kind: 'paused', text: paused ? pausedNotice(paused, failures) : null },
    { kind: 'stopped', text: stopped },
  ]
  return lines.filter((line): line is { kind: NoticeKind; text: string } => Boolean(line.text))
}

export function AiReplyStatus({ ai }: { ai: Props }) {
  const lines = noticeLines(ai)
  return (
    <div className={styles.aiStatus}>
      <div role="status" aria-live="polite" className={styles.text}>
        {lines.map((line) => (
          <p key={line.kind}>{line.text}</p>
        ))}
      </div>
      {ai.paused && (
        <button type="button" className={styles.action} onClick={ai.checkNow}>
          상태 확인
        </button>
      )}
    </div>
  )
}
