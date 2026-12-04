import { describe, expect, it } from 'vitest'
import type { Author, Comment } from '../../../types/post'
import type { ServerThread } from './adapters'
import { ApiError } from './api'
import { draftAfterCreate, mapSubmitError, planAfterCreate, resolveSubmitKey } from './submit'

const human: Author = { id: 'h', name: '사람', kind: 'HUMAN' }

function comment(id: string, p: Partial<Comment> = {}): Comment {
  return {
    id,
    rootCommentId: null,
    replyToCommentId: null,
    replyToAuthor: null,
    author: human,
    body: id,
    status: 'ACTIVE',
    createdAt: '2026-10-30T05:00:00.000000Z',
    canDelete: true,
    ...p,
  }
}

function thread(root: string, replies: Comment[] = [], p: Partial<ServerThread> = {}): ServerThread {
  return { root: comment(root), replies, replyCount: replies.length, nextRepliesCursor: null, ...p }
}

describe('resolveSubmitKey', () => {
  const current = { body: '안녕', replyToCommentId: null }

  it('키가 없으면 새로 만든다', () => {
    expect(resolveSubmitKey(null, current, () => 'k1')).toEqual({ key: 'k1', ...current })
  })

  it('같은 본문·같은 대상이면 저장된 키를 재사용하고 새 키를 만들지 않는다', () => {
    const saved = { key: 'old', ...current }
    let made = 0
    const got = resolveSubmitKey(saved, { ...current }, () => `new${++made}`)
    expect(got).toBe(saved)
    expect(made).toBe(0)
  })

  it('본문을 편집하면(공백 한 글자 차이도) 새 키다', () => {
    const saved = { key: 'old', ...current }
    expect(resolveSubmitKey(saved, { ...current, body: '안녕 ' }, () => 'new').key).toBe('new')
  })

  it('답글 대상이 바뀌면(없음↔있음, 다른 대상) 새 키다', () => {
    const saved = { key: 'old', ...current }
    expect(resolveSubmitKey(saved, { ...current, replyToCommentId: 'p' }, () => 'new').key).toBe('new')
    const replied = { key: 'old2', body: '안녕', replyToCommentId: 'p' }
    expect(resolveSubmitKey(replied, { ...current, replyToCommentId: 'q' }, () => 'new').key).toBe('new')
    expect(resolveSubmitKey(replied, current, () => 'new').key).toBe('new')
  })
})

describe('planAfterCreate: 원댓글', () => {
  it('끝까지 로드된 목록이면 끝에 병합한다(서버 순서와 같다)', () => {
    const plan = planAfterCreate([thread('a'), thread('b')], null, 'all', comment('n'))
    expect(plan.kind).toBe('merge')
    if (plan.kind === 'merge') {
      expect(plan.threads.map((t) => t.root.id)).toEqual(['a', 'b', 'n'])
      expect(plan.threads[2]).toMatchObject({ replies: [], replyCount: 0, nextRepliesCursor: null })
    }
  })

  it('다음 페이지가 있으면(nextCursor) 병합하지 않고 재조회한다', () => {
    expect(planAfterCreate([thread('a')], 'cursor', 'all', comment('n'))).toEqual({ kind: 'refetch', resetFilter: false })
  })

  it('필터가 전체가 아니면(AI·사람 모두) 항상 전체로 바꿔 재조회한다(제출 성공 시 필터를 전체로)', () => {
    expect(planAfterCreate([thread('a')], null, 'ai', comment('n'))).toEqual({ kind: 'refetch', resetFilter: true })
    expect(planAfterCreate([thread('a')], null, 'human', comment('n'))).toEqual({ kind: 'refetch', resetFilter: true })
    expect(planAfterCreate([thread('a')], 'cursor', 'human', comment('n'))).toEqual({ kind: 'refetch', resetFilter: true })
  })

  it('이미 있는 id(같은 키 재생)는 중복해서 넣지 않는다', () => {
    const plan = planAfterCreate([thread('a'), thread('n')], null, 'all', comment('n'))
    expect(plan.kind === 'merge' && plan.threads.map((t) => t.root.id)).toEqual(['a', 'n'])
  })
})

