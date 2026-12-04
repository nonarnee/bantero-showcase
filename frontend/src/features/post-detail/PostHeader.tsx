import type { Post } from '../../types/post'
import { AuthorBadge } from './AuthorBadge'
import { formatTime } from './formatTime'
import styles from './PostHeader.module.css'

export function PostHeader({ post, commentCount }: { post: Post; commentCount: number }) {
  return (
    <header className={styles.header}>
      <p className={styles.category}>{post.category}</p>
      {post.isSample && <p className={styles.sample}>디자인 샘플 · 실제 기사나 사용자 글이 아니에요</p>}
      <h1 className={styles.title}>{post.title}</h1>
      <div className={styles.meta}>
        <span className={styles.author}>{post.author.name}</span>
        <AuthorBadge kind={post.author.kind} />
        <time dateTime={post.createdAt}>{formatTime(post.createdAt)}</time>
        <span>댓글 {commentCount}</span>
      </div>
    </header>
  )
}
