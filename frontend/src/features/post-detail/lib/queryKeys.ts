import type { CommentFilter } from './commentView'

/**
 * 서버 조회의 쿼리 키를 한곳에서 정한다. 루트를 서로 다른 문자열로 둬서 한 루트의 무효화·재설정이 다른 조회를 건드리지 않게 한다
 * (['post', id] 아래에 목록을 두면 게시글 무효화가 목록 전체를 다시 읽게 된다).
 * 목록 키에 filter 를 넣어 필터가 바뀌면 커서와 데이터를 공유하지 않는다(ADR 0002).
 */
export const queryKeys = {
  post: (postId: string) => ['post', postId] as const,
  threadsOfPost: (postId: string) => ['threads', postId] as const,
  threads: (postId: string, filter: CommentFilter) => ['threads', postId, filter] as const,
  repliesOfPost: (postId: string) => ['replies', postId] as const,
  replies: (postId: string, rootId: string, cursor: string) => ['replies', postId, rootId, cursor] as const,
  /** AI 작업: 단건(폴링)과 진행 중 목록(복구)은 서로 다른 루트라 한쪽의 무효화가 다른 쪽을 건드리지 않는다. */
  aiJob: (postId: string, jobId: string) => ['ai-job', postId, jobId] as const,
  aiJobsActive: (postId: string) => ['ai-jobs-active', postId] as const,
}