describe('planAfterCreate: 답글', () => {
  const root = comment('r')
  const reply = (id: string, parent: Comment) => comment(id, { rootCommentId: 'r', replyToCommentId: parent.id })

  it('스레드 답글이 끝까지 와 있고 직접 부모가 로드돼 있으면 스레드 끝에 병합하고 replyCount 를 늘린다', () => {
    const c1 = reply('c1', root)
    const plan = planAfterCreate([thread('r', [c1]), thread('x')], null, 'all', reply('n', c1))
    expect(plan.kind).toBe('merge')
    if (plan.kind === 'merge') {
      expect(plan.threads[0].replies.map((r) => r.id)).toEqual(['c1', 'n'])
      expect(plan.threads[0].replyCount).toBe(2)
      expect(plan.threads[1].replies).toEqual([])
    }
  })

  it('답글은 어떤 필터에서든 필터를 바꾸지 않고 병합한다(보던 대화에 머문다)', () => {
    for (const filter of ['all', 'human', 'ai'] as const) {
      expect(planAfterCreate([thread('r')], null, filter, reply('n', root)).kind).toBe('merge')
    }
  })

  it('원댓글에 바로 답해도 병합한다', () => {
    expect(planAfterCreate([thread('r')], null, 'all', reply('n', root)).kind).toBe('merge')
  })

  it('스레드에 더 받을 답글이 있으면(nextRepliesCursor) 병합하지 않고 재조회한다', () => {
    const plan = planAfterCreate([thread('r', [], { nextRepliesCursor: 'c' })], null, 'all', reply('n', root))
    expect(plan).toEqual({ kind: 'refetch', resetFilter: false })
  })

  it('직접 부모가 로드되지 않았으면 재조회한다(부모 없는 노드가 생기지 않게)', () => {
    const plan = planAfterCreate([thread('r')], null, 'all', comment('n', { rootCommentId: 'r', replyToCommentId: 'unloaded' }))
    expect(plan).toEqual({ kind: 'refetch', resetFilter: false })
  })

  it('스레드가 목록에 없으면 재조회한다', () => {
    expect(planAfterCreate([thread('x')], null, 'all', reply('n', root))).toEqual({ kind: 'refetch', resetFilter: false })
  })

  it('이미 있는 답글 id 는 중복해서 넣지 않는다', () => {
    const c1 = reply('c1', root)
    const plan = planAfterCreate([thread('r', [c1])], null, 'all', c1)
    expect(plan.kind === 'merge' && plan.threads[0].replies).toHaveLength(1)
  })
})

describe('mapSubmitError', () => {
  const api = (kind: ApiError['kind'], status: number | null, code: string | null = null) => new ApiError(kind, status, code, 'req-1')

  it('연결 실패·타임아웃·5xx·잘못된 성공 응답은 같은 키로 다시 시도한다', () => {
    for (const e of [api('network', null), api('server', 500, 'INTERNAL_ERROR'), api('server', 502), api('bad-response', 201)]) {
      expect(mapSubmitError(e)).toMatchObject({ keepKey: true, targetGone: false, message: '등록하지 못했어요. 다시 시도해 주세요.' })
    }
  })

  it('답글 대상이 없어졌거나 삭제됐으면 targetGone, 키는 버린다', () => {
    expect(mapSubmitError(api('not-found', 404, 'REPLY_TARGET_NOT_FOUND'))).toMatchObject({ targetGone: true, keepKey: false })
    expect(mapSubmitError(api('server', 409, 'REPLY_TARGET_DELETED'))).toMatchObject({ targetGone: true, keepKey: false })
  })

  it('검증 오류·401·게시글 없음은 각각 고정 문구이고 키를 버린다', () => {
    expect(mapSubmitError(api('server', 400, 'VALIDATION_ERROR'))).toMatchObject({ keepKey: false, message: expect.stringContaining('1~1,000자') })
    expect(mapSubmitError(api('server', 401, 'UNAUTHENTICATED'))).toMatchObject({ keepKey: false, message: '지금은 댓글을 쓸 수 없어요.' })
    expect(mapSubmitError(api('not-found', 404, 'POST_NOT_FOUND'))).toMatchObject({ keepKey: false, message: '게시글을 찾을 수 없어요.' })
  })

  it('멱등 충돌·키 오류·413·415 등 그 밖의 4xx 는 일반 실패 문구이고 키를 버려 다음 제출은 새 키를 쓴다', () => {
    for (const e of [api('server', 409, 'IDEMPOTENCY_CONFLICT'), api('server', 400, 'IDEMPOTENCY_KEY_INVALID'), api('server', 413, 'PAYLOAD_TOO_LARGE'), api('server', 415)]) {
      expect(mapSubmitError(e)).toMatchObject({ keepKey: false, targetGone: false, message: '등록하지 못했어요. 다시 시도해 주세요.' })
    }
  })

  it('서버 message 나 requestId 를 문구에 쓰지 않는다', () => {
    expect(mapSubmitError(api('server', 400, 'VALIDATION_ERROR')).message).not.toContain('req-1')
  })

  it('ApiError 가 아닌 예외는 일반 실패 문구이고 키를 버린다', () => {
    expect(mapSubmitError(new TypeError('x'))).toMatchObject({ keepKey: false, message: '등록하지 못했어요. 다시 시도해 주세요.' })
  })
})

describe('draftAfterCreate', () => {
  const submitted = { key: 'k', body: '본문', replyToCommentId: 'c1' }
  const draft = { body: '본문', replyTo: { id: 'c1', authorName: '나사' }, submit: submitted }

  it('제출한 내용 그대로면 초안을 전부 비운다', () => {
    expect(draftAfterCreate(draft, submitted)).toEqual({ body: '', replyTo: null, submit: null })
  })

  it('요청 중에 본문을 더 입력했으면 그 입력은 남기고 키만 지운다', () => {
    const typed = { ...draft, body: '본문 그리고 더' }
    expect(draftAfterCreate(typed, submitted)).toEqual({ ...typed, submit: null })
  })

  it('요청 중에 답글 대상을 바꿨으면(해제 포함) 그 선택을 남기고 키만 지운다', () => {
    const other = { ...draft, replyTo: { id: 'c2', authorName: '토리' } }
    expect(draftAfterCreate(other, submitted)).toEqual({ ...other, submit: null })
    const cleared = { ...draft, replyTo: null }
    expect(draftAfterCreate(cleared, submitted)).toEqual({ ...cleared, submit: null })
  })
})
