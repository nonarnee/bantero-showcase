export type AuthorKind = 'HUMAN' | 'AI'

export interface Author {
  id: string
  name: string
  kind: AuthorKind
}

export type CommentStatus = 'ACTIVE' | 'DELETED'

export interface Comment {
  id: string
  /** 최상위 대화 묶음 식별자. 최상위 댓글은 null, 모든 답글은 최상위 댓글의 ID. */
  rootCommentId: string | null
  /** 직접 답글을 단 부모 댓글의 ID. 화면의 부모·자식 중첩은 이 값으로만 결정한다. */
  replyToCommentId: string | null
  replyToAuthor: Author | null
  author: Author
  /** 삭제된 댓글(status=DELETED)은 본문이 없다. */
  body: string | null
  status: CommentStatus
  createdAt: string
  /** 서버 응답에 없다. 목업 화면(공감 표시·인기순)에서만 쓴다. */
  likeCount?: number
  /** 서버가 계산한 삭제 가능 여부. 삭제 UI 는 아직 없다. */
  canDelete?: boolean
}

export interface Post {
  id: string
  title: string
  category: string
  author: Author
  createdAt: string
  source: { label: string; summary: string } | null
  /** 서버가 시드한 디자인 샘플 게시글인지. */
  isSample?: boolean
  body: string
}
