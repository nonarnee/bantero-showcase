import { useEffect, useReducer, useRef } from 'react'
import type { Comment } from '../../types/post'
import { AuthorBadge } from './AuthorBadge'
import { formatTime } from './formatTime'
import { commentDomId } from './lib/commentView'
import type { DeleteResult } from './lib/delete'
import { DELETE_IDLE, deleteFlowReducer } from './lib/deleteFlow'
import styles from './CommentItem.module.css'

interface Props {
  comment: Comment
  /** 최상위 댓글은 0. 들여쓰기가 멈춘 깊이부터 깊이 라벨과 점선 연결선으로 계층을 표시한다. */
  depth: number
  depthCapped: boolean
  /** 원본 부모를 찾지 못해 원댓글 아래에 임시로 둔 답글. */
  parentUnresolved: boolean
  replying: boolean
  /** 없으면 답글 버튼을 그리지 않는다(읽기 전용 화면). */
  onReply?: (comment: Comment) => void
  /** 없으면 삭제 버튼을 그리지 않는다. 확인 단계는 이 컴포넌트가 가진다. 실패 문구는 그대로 보인다. */
  onDelete?: (comment: Comment) => Promise<DeleteResult>
}

const PARENT_UNRESOLVED_TEXT = '답글 대상 댓글을 불러오지 못했습니다'

export function CommentItem({ comment, depth, depthCapped, parentUnresolved, replying, onReply, onDelete }: Props) {
  const { author, replyToAuthor } = comment
  const [flow, dispatch] = useReducer(deleteFlowReducer, DELETE_IDLE)
  const deleteRef = useRef<HTMLButtonElement>(null)
  const cancelRef = useRef<HTMLButtonElement>(null)
  /** 더블클릭 방지: dispatch 는 다음 렌더에 반영되므로 요청 시작은 ref 로 동기 잠금한다. */
  const deleteLock = useRef(false)
  const prevStep = useRef(flow.step)
  // 확인이 열리면 안전한 '취소'로, 취소·Esc 로 닫히면 원래 삭제 버튼으로 포커스를 옮긴다. 요청 실패 뒤에는 포커스를 그대로 둔다.
  useEffect(() => {
    if (prevStep.current === 'idle' && flow.step === 'confirm') cancelRef.current?.focus()
    else if (prevStep.current === 'confirm' && flow.step === 'idle') deleteRef.current?.focus()
    prevStep.current = flow.step
  }, [flow.step])

  async function confirmDelete() {
    if (!onDelete || flow.step !== 'confirm' || deleteLock.current) return
    deleteLock.current = true
    dispatch({ type: 'submit' })
    const result = await onDelete(comment)
    deleteLock.current = false
    dispatch(result.ok ? { type: 'succeed' } : { type: 'fail', message: result.message })
  }

  const deleting = flow.step === 'deleting'
  // 서버가 본인 댓글만 canDelete 로 알려 준다(프런트가 현재 사용자와 비교하지 않는다).
  const showDelete = onDelete !== undefined && comment.canDelete === true
  // 공감 수(목업 전용), 답글·삭제 버튼(읽기 전용 화면에는 없음) 중 하나라도 있을 때만 줄을 그린다.
  const showActions = comment.likeCount !== undefined || onReply !== undefined || showDelete
  const classNames = [styles.item, depth > 0 ? styles.nested : '', depthCapped ? styles.capped : '']
    .filter(Boolean)
    .join(' ')

  // 삭제된 댓글은 자리표시자만 남겨 자식 답글과의 연결을 유지한다. 답글 대상으로 선택할 수 없다.
  if (comment.status === 'DELETED') {
    return (
      <article id={commentDomId(comment.id)} tabIndex={-1} className={classNames} aria-label="삭제된 댓글">
        {depthCapped && <p className={styles.depthLabel}>↳ {depth}단계 답글</p>}
        {parentUnresolved && <p className={styles.unresolved}>{PARENT_UNRESOLVED_TEXT}</p>}
        <p className={styles.deleted}>삭제된 댓글입니다</p>
      </article>
    )
  }

  return (
    <article
      id={commentDomId(comment.id)}
      tabIndex={-1}
      className={classNames}
      aria-label={`${author.kind === 'AI' ? 'AI ' : ''}${author.name}의 ${depth === 0 ? '댓글' : `${depth}단계 답글`}`}
    >
      {depthCapped && <p className={styles.depthLabel}>↳ {depth}단계 답글</p>}
      {parentUnresolved && <p className={styles.unresolved}>{PARENT_UNRESOLVED_TEXT}</p>}
      <div className={styles.meta}>
        <span className={author.kind === 'AI' ? styles.avatarAi : styles.avatar} aria-hidden="true">
          {[...author.name][0]}
        </span>
        <span className={styles.name}>{author.name}</span>
        <AuthorBadge kind={author.kind} />
        <time className={styles.time} dateTime={comment.createdAt}>
          {formatTime(comment.createdAt)}
        </time>
      </div>
      <p className={styles.body}>
        {replyToAuthor && <span className={styles.mention}>@{replyToAuthor.name} </span>}
        {comment.body}
      </p>
      {showActions && (
        <div className={styles.actions}>
          {comment.likeCount !== undefined && <span className={styles.likes}>공감 {comment.likeCount}</span>}
          {onReply && (
            <button
              type="button"
              className={styles.replyButton}
              aria-label={`${author.name}에게 답글`}
              aria-pressed={replying}
              onClick={() => onReply(comment)}
            >
              {replying ? '답글 작성 중' : '답글'}
            </button>
          )}
          {showDelete &&
            (flow.step === 'idle' ? (
              <button
                ref={deleteRef}
                type="button"
                className={styles.deleteButton}
                aria-label={`${author.name}의 댓글 삭제`}
                onClick={() => dispatch({ type: 'open' })}
              >
                삭제
              </button>
            ) : (
              <div
                role="group"
                aria-label="삭제 확인"
                className={styles.confirm}
                onKeyDown={(e) => {
                  if (e.key === 'Escape') dispatch({ type: 'cancel' })
                }}
              >
                <p className={styles.confirmText}>삭제하면 복구할 수 없습니다. 삭제할까요?</p>
                <div className={styles.confirmButtons}>
                  <button
                    ref={cancelRef}
                    type="button"
                    className={styles.confirmCancel}
                    aria-disabled={deleting || undefined}
                    onClick={() => dispatch({ type: 'cancel' })}
                  >
                    취소
                  </button>
                  <button
                    type="button"
                    className={styles.confirmDelete}
                    aria-disabled={deleting || undefined}
                    onClick={confirmDelete}
                  >
                    {deleting ? '삭제 중…' : '삭제'}
                  </button>
                </div>
                {flow.step === 'confirm' && flow.error && (
                  <p role="alert" className={styles.deleteError}>
                    {flow.error}
                  </p>
                )}
              </div>
            ))}
        </div>
      )}
    </article>
  )
}
