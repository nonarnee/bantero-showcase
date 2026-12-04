import { CancelledError, useInfiniteQuery, useQuery, useQueryClient, type UseQueryResult } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import type { Comment } from '../../types/post'
import { AuthorOpinion } from './AuthorOpinion'
import { CommentComposer } from './CommentComposer'
import { CommentList, CommentToolbar } from './CommentSection'
import { AiReplyStatus } from './AiReplyStatus'
import { PostHeader } from './PostHeader'
import type { CreatedComment, PostWithCounts, ServerThread } from './lib/adapters'
import { ApiError, createComment, deleteComment, fetchPost, fetchReplies, fetchThreads, isAbort } from './lib/api'
import { buildThreads, commentDomId, type CommentFilter } from './lib/commentView'
import { mapDeleteError, markCommentsDeleted, markDeletedInList, type DeleteResult } from './lib/delete'
import { loadServerDraft, saveServerDraft, type ServerDraft } from './lib/draftStorage'
import { queryKeys } from './lib/queryKeys'
import { useAiReplyTracking } from './lib/useAiReplyTracking'
import { markDeletedInPages, selectThreads, withMergedThreads, withMoreReplies, type ThreadPages } from './lib/threadsCache'
import { draftAfterCreate, mapSubmitError, planAfterCreate, resolveSubmitKey, type SubmitKey } from './lib/submit'
import pageStyles from './PostDetailPage.module.css'
import styles from './ServerPostPage.module.css'

type Loadable<T> = { status: 'loading' } | { status: 'error'; error: unknown } | { status: 'ready'; value: T }

/** 조회 결과를 화면 상태로 바꾼다. 실패한 뒤 다시 읽는 중에는 오류가 아니라 로딩으로 보인다(데이터가 있으면 항상 ready). */
function toLoadable<T>(query: UseQueryResult<T>): Loadable<T> {
  if (query.data !== undefined) return { status: 'ready', value: query.data }
  if (query.isError && !query.isFetching) return { status: 'error', error: query.error }
  return { status: 'loading' }
}

interface ThreadsState {
  threads: ServerThread[]
  nextCursor: string | null
  moreStatus: MoreStatus
  /** 답글 더 보기의 진행 상태(원댓글 id 별). 목록을 처음부터 다시 읽으면 함께 비워진다. */
  replyMore: Record<string, MoreStatus>
}

type MoreStatus = 'idle' | 'loading' | 'failed'

function errorMessage(error: unknown, what: string): string {
  if (error instanceof ApiError && error.kind === 'not-found') return `${what}을 찾을 수 없어요.`
  return `${what}을 불러오지 못했어요.`
}

function isNotFound(error: unknown): boolean {
  return error instanceof ApiError && error.kind === 'not-found'
}

/** 알림은 메시지에만 건다. 버튼 이름까지 알림으로 읽히지 않게 한다. */
function RetryBlock({ message, onRetry }: { message: string; onRetry?: () => void }) {
  return (
    <div className={styles.status}>
      <p role="alert">{message}</p>
      {onRetry && (
        <button type="button" className={styles.action} onClick={onRetry}>
          다시 시도
        </button>
      )}
    </div>
  )
}

const MORE_LABEL: Record<MoreStatus, string> = { idle: '', loading: '불러오는 중…', failed: '다시 시도' }

/**
 * 더 보기 버튼. 불러오는 동안 disabled 로 바꾸면 포커스를 가진 버튼의 포커스가 사라지므로 aria-disabled 로 두고 클릭만 무시한다.
 * 실패하면 같은 버튼이 "다시 시도"가 되어 포커스가 그대로 유지된다.
 */
function MoreButton({ label, status, failure, onClick }: { label: string; status: MoreStatus; failure: string; onClick: () => void }) {
  return (
    <div className={styles.more}>
      {status === 'failed' && <p role="alert">{failure}</p>}
      <button
        type="button"
        className={styles.action}
        aria-disabled={status === 'loading'}
        onClick={() => status !== 'loading' && onClick()}
      >
        {MORE_LABEL[status] || label}
      </button>
    </div>
  )
}

