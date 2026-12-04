import type { InfiniteData } from '@tanstack/react-query'
import type { Comment } from '../../../types/post'
import { appendUnique, type ServerThread, type ThreadPage } from './adapters'
import { markCommentsDeleted } from './delete'

/**
 * 원댓글 목록 캐시(useInfiniteQuery 의 pages)를 읽고 고치는 순수 함수.
 * 화면은 pages 를 하나의 서버 순서 목록으로 본다. 등록·삭제·답글 더 보기는 캐시를 직접 고치되, 페이지 경계와 커서는 건드리지 않는다.
 * 스레드별 답글 커서는 쿼리 페이지 구조와 맞지 않아(원댓글 한 줄 안에 또 다른 커서가 있다) 쿼리를 따로 두지 않고 여기서 병합한다.
 */

export type ThreadPages = InfiniteData<ThreadPage, string | null>

export interface ThreadsView {
  threads: ServerThread[]
  nextCursor: string | null
}

/** 페이지를 이어 붙인다. 커서 구간이 겹쳐 같은 원댓글이 두 번 오면 먼저 온 것만 둔다. */
export function selectThreads(data: ThreadPages): ThreadsView {
  const threads = data.pages.reduce<ServerThread[]>((all, page) => appendUnique(all, page.threads, (t) => t.root.id), [])
  return { threads, nextCursor: data.pages.at(-1)?.nextCursor ?? null }
}

function mapPages(data: ThreadPages, change: (page: ThreadPage) => ThreadPage): ThreadPages {
  return { ...data, pages: data.pages.map(change) }
}

export function markDeletedInPages(data: ThreadPages, ids: ReadonlySet<string>): ThreadPages {
  return mapPages(data, (page) => ({ ...page, threads: markCommentsDeleted(page.threads, ids) }))
}

/**
 * 등록 결과를 병합한 목록(planAfterCreate 의 merge)을 페이지에 되돌려 쓴다.
 * 이미 있는 원댓글은 자기 자리에서 바뀐 값으로 교체하고, 새 원댓글은 마지막 페이지 끝에 붙인다(병합은 목록 끝까지 읽었을 때만 한다).
 */
export function withMergedThreads(data: ThreadPages, merged: readonly ServerThread[]): ThreadPages {
  const byRoot = new Map(merged.map((t) => [t.root.id, t]))
  const known = new Set(data.pages.flatMap((page) => page.threads.map((t) => t.root.id)))
  const added = merged.filter((t) => !known.has(t.root.id))
  const lastIndex = data.pages.length - 1
  return {
    ...data,
    pages: data.pages.map((page, i) => ({
      ...page,
      threads: [...page.threads.map((t) => byRoot.get(t.root.id) ?? t), ...(i === lastIndex ? added : [])],
    })),
  }
}

/**
 * 답글 더 보기의 응답을 해당 원댓글에 붙인다. 요청한 커서가 지금 그 스레드의 다음 커서와 같을 때만 적용한다:
 * 그 사이 목록을 처음부터 다시 읽었다면 응답은 낡았으므로 버린다.
 */
export function withMoreReplies(
  data: ThreadPages,
  rootId: string,
  cursor: string,
  page: { replies: readonly Comment[]; nextCursor: string | null },
): ThreadPages {
  return mapPages(data, (p) => ({
    ...p,
    threads: p.threads.map((t) =>
      t.root.id === rootId && t.nextRepliesCursor === cursor
        ? { ...t, replies: appendUnique(t.replies, page.replies, (c) => c.id), nextRepliesCursor: page.nextCursor }
        : t,
    ),
  }))
}
