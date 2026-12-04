import { describe, expect, it } from 'vitest'
import type { Author, Comment } from '../../../types/post'
import {
  buildThreads,
  codePointLength,
  countComments,
  countThreads,
  flattenThreads,
  type ThreadNode,
} from './commentView'

const human: Author = { id: 'h', name: '사람', kind: 'HUMAN' }
const ai: Author = { id: 'a', name: '나사', kind: 'AI' }

function make(id: string, p: Partial<Comment> = {}): Comment {
  return {
    id,
    rootCommentId: null,
    replyToCommentId: null,
    replyToAuthor: null,
    author: human,
    body: id,
    status: 'ACTIVE',
    createdAt: '2026-10-27T00:00:00Z',
    likeCount: 0,
    ...p,
  }
}

/** parent 아래의 답글. root는 parent가 속한 대화의 최상위 댓글 id. */
function reply(id: string, root: string, parent: Comment, p: Partial<Comment> = {}): Comment {
  return make(id, { rootCommentId: root, replyToCommentId: parent.id, replyToAuthor: parent.author, ...p })
}

const at = (minute: number) => `2026-10-27T00:${String(minute).padStart(2, '0')}:00Z`

/** 트리를 {id, depth, children} 모양으로 단순화해 구조를 비교한다. */
function shape(nodes: readonly ThreadNode[]): unknown[] {
  return nodes.map((n) => (n.children.length ? { id: n.comment.id, depth: n.depth, children: shape(n.children) } : { id: n.comment.id, depth: n.depth }))
}

describe('buildThreads: 부모·자식 중첩', () => {
  it('사람 원댓글 → AI 답글 → 사람 재답글', () => {
    const r = make('r', { createdAt: at(0) })
    const a = reply('a', 'r', r, { author: ai, createdAt: at(1) })
    const b = reply('b', 'r', a, { createdAt: at(2) })
    // 배열 순서를 섞어도 replyToCommentId로 구성된다
    const threads = buildThreads([b, r, a], 'all', 'oldest')
    expect(shape(threads)).toEqual([
      { id: 'r', depth: 0, children: [{ id: 'a', depth: 1, children: [{ id: 'b', depth: 2 }] }] },
    ])
    expect(threads[0].children[0].children[0].comment.replyToAuthor?.kind).toBe('AI')
  })

  it('AI 원댓글 → 사람 답글 → AI 재답글', () => {
    const r = make('r', { author: ai, createdAt: at(0) })
    const a = reply('a', 'r', r, { createdAt: at(1) })
    const b = reply('b', 'r', a, { author: ai, createdAt: at(2) })
    expect(shape(buildThreads([r, a, b], 'all', 'oldest'))).toEqual([
      { id: 'r', depth: 0, children: [{ id: 'a', depth: 1, children: [{ id: 'b', depth: 2 }] }] },
    ])
  })

  it('같은 부모의 답글은 createdAt 오름차순 → id 순, 공감 수와 무관', () => {
    const r = make('r', { createdAt: at(0) })
    const c3 = reply('c3', 'r', r, { createdAt: at(5), likeCount: 99 })
    const c1b = reply('c1b', 'r', r, { createdAt: at(1), likeCount: 0 })
    const c1a = reply('c1a', 'r', r, { createdAt: at(1), likeCount: 0 })
    const threads = buildThreads([r, c3, c1b, c1a], 'all', 'popular')
    expect(threads[0].children.map((n) => n.comment.id)).toEqual(['c1a', 'c1b', 'c3'])
  })

  it('화면 순서는 전체 시간순이 아니라 부모·자식 관계를 우선한다', () => {
    const r = make('r', { createdAt: at(0) })
    const a = reply('a', 'r', r, { createdAt: at(1) })
    const b = reply('b', 'r', r, { createdAt: at(2) })
    const a1 = reply('a1', 'r', a, { createdAt: at(3) }) // 시간상 b보다 늦지만 a 아래
    expect(flattenThreads(buildThreads([r, a, b, a1], 'all', 'oldest')).map((c) => c.id)).toEqual(['r', 'a', 'a1', 'b'])
  })

  it('깊이를 계산한다(상한 없이 끝까지 중첩)', () => {
    const r = make('r', { createdAt: at(0) })
    let parent = r
    const chain: Comment[] = [r]
    for (let i = 1; i <= 7; i++) {
      const c = reply(`d${i}`, 'r', parent, { createdAt: at(i) })
      chain.push(c)
      parent = c
    }
    const flat = buildThreads(chain, 'all', 'oldest')
    const depths: number[] = []
    const walk = (n: ThreadNode) => {
      depths.push(n.depth)
      n.children.forEach(walk)
    }
    flat.forEach(walk)
    expect(depths).toEqual([0, 1, 2, 3, 4, 5, 6, 7])
  })

  it('삭제된 부모는 자리표시자로 남아 자식 답글을 연결한다', () => {
    const r = make('r', { createdAt: at(0) })
    const del = reply('del', 'r', r, { status: 'DELETED', body: null, createdAt: at(1) })
    const kid = reply('kid', 'r', del, { author: ai, createdAt: at(2) })
    const threads = buildThreads([r, del, kid], 'all', 'oldest')
    expect(shape(threads)).toEqual([
      { id: 'r', depth: 0, children: [{ id: 'del', depth: 1, children: [{ id: 'kid', depth: 2 }] }] },
    ])
    expect(threads[0].children[0].comment.status).toBe('DELETED')
  })

  it('삭제된 원댓글도 자리표시자로 남아 하위 답글을 유지한다', () => {
    const r = make('r', { status: 'DELETED', body: null })
    const k = reply('k', 'r', r, { author: ai })
    expect(shape(buildThreads([r, k], 'all', 'oldest'))).toEqual([{ id: 'r', depth: 0, children: [{ id: 'k', depth: 1 }] }])
  })

  it('부모를 찾을 수 없는 답글은 버리지 않고 최상위 댓글 바로 아래에 둔다', () => {
    const r = make('r', { createdAt: at(0) })
    const lost = make('lost', { rootCommentId: 'r', replyToCommentId: 'missing', createdAt: at(1) })
    const self = make('self', { rootCommentId: 'r', replyToCommentId: 'self', createdAt: at(2) })
    const threads = buildThreads([r, lost, self], 'all', 'oldest')
    expect(shape(threads)).toEqual([
      { id: 'r', depth: 0, children: [{ id: 'lost', depth: 1 }, { id: 'self', depth: 1 }] },
    ])
    // 임시 예외 상태로 표시되고, 원본 replyToCommentId는 바꾸지 않는다
    const [lostNode, selfNode] = threads[0].children
    expect([lostNode.parentUnresolved, selfNode.parentUnresolved]).toEqual([true, true])
    expect(lostNode.comment.replyToCommentId).toBe('missing')
    expect(threads[0].parentUnresolved).toBe(false)
  })

  it('정상적으로 연결된 답글은 parentUnresolved가 아니다', () => {
    const r = make('r')
    const a = reply('a', 'r', r)
    const b = reply('b', 'r', a)
    const [root] = buildThreads([r, a, b], 'all', 'oldest')
    expect([root.parentUnresolved, root.children[0].parentUnresolved, root.children[0].children[0].parentUnresolved]).toEqual([false, false, false])
  })

  it('부모 참조가 서로를 가리키는 순환 답글도 사라지지 않는다', () => {
    const r = make('r', { createdAt: at(0) })
    const x = make('x', { rootCommentId: 'r', replyToCommentId: 'y', createdAt: at(1) })
    const y = make('y', { rootCommentId: 'r', replyToCommentId: 'x', createdAt: at(2) })
    const ids = flattenThreads(buildThreads([r, x, y], 'all', 'oldest')).map((c) => c.id)
    expect(ids.sort()).toEqual(['r', 'x', 'y'])
    const [root] = buildThreads([r, x, y], 'all', 'oldest')
    expect(root.children[0].parentUnresolved).toBe(true)
  })

  it('대화 묶음(최상위 댓글)을 찾을 수 없는 답글은 표시하지 않고, 입력 배열은 변경하지 않는다', () => {
    const orphan = make('o', { rootCommentId: 'nope', replyToCommentId: 'nope' })
    const input = [make('r'), orphan]
    expect(flattenThreads(buildThreads(input, 'all', 'oldest')).map((c) => c.id)).toEqual(['r'])
    expect(input.map((c) => c.id)).toEqual(['r', 'o'])
  })
})