/**
 * 서버에서 게시글과 댓글을 읽고 댓글·답글을 등록·삭제하는 화면.
 * 순서는 서버가 준 순서를 그대로 쓰고 다시 정렬하지 않는다. 필터는 서버가 걸러 주며, 바꾸면 커서를 버리고 처음부터 조회한다.
 * 조회는 TanStack Query 가 맡는다(키: lib/queryKeys.ts, 기본 동작: lib/queryClient.ts). 처음부터 다시 읽거나 필터를 바꾸거나 화면이 사라지면 진행 중이던 요청은 취소된다.
 * 등록은 서버 응답을 받은 뒤에만 반영한다(낙관적 표시 없음). 등록 요청은 목록 중단기에 묶지 않는다: 중단하면 서버는 커밋했는데 화면만 모르게 된다.
 * 병합 대 재조회, 멱등 키 재사용, 오류 문구는 lib/submit.ts 의 순수 함수가 정한다.
 */
export function ServerPostPage({ postId }: { postId: string }) {
  const queryClient = useQueryClient()
  const postQuery = useQuery({ queryKey: queryKeys.post(postId), queryFn: ({ signal }) => fetchPost(postId, signal) })
  const post: Loadable<PostWithCounts> = toLoadable(postQuery)
  const [filter, setFilter] = useState<CommentFilter>('all')
  /** 답글 더 보기의 진행 상태(원댓글 id 별). 목록을 처음부터 다시 읽거나 필터를 바꾸면 비운다. */
  const [replyMore, setReplyMore] = useState<Record<string, MoreStatus>>({})
  const [draft, setDraft] = useState<ServerDraft>(() => loadServerDraft(postId))
  const [submitting, setSubmitting] = useState(false)
  const [submitError, setSubmitError] = useState<string | null>(null)
  const [announcement, setAnnouncement] = useState('')
  /** 등록한 댓글로 스크롤·포커스. 목록이 준비되고 그 댓글이 화면에 있을 때 처리한다. */
  const [pendingScrollId, setPendingScrollId] = useState<string | null>(null)
  /**
   * 재조회가 끝난 뒤 스크롤할 댓글 id. 재조회를 시작한 직후에는 effect 가 아직 이전 목록을 보고 있어,
   * pendingScrollId 를 바로 세우면 새 댓글을 찾지 못한 채 포기한다. 그래서 목록이 도착한 뒤에 pendingScrollId 로 옮긴다.
   */
  const scrollAfterLoad = useRef<string | null>(null)
  /** 이중 제출 방지: setState 는 한 렌더 사이에 두 번 통과할 수 있어 ref 로 동기 잠금한다. */
  const submitLock = useRef(false)
  /**
   * 이 화면에서 삭제한 댓글 id. 삭제는 되돌릴 수 없으므로, 삭제 전에 시작해 중단되지 않은 목록·더 보기 응답이 늦게 도착해도
   * 도착한 데이터에 다시 적용해 삭제 전 본문이 되살아나지 않게 한다(중단되는 요청은 중단이 막는다. 이것은 보조 방어다).
   */
  const deletedIds = useRef(new Set<string>())
  const threadsQuery = useInfiniteQuery({
    queryKey: queryKeys.threads(postId, filter),
    queryFn: async ({ pageParam, signal }) => {
      const page = await fetchThreads(postId, filter, pageParam, signal)
      return { ...page, threads: markCommentsDeleted(page.threads, deletedIds.current) }
    },
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor ?? undefined,
    select: selectThreads,
  })
  /** AI 답글 진행 상태 폴링과 새로고침 후 복구. 결과 댓글은 목록에 병합한다(applyAiReplyComment). */
  const ai = useAiReplyTracking(postId, (comment) => applyAiReplyComment(comment))
  /** 삭제 성공 후 포커스를 보낼 자리표시자 댓글 id. 스크롤은 하지 않는다. */
  const [focusDeletedId, setFocusDeletedId] = useState<string | null>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  /** "다시 시도"로 로딩 표시가 나타날 때 포커스를 옮긴다(누른 버튼이 사라지므로). 첫 로딩에서는 옮기지 않는다. */
  const focusStatus = useRef(false)

  const threadsView = threadsQuery.data
  const threadsFailed = threadsQuery.isError && !threadsView && !threadsQuery.isFetching
  const moreStatus: MoreStatus = threadsQuery.isFetchingNextPage ? 'loading' : threadsQuery.isFetchNextPageError ? 'failed' : 'idle'
  const loaded: ThreadsState | null = useMemo(
    () => (threadsView ? { ...threadsView, moreStatus, replyMore } : null),
    [threadsView, moreStatus, replyMore],
  )

  // 목록이 도착하면 등록한 댓글로 스크롤을 넘긴다. 실패한 목록 뒤에 오는 다른 로드가 엉뚱한 댓글로 스크롤하지 않게 비운다.
  useEffect(() => {
    if (threadsView && scrollAfterLoad.current) {
      setPendingScrollId(scrollAfterLoad.current)
      scrollAfterLoad.current = null
    } else if (threadsFailed) {
      scrollAfterLoad.current = null
    }
  }, [threadsView, threadsFailed])

  // 화면이 사라지면 진행 중인 답글 더 보기도 취소한다(목록 조회는 쿼리가 스스로 취소한다).
  useEffect(
    () => () => {
      void queryClient.cancelQueries({ queryKey: queryKeys.repliesOfPost(postId) })
    },
    [queryClient, postId],
  )

  /** 원댓글 목록을 처음부터 다시 읽는다(커서·답글 더 보기 상태·진행 중 요청을 모두 버린다). */
  function resetThreads() {
    void queryClient.cancelQueries({ queryKey: queryKeys.repliesOfPost(postId) })
    setReplyMore({})
    void queryClient.resetQueries({ queryKey: queryKeys.threadsOfPost(postId) })
  }

  function changeFilter(next: CommentFilter) {
    if (next === filter) return
    void queryClient.cancelQueries({ queryKey: queryKeys.repliesOfPost(postId) })
    setReplyMore({})
    setFilter(next)
  }

  const loadMoreThreads = () => void threadsQuery.fetchNextPage()

  const loadMoreReplies = async (rootId: string, cursor: string) => {
    const setReplyStatus = (status: MoreStatus) => setReplyMore((s) => ({ ...s, [rootId]: status }))
    setReplyStatus('loading')
    try {
      const page = await queryClient.fetchQuery({
        queryKey: queryKeys.replies(postId, rootId, cursor),
        queryFn: ({ signal }) => fetchReplies(rootId, cursor, signal),
      })
      queryClient.setQueryData<ThreadPages>(
        queryKeys.threads(postId, filter),
        (old) =>
          old &&
          withMoreReplies(old, rootId, cursor, {
            replies: markDeletedInList(page.replies, deletedIds.current),
            nextCursor: page.nextCursor,
          }),
      )
      setReplyStatus('idle')
    } catch (error) {
      if (!isAbort(error) && !(error instanceof CancelledError)) setReplyStatus('failed')
    }
  }

  useEffect(() => {
    saveServerDraft(postId, draft)
  }, [postId, draft])

  // 등록 응답이 늦게 도착해도 그 시점의 목록·필터로 판정하려고 ref 에 최신값을 둔다(렌더 중이 아니라 커밋 뒤에 갱신).
  const loadedRef = useRef(loaded)
  const filterRef = useRef(filter)
  const draftRef = useRef(draft)
  useEffect(() => {
    loadedRef.current = loaded
    filterRef.current = filter
    draftRef.current = draft
  })

  useEffect(() => {
    if (!pendingScrollId || !loaded) return
    const el = document.getElementById(commentDomId(pendingScrollId))
    setPendingScrollId(null)
    if (!el) {
      setAnnouncement('등록했어요. 이 목록의 아래쪽에 있어요. 아래의 더 보기로 이어서 볼 수 있어요.')
      textareaRef.current?.focus() // 입력이 비어 등록 버튼이 비활성이 되므로 포커스를 입력창으로 옮긴다
      return
    }
    const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    el.scrollIntoView({ block: 'center', behavior: reduceMotion ? 'auto' : 'smooth' })
    el.focus({ preventScroll: true })
  }, [pendingScrollId, loaded])

  /**
   * 헤더·제목의 댓글 수와 필터 숫자는 서버 집계라 등록·삭제 후 다시 읽는다. 화면을 로딩으로 되돌리지 않고, 실패해도 등록 결과는 유지한다.
   * 이미 읽는 중이면 이전 요청을 취소하고 새로 보내므로 늦게 온 이전 응답이 최신 값을 덮지 않는다.
   */
  function refreshCounts() {
    void queryClient.invalidateQueries({ queryKey: queryKeys.post(postId), exact: true })
  }

  /**
   * 병합할 수 있으면(받은 구간이 끝까지 이어져 있을 때) 목록 캐시에 적용하고 true. 병합은 최신 캐시에 다시 판정해 적용한다
   * (같은 틱에 끝난 더 보기 결과를 덮어쓰지 않게). 이미 있는 id 는 건너뛰므로 같은 댓글이 두 번 들어가지 않는다.
   * 반환값은 실제로 캐시에 적용했는지다: 최신 캐시에서 병합할 수 없게 됐으면 false 이고 호출자가 다시 읽는다(댓글이 조용히 빠지지 않게).
   */
  function mergeIntoCache(comment: Comment): boolean {
    let applied = false
    queryClient.setQueryData<ThreadPages>(queryKeys.threads(postId, filterRef.current), (old) => {
      if (!old) return old
      const view = selectThreads(old)
      const latest = planAfterCreate(view.threads, view.nextCursor, filterRef.current, comment)
      if (latest.kind !== 'merge') return old
      applied = true
      return withMergedThreads(old, latest.threads)
    })
    return applied
  }

  /**
   * AI 답글(작업의 결과 댓글)을 목록에 반영한다. 스크롤·포커스는 옮기지 않는다(사용자가 다른 곳을 읽거나 입력 중일 수 있다).
   * 병합할 수 없으면 화면을 로딩으로 되돌리지 않고(resetThreads 를 쓰지 않는다) 목록을 백그라운드로 다시 읽는다. invalidate 는 읽은 페이지를
   * 모두 다시 읽고 진행 중이던 "더 보기" 요청을 취소하므로, 그 요청의 로딩·실패 상태(replyMore)는 함께 비운다. 삭제 자리표시자·커서는
   * 서버가 다시 준 목록과 기존 규칙(withMergedThreads·selectThreads)으로 그대로 이어진다.
   */
  function applyAiReplyComment(comment: Comment) {
    refreshCounts()
    if (mergeIntoCache(comment)) return
    void queryClient.cancelQueries({ queryKey: queryKeys.repliesOfPost(postId) })
    setReplyMore({})
    void queryClient.invalidateQueries({ queryKey: queryKeys.threadsOfPost(postId) })
  }

  function applyCreatedComment(comment: Comment, submitted: SubmitKey) {
    // 요청 중에 더 입력했거나 답글 대상을 바꿨다면 그 입력은 남긴다.
    setDraft((d) => draftAfterCreate(d, submitted))
    setSubmitError(null)
    setAnnouncement(comment.rootCommentId === null ? '댓글을 추가했어요.' : '답글을 추가했어요.')
    refreshCounts()
    const current = loadedRef.current
    const plan = current
      ? planAfterCreate(current.threads, current.nextCursor, filterRef.current, comment)
      : ({ kind: 'refetch', resetFilter: false } as const)
    if (plan.kind === 'merge' && mergeIntoCache(comment)) {
      setPendingScrollId(comment.id)
      return
    }
    scrollAfterLoad.current = comment.id
    if (plan.kind === 'refetch' && plan.resetFilter) changeFilter('all')
    else resetThreads()
  }

  async function handleSubmit() {
    if (submitLock.current) return
    submitLock.current = true
    setSubmitting(true)
    setSubmitError(null)
    const replyToCommentId = draft.replyTo?.id ?? null
    // 키는 이벤트 핸들러에서 만든다(렌더·effect 에서 만들면 StrictMode 이중 실행으로 달라진다).
    const submit = resolveSubmitKey(draft.submit, { body: draft.body, replyToCommentId }, () => crypto.randomUUID())
    setDraft((d) => ({ ...d, submit }))
    let created: CreatedComment | null = null
    try {
      created = await createComment(postId, { body: draft.body, replyToCommentId }, submit.key)
    } catch (error) {
      const failure = mapSubmitError(error)
      setSubmitError(failure.message)
      if (!failure.keepKey) setDraft((d) => ({ ...d, submit: null }))
      // 오류 문구가 렌더된 다음 프레임에 취소 버튼으로 포커스를 옮긴다.
      if (failure.targetGone) requestAnimationFrame(() => document.getElementById('comment-cancel-reply')?.focus())
    }
    submitLock.current = false
    setSubmitting(false)
    // 등록은 이미 성공했으므로 후처리에서 예외가 나도 실패 문구로 바꾸지 않는다.
    if (created) {
      applyCreatedComment(created.comment, submit)
      ai.track(created.aiReply)
    }
  }

  function handleReply(target: Comment) {
    setSubmitError(null)
    setDraft((d) => ({ ...d, replyTo: { id: target.id, authorName: target.author.name } }))
    textareaRef.current?.focus()
  }

  function handleCancelReply() {
    setSubmitError(null)
    setDraft((d) => ({ ...d, replyTo: null }))
    textareaRef.current?.focus()
  }

  // 삭제 성공 후: 눌렀던 버튼은 사라지므로 포커스를 삭제된 자리표시자(tabIndex -1)로 옮긴다. 스크롤 위치는 바꾸지 않는다.
  useEffect(() => {
    if (!focusDeletedId || !loaded) return
    document.getElementById(commentDomId(focusDeletedId))?.focus({ preventScroll: true })
    setFocusDeletedId(null)
  }, [focusDeletedId, loaded])

  function handleCommentDeleted(comment: Comment) {
    deletedIds.current.add(comment.id)
    const targetWasDeleted = draftRef.current.replyTo?.id === comment.id
    // 삭제한 댓글을 답글 대상으로 잡고 있었다면 대상만 해제하고 본문 초안은 보존한다(서버는 삭제된 부모에 409 를 낸다).
    if (targetWasDeleted) setDraft((d) => (d.replyTo?.id === comment.id ? { ...d, replyTo: null } : d))
    setAnnouncement(targetWasDeleted ? '댓글을 삭제했어요. 답글 대상이 삭제돼 해제했어요.' : '댓글을 삭제했어요.')
    refreshCounts()
    if (loadedRef.current) {
      queryClient.setQueryData<ThreadPages>(
        queryKeys.threads(postId, filterRef.current),
        (old) => old && markDeletedInPages(old, deletedIds.current),
      )
      setFocusDeletedId(comment.id)
    } else {
      // 목록을 읽는 중에 삭제가 끝났다. 읽던 요청은 삭제 전 상태를 담을 수 있으므로 다시 읽는다(새 읽기가 시작되면 이전 요청은 중단된다).
      resetThreads()
      setFocusDeletedId(comment.id)
    }
  }

  async function handleDelete(comment: Comment): Promise<DeleteResult> {
    try {
      await deleteComment(comment.id)
    } catch (error) {
      const failure = mapDeleteError(error)
      if (failure.refetch) {
        // 권한·존재 여부가 화면과 다르다(canDelete 가 낡았다). 목록과 건수를 서버 기준으로 다시 읽는다.
        // 목록이 새로 그려져 댓글 옆 오류 문구가 사라지므로 안내 영역에도 알린다.
        setAnnouncement(`${failure.message} 목록을 다시 불러와요.`)
        refreshCounts()
        resetThreads()
      }
      return { ok: false, message: failure.message }
    }
    handleCommentDeleted(comment)
    return { ok: true }
  }

  const nodes = useMemo(
    // 서버가 이미 필터링했으므로 'all' 로 그대로 묶고, 순서는 서버 순서('server')를 유지한다.
    () => buildThreads(loaded ? loaded.threads.flatMap((t) => [t.root, ...t.replies]) : [], 'all', 'server'),
    [loaded],
  )
  const threadById = useMemo(() => new Map((loaded?.threads ?? []).map((t) => [t.root.id, t])), [loaded])

  function threadFooter(rootId: string) {
    const cursor = threadById.get(rootId)?.nextRepliesCursor
    if (!cursor) return null
    return (
      <MoreButton
        label="답글 더 보기"
        status={loaded?.replyMore[rootId] ?? 'idle'}
        failure="답글을 더 불러오지 못했어요."
        onClick={() => loadMoreReplies(rootId, cursor)}
      />
    )
  }

  function retryThreads() {
    focusStatus.current = true
    resetThreads()
  }

  function focusWhenRetried(el: HTMLElement | null) {
    if (el && focusStatus.current) {
      focusStatus.current = false
      el.focus()
    }
  }

  if (post.status !== 'ready') {
    return (
      <div className={pageStyles.page}>
        <div className={pageStyles.topbar}>
          <span className={pageStyles.brand}>Bantero</span>
        </div>
        <main className={pageStyles.main}>
          {post.status === 'loading' ? (
            <p role="status" className={styles.status}>게시글을 불러오는 중이에요…</p>
          ) : (
            <RetryBlock
              message={errorMessage(post.error, '게시글')}
              onRetry={isNotFound(post.error) ? undefined : () => void postQuery.refetch()}
            />
          )}
        </main>
      </div>
    )
  }

  const { post: view, commentTotal, threadCounts } = post.value
  return (
    <div className={pageStyles.page}>
      <div className={pageStyles.topbar}>
        <span className={pageStyles.brand}>Bantero</span>
      </div>
      <main className={pageStyles.main}>
        <PostHeader post={view} commentCount={commentTotal} />
        <AuthorOpinion text={view.body} />

        <section className={pageStyles.comments} aria-labelledby="comments-heading">
          <h2 id="comments-heading" className={pageStyles.heading}>
            이야기 나누기 <span className={pageStyles.count}>{commentTotal}</span>
          </h2>
          <p className={pageStyles.notice}>
            AI 멤버에는 <strong>AI</strong> 배지가 표시돼요. 쓴 댓글은 서버에 저장되고 내가 쓴 댓글은
            삭제할 수 있어요.
          </p>
          <CommentToolbar threadCounts={threadCounts} filter={filter} onFilterChange={changeFilter} />
          <CommentComposer
            body={draft.body}
            replyToName={draft.replyTo?.authorName ?? null}
            submitting={submitting}
            errorMessage={submitError}
            textareaRef={textareaRef}
            onBodyChange={(body) => setDraft((d) => ({ ...d, body }))}
            onCancelReply={handleCancelReply}
            onSubmit={handleSubmit}
          />
          <div role="status" aria-live="polite" className={pageStyles.announcement}>
            {announcement}
          </div>
          <AiReplyStatus ai={ai} />
          {!loaded && !threadsFailed && (
            <p role="status" tabIndex={-1} ref={focusWhenRetried} className={styles.status}>
              댓글을 불러오는 중이에요…
            </p>
          )}
          {threadsFailed && <RetryBlock message={errorMessage(threadsQuery.error, '댓글')} onRetry={retryThreads} />}
          {loaded && (
            <>
              <CommentList
                threads={nodes}
                filter={filter}
                replyTargetId={draft.replyTo?.id ?? null}
                onReply={handleReply}
                onDelete={handleDelete}
                threadFooter={threadFooter}
              />
              {loaded.nextCursor && (
                <MoreButton
                  label="댓글 더 보기"
                  status={loaded.moreStatus}
                  failure="댓글을 더 불러오지 못했어요."
                  onClick={loadMoreThreads}
                />
              )}
            </>
          )}
        </section>
      </main>
    </div>
  )
}
