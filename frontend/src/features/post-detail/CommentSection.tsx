import type { ReactNode } from 'react'
import type { Comment } from '../../types/post'
import { CommentItem } from './CommentItem'
import type { CommentFilter, CommentSort, ThreadNode } from './lib/commentView'
import type { DeleteResult } from './lib/delete'
import styles from './CommentSection.module.css'

const FILTERS: { value: CommentFilter; label: string }[] = [
  { value: 'all', label: '전체' },
  { value: 'human', label: '사람' },
  { value: 'ai', label: 'AI' },
]

const SORTS: { value: CommentSort; label: string }[] = [
  { value: 'oldest', label: '등록순' },
  { value: 'popular', label: '인기순' },
]

const EMPTY_TEXT: Record<CommentFilter, string> = {
  all: '아직 댓글이 없어요. 첫 댓글을 남겨보세요.',
  human: '사람이 쓴 원댓글이 아직 없어요.',
  ai: 'AI가 쓴 원댓글이 아직 없어요.',
}

/** 이 깊이까지 한 단계씩 들여쓴다. 이후에는 들여쓰기를 멈추고 깊이 라벨·점선 연결선으로 구분한다. */
export const MAX_INDENT_DEPTH = 4

interface Props {
  threads: ThreadNode[]
  /** 필터 버튼의 숫자: 원댓글(최상위 댓글) 수 */
  threadCounts: { all: number; human: number; ai: number }
  filter: CommentFilter
  /** 정렬 UI(onSortChange)가 있을 때만 쓴다. */
  sort?: CommentSort
  replyTargetId?: string | null
  onFilterChange: (filter: CommentFilter) => void
  onSortChange?: (sort: CommentSort) => void
  onReply?: (comment: Comment) => void
  onDelete?: (comment: Comment) => Promise<DeleteResult>
  /** 대화(원댓글) 아래에 붙일 내용. 서버 화면의 "답글 더 보기"에 쓴다. */
  threadFooter?: (rootId: string) => ReactNode
}

export function CommentToolbar({
  threadCounts,
  filter,
  sort,
  onFilterChange,
  onSortChange,
}: Pick<Props, 'threadCounts' | 'filter' | 'sort' | 'onFilterChange' | 'onSortChange'>) {
  // 정렬 핸들러가 없으면 정렬 UI 를 그리지 않는다(서버는 등록순만 지원한다).
  return (
    <div className={styles.toolbarWrap}>
      <div className={styles.toolbar}>
        <div
          className={styles.group}
          role="group"
          aria-label="원댓글 작성자 기준 필터"
          aria-describedby="comment-filter-hint"
        >
          {FILTERS.map(({ value, label }) => (
            <button
              key={value}
              type="button"
              className={styles.chip}
              aria-pressed={filter === value}
              aria-label={`${label} 원댓글 ${threadCounts[value]}개`}
              onClick={() => onFilterChange(value)}
            >
              {label} {threadCounts[value]}
            </button>
          ))}
        </div>
        {onSortChange && (
          <div className={styles.group} role="group" aria-label="원댓글 정렬">
            {SORTS.map(({ value, label }) => (
              <button
                key={value}
                type="button"
                className={styles.sortButton}
                aria-pressed={sort === value}
                onClick={() => onSortChange(value)}
              >
                {label}
              </button>
            ))}
          </div>
        )}
      </div>
      <p id="comment-filter-hint" className={styles.hint}>
        원댓글 작성자 기준이에요. 필터 숫자는 원댓글 수이고, 선택한 원댓글 아래의 답글은 모두 보여요.
        {onSortChange && ' 정렬도 원댓글끼리만 적용돼요.'}
      </p>
    </div>
  )
}

function CommentNode({
  node,
  replyTargetId,
  onReply,
  onDelete,
  threadFooter,
}: {
  node: ThreadNode
  replyTargetId?: string | null
  onReply?: (comment: Comment) => void
  onDelete?: (comment: Comment) => Promise<DeleteResult>
  threadFooter?: (rootId: string) => ReactNode
}) {
  const { comment, depth, children } = node
  const childrenIndented = depth + 1 <= MAX_INDENT_DEPTH
  return (
    <li className={depth === 0 ? styles.thread : styles.node}>
      <CommentItem
        comment={comment}
        depth={depth}
        depthCapped={depth >= MAX_INDENT_DEPTH}
        parentUnresolved={node.parentUnresolved}
        replying={replyTargetId === comment.id}
        onReply={onReply}
        onDelete={onDelete}
      />
      {children.length > 0 && (
        <ol className={childrenIndented ? styles.children : styles.childrenFlat}>
          {children.map((child) => (
            <CommentNode
              key={child.comment.id}
              node={child}
              replyTargetId={replyTargetId}
              onReply={onReply}
              onDelete={onDelete}
            />
          ))}
        </ol>
      )}
      {depth === 0 && threadFooter?.(comment.id)}
    </li>
  )
}

export function CommentList({
  threads,
  filter,
  replyTargetId,
  onReply,
  onDelete,
  threadFooter,
}: Pick<Props, 'threads' | 'filter' | 'replyTargetId' | 'onReply' | 'onDelete' | 'threadFooter'>) {
  if (threads.length === 0) return <p className={styles.empty}>{EMPTY_TEXT[filter]}</p>
  return (
    <ol className={styles.list}>
      {threads.map((node) => (
        <CommentNode
          key={node.comment.id}
          node={node}
          replyTargetId={replyTargetId}
          onReply={onReply}
          onDelete={onDelete}
          threadFooter={threadFooter}
        />
      ))}
    </ol>
  )
}
