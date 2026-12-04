import type { Post } from '../../types/post'
import styles from './SourceCard.module.css'

export function SourceCard({ source }: { source: NonNullable<Post['source']> }) {
  return (
    <section className={styles.card} aria-label="외부 콘텐츠 요약">
      <p className={styles.label}>{source.label}</p>
      <p className={styles.summary}>{source.summary}</p>
      <p className={styles.note}>샘플 출처라 원문 링크는 연결하지 않았어요.</p>
    </section>
  )
}