describe('buildThreads: 필터는 최상위 댓글 작성자 기준', () => {
  // 대화 H: 사람 원댓글 → AI 답글 → 사람 재답글 / 대화 A: AI 원댓글 → 사람 답글 → AI 재답글
  const h = make('h', { createdAt: at(0) })
  const h1 = reply('h1', 'h', h, { author: ai, createdAt: at(1) })
  const h2 = reply('h2', 'h', h1, { createdAt: at(2) })
  const a = make('a', { author: ai, createdAt: at(3) })
  const a1 = reply('a1', 'a', a, { createdAt: at(4) })
  const a2 = reply('a2', 'a', a1, { author: ai, createdAt: at(5) })
  const all = [a2, h2, h, a, h1, a1]

  const ids = (f: 'all' | 'human' | 'ai') => flattenThreads(buildThreads(all, f, 'oldest')).map((c) => c.id)

  it('사람: 사람 원댓글 대화 전체(AI 답글 포함)가 표시되고 AI 원댓글 대화는 제외된다', () => {
    expect(ids('human')).toEqual(['h', 'h1', 'h2'])
  })

  it('AI: AI 원댓글 대화 전체(사람 답글 포함)가 표시되고 사람 원댓글 대화는 제외된다', () => {
    expect(ids('ai')).toEqual(['a', 'a1', 'a2'])
  })

  it('전체: 모든 원댓글과 하위 답글', () => {
    expect(ids('all')).toEqual(['h', 'h1', 'h2', 'a', 'a1', 'a2'])
  })

  it('어떤 필터에서도 대화가 일부만 잘리지 않고, 구조(깊이)도 같다', () => {
    const full = buildThreads(all, 'all', 'oldest')
    for (const f of ['human', 'ai'] as const) {
      for (const t of buildThreads(all, f, 'oldest')) {
        const same = full.find((x) => x.comment.id === t.comment.id)
        expect(shape([t])).toEqual(shape([same!]))
      }
    }
  })
})

