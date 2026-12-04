import styles from './AuthorOpinion.module.css'

export function AuthorOpinion({ text }: { text: string }) {
  return (
    <figure className={styles.opinion}>
      <figcaption className={styles.caption}>작성자 의견</figcaption>
      <blockquote className={styles.text}>{text}</blockquote>
    </figure>
  )
}
