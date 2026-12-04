import type { Comment } from '../../../types/post'

/** 댓글 요소의 DOM id. 스크롤·포커스가 이 값으로 요소를 찾으므로 한 곳에서 만든다. */
export function commentDomId(commentId: string): string {
  return `comment-${commentId}`
}

export type CommentFilter = 'all' | 'human' | 'ai'
export type CommentSort = 'oldest' | 'popular'
/** 'server' 는 입력 배열의 순서(서버가 (created_at, id) 로 정렬해 준 순서)를 그대로 쓴다. 시각을 파싱해 다시 정렬하지 않는다. */
export type ThreadOrder = CommentSort | 'server'

export interface ThreadNode {
  comment: Comment
  /** 최상위 댓글은 0, 직접 답글은 1, 재답글은 2 … */
  depth: number
  /**
   * 원본 replyToCommentId가 가리키는 부모를 대화 안에서 찾지 못해(또는 자기 참조·순환이라) 원댓글 바로 아래에 둔 경우.
   * 임시 예외 상태이며, 실제 직계 답글이 아니므로 화면에서 별도로 알린다. replyToCommentId 자체는 바꾸지 않는다.
   */
  parentUnresolved: boolean
  children: ThreadNode[]
}

function compareOldest(a: Comment, b: Comment): number {
  return Date.parse(a.createdAt) - Date.parse(b.createdAt) || a.id.localeCompare(b.id)
}

/** 입력 순서를 그대로 둔다(Array.prototype.sort 는 안정 정렬). 서버 순서를 존중할 때 쓴다. */
function keepOrder(): number {
  return 0
}

function comparePopular(a: Comment, b: Comment): number {
  return (b.likeCount ?? 0) - (a.likeCount ?? 0) || compareOldest(a, b)
}

/**
 * 댓글을 대화 트리로 만든다.
 * - 대화 묶음: rootCommentId (최상위 댓글은 null, 답글은 최상위 댓글의 id)
 * - 부모·자식: replyToCommentId. 배열 순서나 @닉네임으로 추측하지 않는다.
 * - 필터는 최상위 댓글 작성자 기준이며, 선택된 대화는 하위 답글을 전부 유지한다.
 * - 정렬(등록순/인기순)은 최상위 댓글끼리만 적용한다. 같은 부모의 답글은 항상 createdAt → id 순이다.
 *   sort='server' 이면 어디서도 다시 정렬하지 않고 입력 순서를 쓴다(서버 연동 화면).
 * - 삭제된 댓글도 자리표시자로 노드에 남아 자식 답글을 연결한다.
 * - 부모(replyToCommentId)가 같은 대화 묶음에 없는 답글은 버리지 않고 최상위 댓글 바로 아래에 두고
 *   parentUnresolved로 표시한다. 부모 참조가 순환·자기 참조인 경우도 같다.
 *   이는 비정상 데이터에 대한 임시 예외 처리이며, 서버 페이지네이션으로 부모가 아직 없는 정상 상황의
 *   대안이 아니다. 대화 묶음(최상위 댓글) 자체를 찾지 못하면 표시하지 않는다.
 */
export function buildThreads(
  comments: readonly Comment[],
  filter: CommentFilter,
  sort: ThreadOrder,
): ThreadNode[] {
  const byTime = sort === 'server' ? keepOrder : compareOldest
  const repliesByRoot = new Map<string, Comment[]>()
  const roots: Comment[] = []
  for (const c of comments) {
    if (c.rootCommentId === null) {
      roots.push(c)
    } else {
      const group = repliesByRoot.get(c.rootCommentId)
      if (group) group.push(c)
      else repliesByRoot.set(c.rootCommentId, [c])
    }
  }

  const kind = filter === 'ai' ? 'AI' : filter === 'human' ? 'HUMAN' : null
  const visibleRoots = roots
    .filter((root) => kind === null || root.author.kind === kind)
    .sort(sort === 'popular' ? comparePopular : byTime)

  return visibleRoots.map((root) => {
    const group = repliesByRoot.get(root.id) ?? []
    const childrenOf = new Map<string, Comment[]>()
    const unresolved = new Set<string>()
    for (const reply of group) {
      const parentId =
        reply.replyToCommentId !== null &&
        reply.replyToCommentId !== reply.id &&
        (reply.replyToCommentId === root.id || group.some((g) => g.id === reply.replyToCommentId))
          ? reply.replyToCommentId
          : root.id
      if (parentId === root.id && reply.replyToCommentId !== root.id) unresolved.add(reply.id)
      const siblings = childrenOf.get(parentId)
      if (siblings) siblings.push(reply)
      else childrenOf.set(parentId, [reply])
    }
    const visited = new Set<string>()
    const toNode = (comment: Comment, depth: number): ThreadNode => {
      visited.add(comment.id)
      const children = (childrenOf.get(comment.id) ?? [])
        .filter((child) => !visited.has(child.id))
        .sort(byTime)
        .map((child) => toNode(child, depth + 1))
      return { comment, depth, parentUnresolved: unresolved.has(comment.id), children }
    }
    const node = toNode(root, 0)
    // 부모 참조가 순환해 루트에서 닿지 않는 답글도 버리지 않고 최상위 댓글 바로 아래에 둔다.
    for (const reply of [...group].sort(byTime)) {
      if (visited.has(reply.id)) continue
      unresolved.add(reply.id)
      node.children.push(toNode(reply, 1))
    }
    node.children.sort((a, b) => byTime(a.comment, b.comment))
    return node
  })
}

/** 삭제되지 않은 모든 댓글(원댓글+답글). 본문 영역의 '전체 댓글 수'로 쓴다. */
export function countComments(comments: readonly Comment[]): number {
  return comments.filter((c) => c.status === 'ACTIVE').length
}

/** 필터 버튼의 숫자: 원댓글(최상위 댓글) 작성자 기준 대화 수. 삭제된 원댓글도 자리표시자로 보이므로 포함한다. */
export function countThreads(comments: readonly Comment[]) {
  const roots = comments.filter((c) => c.rootCommentId === null)
  const ai = roots.filter((c) => c.author.kind === 'AI').length
  return { all: roots.length, human: roots.length - ai, ai }
}

/** 트리를 화면 순서(깊이 우선)로 펼친다. */
export function flattenThreads(threads: readonly ThreadNode[]): Comment[] {
  const out: Comment[] = []
  const walk = (node: ThreadNode) => {
    out.push(node.comment)
    node.children.forEach(walk)
  }
  threads.forEach(walk)
  return out
}

/** 코드 포인트 기준 길이. Java 쪽 검증과 같은 기준을 쓰기 위해 String.length를 쓰지 않는다. */
export function codePointLength(text: string): number {
  return [...text].length
}