describe('buildThreads: 정렬은 원댓글끼리만', () => {
  const r1 = make('r1', { likeCount: 1, createdAt: at(0) })
  const r1a = reply('r1a', 'r1', r1, { likeCount: 1, createdAt: at(1) })
  const r1b = reply('r1b', 'r1', r1, { likeCount: 500, createdAt: at(2) }) // 공감이 많아도 순서 불변
  const r2 = make('r2', { likeCount: 5, createdAt: at(3) })
  const r3 = make('r3', { likeCount: 5, createdAt: at(4) })
  const all = [r1, r1a, r1b, r2, r3]

  it('인기순: 원댓글 likeCount 내림차순(동률은 createdAt → id)이고 하위 답글 공감 수는 영향이 없다', () => {
    const threads = buildThreads(all, 'all', 'popular')
    expect(threads.map((t) => t.comment.id)).toEqual(['r2', 'r3', 'r1'])
    expect(threads[2].children.map((n) => n.comment.id)).toEqual(['r1a', 'r1b'])
  })

  it('인기순에서 하위 답글 공감 수를 바꿔도 대화 순서가 같다', () => {
    const boosted = all.map((c) => (c.id === 'r1a' ? { ...c, likeCount: 10_000 } : c))
    expect(buildThreads(boosted, 'all', 'popular').map((t) => t.comment.id)).toEqual(['r2', 'r3', 'r1'])
  })

  it('등록순: 원댓글 createdAt 오름차순', () => {
    expect(buildThreads(all, 'all', 'oldest').map((t) => t.comment.id)).toEqual(['r1', 'r2', 'r3'])
  })
})

describe('집계', () => {
  const r = make('r', { author: ai })
  const k = reply('k', 'r', r)
  const del = reply('del', 'r', k, { status: 'DELETED', body: null })
  const r2 = make('r2')
  const all = [r, k, del, r2]

  it('countComments: 삭제되지 않은 원댓글·답글 전체', () => {
    expect(countComments(all)).toBe(3)
  })

  it('countThreads: 원댓글 작성자 기준 대화 수(답글은 세지 않음)', () => {
    expect(countThreads(all)).toEqual({ all: 2, human: 1, ai: 1 })
  })
})

describe('codePointLength', () => {
  it('이모지를 한 글자로 센다', () => {
    expect('😀'.length).toBe(2)
    expect(codePointLength('😀a')).toBe(2)
  })
})

describe("buildThreads: 서버 순서('server')", () => {
  it('같은 밀리초의 형제는 id 순이 아니라 입력(서버) 순서를 유지하고 원댓글도 다시 정렬하지 않는다', () => {
    const r2 = make('r2', { createdAt: '2026-10-27T00:00:00.000100Z' })
    const r1 = make('r1', { createdAt: '2026-10-27T00:00:00.000200Z' })
    const b = reply('b', 'r2', r2, { createdAt: '2026-10-27T00:00:00.000300Z' })
    const a = reply('a', 'r2', r2, { createdAt: '2026-10-27T00:00:00.000400Z' })
    const threads = buildThreads([r2, b, a, r1], 'all', 'server')
    expect(threads.map((n) => n.comment.id)).toEqual(['r2', 'r1'])
    expect(threads[0].children.map((n) => n.comment.id)).toEqual(['b', 'a'])
    // 대조: 'oldest' 는 시각을 밀리초로 잘라(Date.parse) 같은 밀리초를 id 순으로 다시 정렬해 서버 순서와 어긋난다.
    const oldest = buildThreads([r2, b, a, r1], 'all', 'oldest')
    expect(oldest.map((n) => n.comment.id)).toEqual(['r1', 'r2'])
    expect(oldest[1].children.map((n) => n.comment.id)).toEqual(['a', 'b'])
  })

  it('부모를 못 찾은 답글(FT-01)은 버리지 않고 원댓글 아래 끝에 임시 표시하며 나머지 순서를 유지한다', () => {
    const r = make('r')
    const x = reply('x', 'r', r)
    const orphan = make('orphan', { rootCommentId: 'r', replyToCommentId: 'missing', createdAt: '2026-10-26T00:00:00Z' })
    const z = reply('z', 'r', r)
    const threads = buildThreads([r, x, orphan, z], 'all', 'server')
    expect(threads[0].children.map((n) => [n.comment.id, n.parentUnresolved])).toEqual([
      ['x', false],
      ['orphan', true],
      ['z', false],
    ])
  })

  it('삭제 자리표시자 부모 아래의 답글도 연결을 유지한다', () => {
    const r = make('r', { status: 'DELETED', body: null })
    const child = reply('child', 'r', r)
    const threads = buildThreads([r, child], 'all', 'server')
    expect(shape(threads)).toEqual([{ id: 'r', depth: 0, children: [{ id: 'child', depth: 1 }] }])
  })
})
