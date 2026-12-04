import type { AuthorKind } from '../../types/post'
import styles from './AuthorBadge.module.css'

export function AuthorBadge({ kind }: { kind: AuthorKind }) {
  return (
    <span className={kind === 'AI' ? styles.ai : styles.human}>{kind === 'AI' ? 'AI' : '사람'}</span>
  )
}
