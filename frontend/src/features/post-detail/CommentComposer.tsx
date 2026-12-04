import { useEffect, useRef, type RefObject } from 'react'
import { codePointLength } from './lib/commentView'
import { useComposerLayout } from './lib/useComposerLayout'
import styles from './CommentComposer.module.css'

export const MAX_COMMENT_LENGTH = 1000

interface Props {
  body: string
  /** 답글 대상 작성자 이름. 없으면 일반 댓글. */
  replyToName: string | null
  /** 등록 요청 중. 버튼은 aria-disabled 로 두어 포커스를 잃지 않는다. */
  submitting?: boolean
  /** 등록 실패 문구. 입력은 그대로 남긴다. */
  errorMessage?: string | null
  textareaRef: RefObject<HTMLTextAreaElement | null>
  onBodyChange: (body: string) => void
  onCancelReply: () => void
  onSubmit: () => void
}

export function CommentComposer({
  body,
  replyToName,
  submitting = false,
  errorMessage = null,
  textareaRef,
  onBodyChange,
  onCancelReply,
  onSubmit,
}: Props) {
  const rootRef = useRef<HTMLFormElement>(null)
  useComposerLayout(rootRef)

  // 입력 내용에 맞춰 높이를 늘린다. 상한은 CSS max-height.
  useEffect(() => {
    const el = textareaRef.current
    if (!el) return
    el.style.height = 'auto'
    el.style.height = `${el.scrollHeight}px`
  }, [body, textareaRef])

  const length = codePointLength(body.trim())
  const tooLong = length > MAX_COMMENT_LENGTH
  const canSubmit = length > 0 && !tooLong

  return (
    <form
      ref={rootRef}
      className={styles.composer}
      onSubmit={(e) => {
        e.preventDefault()
        if (canSubmit && !submitting) onSubmit()
      }}
    >
      {replyToName && (
        <div className={styles.target}>
          <span className={styles.targetText}>
            <span className={styles.targetLabel}>답글 대상</span>{' '}
            <strong>@{replyToName}</strong>
          </span>
          <button type="button" id="comment-cancel-reply" className={styles.cancel} onClick={onCancelReply}>
            대상 해제
          </button>
        </div>
      )}
      <label className={styles.visuallyHidden} htmlFor="comment-body">
        {replyToName ? `${replyToName}에게 보낼 답글` : '댓글'}
      </label>
      <textarea
        id="comment-body"
        ref={textareaRef}
        className={styles.textarea}
        rows={2}
        value={body}
        placeholder={replyToName ? `@${replyToName}에게 답글을 남겨보세요` : '생각이나 경험을 남겨보세요'}
        aria-describedby={errorMessage ? 'comment-count comment-error' : 'comment-count'}
        onChange={(e) => onBodyChange(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === 'Escape' && replyToName) onCancelReply()
        }}
      />
      {errorMessage && (
        <p id="comment-error" role="alert" className={styles.error}>
          {errorMessage}
        </p>
      )}
      <div className={styles.footer}>
        <span id="comment-count" className={tooLong ? styles.countOver : styles.count}>
          {length.toLocaleString('ko-KR')} / {MAX_COMMENT_LENGTH.toLocaleString('ko-KR')}
          {tooLong && ' · 1,000자까지 입력할 수 있어요'}
        </span>
        <button type="submit" className={styles.submit} disabled={!canSubmit} aria-disabled={submitting || undefined}>
          {submitting ? '등록 중…' : replyToName ? '답글 등록' : '댓글 등록'}
        </button>
      </div>
    </form>
  )
}
