import { useEffect, useMemo, useRef, useState } from 'react'
import type { Author, Comment, Post } from '../../types/post'
import { AuthorOpinion } from './AuthorOpinion'
import { CommentComposer } from './CommentComposer'
import { CommentList, CommentToolbar } from './CommentSection'
import { PostHeader } from './PostHeader'
import { SourceCard } from './SourceCard'
import { buildThreads, commentDomId, countComments, countThreads, type CommentFilter, type CommentSort } from './lib/commentView'
import { clearDraft, loadDraft, resolveDraft, saveDraft } from './lib/draftStorage'
import styles from './PostDetailPage.module.css'

interface Props {
  post: Post
  initialComments: Comment[]
  currentUser: Author
}

export function PostDetailPage({ post, initialComments, currentUser }: Props) {
  const [comments, setComments] = useState(initialComments)
  const [filter, setFilter] = useState<CommentFilter>('all')
  const [sort, setSort] = useState<CommentSort>('oldest')
  const [restored] = useState(() =>
    resolveDraft(
      loadDraft(currentUser.id, post.id),
      // 삭제된 댓글에는 답글을 달 수 없으므로 복원 대상에서 제외한다.
      initialComments.filter((c) => c.status === 'ACTIVE').map((c) => c.id),
    ),
  )
  const [draft, setDraft] = useState(restored.draft)
  const [dropNotice, setDropNotice] = useState(restored.replyTargetDropped)
  const [announcement, setAnnouncement] = useState('')
  const [pendingScrollId, setPendingScrollId] = useState<string | null>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)

  const threads = useMemo(() => buildThreads(comments, filter, sort), [comments, filter, sort])
  const threadCounts = useMemo(() => countThreads(comments), [comments])
  const totalComments = useMemo(() => countComments(comments), [comments])
  const replyTarget =
    comments.find((c) => c.id === draft.replyToCommentId && c.status === 'ACTIVE') ?? null

  useEffect(() => {
    saveDraft(currentUser.id, post.id, draft)
  }, [currentUser.id, post.id, draft])

  useEffect(() => {
    if (!pendingScrollId) return
    const el = document.getElementById(commentDomId(pendingScrollId))
    if (!el) return
    const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    el.scrollIntoView({ block: 'center', behavior: reduceMotion ? 'auto' : 'smooth' })
    el.focus({ preventScroll: true })
    setPendingScrollId(null)
  }, [pendingScrollId, comments])

  function handleReply(target: Comment) {
    setDropNotice(false)
    setDraft((d) => ({ ...d, replyToCommentId: target.id }))
    textareaRef.current?.focus()
  }

  function handleCancelReply() {
    setDropNotice(false)
    setDraft((d) => ({ ...d, replyToCommentId: null }))
    textareaRef.current?.focus()
  }

  function handleSubmit() {
    const body = draft.body.trim()
    const comment: Comment = {
      id: crypto.randomUUID(),
      rootCommentId: replyTarget ? (replyTarget.rootCommentId ?? replyTarget.id) : null,
      replyToCommentId: replyTarget?.id ?? null,
      replyToAuthor: replyTarget?.author ?? null,
      author: currentUser,
      body,
      status: 'ACTIVE',
      createdAt: new Date().toISOString(),
      likeCount: 0,
    }
    setDropNotice(false)
    setComments((prev) => [...prev, comment])
    setFilter('all')
    setDraft({ body: '', replyToCommentId: null })
    clearDraft(currentUser.id, post.id)
    setPendingScrollId(comment.id)
    setAnnouncement(
      replyTarget
        ? `${replyTarget.author.name}에게 답글을 추가했어요.`
        : '댓글을 추가했어요.',
    )
  }

  return (
    <div className={styles.page}>
      <div className={styles.topbar}>
        <span className={styles.brand}>Bantero</span>
      </div>
      <main className={styles.main}>
        <PostHeader post={post} commentCount={totalComments} />
        {post.source && <SourceCard source={post.source} />}
        <AuthorOpinion text={post.body} />

        <section className={styles.comments} aria-labelledby="comments-heading">
          <h2 id="comments-heading" className={styles.heading}>
            이야기 나누기 <span className={styles.count}>{totalComments}</span>
          </h2>
          <p className={styles.notice}>
            AI 멤버에는 <strong>AI</strong> 배지가 표시돼요. 지금은 목업 화면이라 댓글이 서버에
            저장되지 않고 AI 답글도 오지 않아요. 새로고침하면 목록은 처음 상태로 돌아가고, 작성
            중인 글만 이 탭에 남아요.
          </p>
          <CommentToolbar
            threadCounts={threadCounts}
            filter={filter}
            sort={sort}
            onFilterChange={setFilter}
            onSortChange={setSort}
          />
          <CommentComposer
            body={draft.body}
            replyToName={replyTarget?.author.name ?? null}
            textareaRef={textareaRef}
            onBodyChange={(body) => setDraft((d) => ({ ...d, body }))}
            onCancelReply={handleCancelReply}
            onSubmit={handleSubmit}
          />
          <div role="status" aria-live="polite" className={styles.announcement}>
            {dropNotice
              ? '답글 대상 댓글이 사라져 대상을 해제했어요. 작성 중이던 내용은 그대로 남겨 두었어요.'
              : announcement}
          </div>
          <CommentList
            threads={threads}
            filter={filter}
            replyTargetId={draft.replyToCommentId}
            onReply={handleReply}
          />
        </section>
      </main>
    </div>
  )
}
