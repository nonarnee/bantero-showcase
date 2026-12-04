// @vitest-environment jsdom
import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { StrictMode } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { renderWithQuery as render } from '../../test/queryWrapper'
import { apiError, deferred, installFakeApi, json, noContent, type FakeCall } from '../../test/fakeApi'
import { BOT, ME, comment, postBody, replyPage, thread, threadPage } from '../../test/serverData'
import { ServerPostPage } from './ServerPostPage'

/**
 * ServerPostPage 의 서버 상태 동작을 가짜 서버로 고정하는 특성화 시험.
 * 라이브러리를 바꿔도 같은 시험이 통과해야 하므로 내부 상태가 아니라 요청과 화면만 본다.
 * 순서가 결과를 바꾸는 시험은 deferred 로 응답 도착 순서를 직접 정한다.
 */

afterEach(() => vi.unstubAllGlobals())

const user = () => userEvent.setup()
const cursorOf = (call: FakeCall) => new URLSearchParams(call.path.split('?')[1] ?? '').get('cursor')
const authorKindOf = (call: FakeCall) => new URLSearchParams(call.path.split('?')[1] ?? '').get('authorKind')

const postOk = () => json(postBody())
const heading = () => screen.getByRole('heading', { name: /이야기 나누기/ })

describe('조회', () => {
  it('게시글과 첫 원댓글 목록을 읽어 보여 준다', async () => {
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': () => json(threadPage([thread(comment({ id: 'a' }))])),
    })
    render(<ServerPostPage postId="p1" />)

    expect(await screen.findByText('시험 게시글')).toBeInTheDocument()
    expect(await screen.findByText('a 본문')).toBeInTheDocument()
    expect(heading()).toHaveTextContent('1')
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(1)
  })

  it('StrictMode 의 이중 effect 에서도 같은 화면에 도달한다', async () => {
    installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': () => json(threadPage([thread(comment({ id: 'a' }))])),
    })
    render(
      <StrictMode>
        <ServerPostPage postId="p1" />
      </StrictMode>,
    )
    expect(await screen.findByText('a 본문')).toBeInTheDocument()
    expect(screen.getAllByRole('article')).toHaveLength(1)
  })

  it('게시글이 없으면(404) 다시 시도 버튼 없이 안내만 보인다', async () => {
    installFakeApi({ 'GET /posts/p1': () => apiError(404, 'POST_NOT_FOUND'), 'GET /posts/p1/threads': () => json(threadPage([])) })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByRole('alert')).toHaveTextContent('찾을 수 없어요')
    expect(screen.queryByRole('button', { name: '다시 시도' })).not.toBeInTheDocument()
  })

  it('게시글 조회가 실패하면 다시 시도로 복구한다', async () => {
    const api = installFakeApi({
      'GET /posts/p1': [() => apiError(500, 'INTERNAL'), postOk],
      'GET /posts/p1/threads': () => json(threadPage([])),
    })
    render(<ServerPostPage postId="p1" />)
    await user().click(await screen.findByRole('button', { name: '다시 시도' }))
    expect(await screen.findByText('시험 게시글')).toBeInTheDocument()
    expect(api.callsTo('GET', '/posts/p1')).toHaveLength(3) // post 2 + threads 1 (접두 일치)
  })

  it('목록 조회가 실패하면 다시 시도로 목록만 다시 읽는다', async () => {
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': [() => apiError(500, 'INTERNAL'), () => json(threadPage([thread(comment({ id: 'a' }))]))],
    })
    render(<ServerPostPage postId="p1" />)
    await user().click(await screen.findByRole('button', { name: '다시 시도' }))
    expect(await screen.findByText('a 본문')).toBeInTheDocument()
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(2)
    expect(api.calls.filter((c) => c.path === '/posts/p1')).toHaveLength(1) // 게시글은 다시 읽지 않는다
  })
})

describe('필터와 더 보기', () => {
  it('필터를 바꾸면 서버에 authorKind 로 처음부터 다시 묻고, 진행 중이던 이전 요청은 중단한다', async () => {
    const aiPage = deferred()
    const api = installFakeApi({
      'GET /posts/p1': () => json(postBody(2, { all: 2, human: 1, ai: 1 })),
      'GET /posts/p1/threads': [
        () => json(threadPage([thread(comment({ id: 'h' })), thread(comment({ id: 'b', by: BOT }))], 'c1')),
        aiPage.handler,
        () => json(threadPage([thread(comment({ id: 'h2' }))])),
      ],
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText('h 본문')
    const u = user()

    await u.click(screen.getByRole('button', { name: /^AI 원댓글/ }))
    await u.click(screen.getByRole('button', { name: /^사람 원댓글/ }))

    const [, ai, human] = api.callsTo('GET', '/posts/p1/threads')
    expect([authorKindOf(ai), cursorOf(ai)]).toEqual(['AI', null]) // 커서는 버린다
    expect([authorKindOf(human), cursorOf(human)]).toEqual(['HUMAN', null])
    expect(ai.signal?.aborted).toBe(true)
    expect(await screen.findByText('h2 본문')).toBeInTheDocument()
    expect(screen.queryByText('h 본문')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '댓글 더 보기' })).not.toBeInTheDocument()
  })

  it('필터를 바꿨다가 돌아오면 캐시를 쓰지 않고 처음부터 다시 읽는다', async () => {
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': [
        () => json(threadPage([thread(comment({ id: 'a' }))])),
        () => json(threadPage([])),
        () => json(threadPage([thread(comment({ id: 'a2' }))])),
      ],
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await screen.findByText('a 본문')
    await u.click(screen.getByRole('button', { name: /^AI 원댓글/ }))
    await screen.findByText('AI가 쓴 원댓글이 아직 없어요.')
    await u.click(screen.getByRole('button', { name: /^전체 원댓글/ }))

    expect(await screen.findByText('a2 본문')).toBeInTheDocument()
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(3)
  })

  it('댓글 더 보기는 커서로 이어 읽고, 겹쳐 온 id 는 한 번만 보여 준다', async () => {
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': [
        () => json(threadPage([thread(comment({ id: 'a' }))], 'c1')),
        () => json(threadPage([thread(comment({ id: 'a' })), thread(comment({ id: 'b' }))])),
      ],
    })
    render(<ServerPostPage postId="p1" />)
    await user().click(await screen.findByRole('button', { name: '댓글 더 보기' }))

    expect(await screen.findByText('b 본문')).toBeInTheDocument()
    expect(screen.getAllByText('a 본문')).toHaveLength(1)
    expect(cursorOf(api.callsTo('GET', '/posts/p1/threads')[1])).toBe('c1')
    expect(screen.queryByRole('button', { name: '댓글 더 보기' })).not.toBeInTheDocument()
  })

  it('더 보기가 실패하면 같은 버튼이 다시 시도가 되고, 성공하면 이어 붙는다', async () => {
    installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': [
        () => json(threadPage([thread(comment({ id: 'a' }))], 'c1')),
        () => apiError(500, 'INTERNAL'),
        () => json(threadPage([thread(comment({ id: 'b' }))])),
      ],
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await u.click(await screen.findByRole('button', { name: '댓글 더 보기' }))
    const retry = await screen.findByRole('button', { name: '다시 시도' })
    expect(screen.getByText('a 본문')).toBeInTheDocument() // 이미 읽은 목록은 유지한다
    await u.click(retry)
    expect(await screen.findByText('b 본문')).toBeInTheDocument()
  })

  it('불러오는 중에 더 보기를 다시 눌러도 요청은 한 번이다', async () => {
    const more = deferred()
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': [() => json(threadPage([thread(comment({ id: 'a' }))], 'c1')), more.handler],
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await u.click(await screen.findByRole('button', { name: '댓글 더 보기' }))
    await u.click(await screen.findByRole('button', { name: '불러오는 중…' }))
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(2)
  })

  it('답글 더 보기는 그 스레드의 커서로 읽어 해당 스레드에만 붙인다', async () => {
    const root = comment({ id: 'r' })
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [comment({ id: 'r1', rootCommentId: 'r', replyToCommentId: 'r' })], 'rc1')])),
      'GET /comments/r/replies': () => json(replyPage([comment({ id: 'r2', rootCommentId: 'r', replyToCommentId: 'r' })])),
    })
    render(<ServerPostPage postId="p1" />)
    await user().click(await screen.findByRole('button', { name: '답글 더 보기' }))

    expect(await screen.findByText('r2 본문')).toBeInTheDocument()
    expect(screen.getByText('r1 본문')).toBeInTheDocument()
    expect(cursorOf(api.callsTo('GET', '/comments/r/replies')[0])).toBe('rc1')
    expect(screen.queryByRole('button', { name: '답글 더 보기' })).not.toBeInTheDocument()
  })
})

describe('답글 더 보기의 취소와 실패', () => {
  const root = comment({ id: 'r' })
  const first = comment({ id: 'r1', rootCommentId: 'r', replyToCommentId: 'r' })
  const threadsWithMore = () => json(threadPage([thread(root, [first], 'rc1')]))

  it('응답을 기다리는 중에 필터를 바꾸면 요청은 취소되고, 늦은 응답은 새 목록에 붙지 않는다', async () => {
    const replies = deferred()
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': threadsWithMore,
      'GET /comments/r/replies': replies.handler,
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await u.click(await screen.findByRole('button', { name: '답글 더 보기' }))
    await u.click(screen.getByRole('button', { name: /^사람 원댓글/ }))
    await screen.findByText('r1 본문')
    replies.resolve(json(replyPage([comment({ id: 'r2', rootCommentId: 'r', replyToCommentId: 'r' })])))
    await new Promise((resolve) => setTimeout(resolve, 20))

    expect(api.callsTo('GET', '/comments/r/replies')[0].signal?.aborted).toBe(true)
    expect(screen.queryByText('r2 본문')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '답글 더 보기' })).toBeInTheDocument() // 진행 표시도 새 목록에 남지 않는다
  })

  it('화면이 사라지면 진행 중인 답글 요청을 취소한다', async () => {
    const replies = deferred()
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': threadsWithMore,
      'GET /comments/r/replies': replies.handler,
    })
    const view = render(<ServerPostPage postId="p1" />)
    await user().click(await screen.findByRole('button', { name: '답글 더 보기' }))
    view.unmount()
    await waitFor(() => expect(api.callsTo('GET', '/comments/r/replies')[0].signal?.aborted).toBe(true))
  })

  it('실패하면 같은 버튼이 다시 시도가 되고, 성공하면 이어 붙는다', async () => {
    installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': threadsWithMore,
      'GET /comments/r/replies': [() => apiError(500, 'INTERNAL'), () => json(replyPage([comment({ id: 'r2', rootCommentId: 'r', replyToCommentId: 'r' })]))],
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await u.click(await screen.findByRole('button', { name: '답글 더 보기' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('답글을 더 불러오지 못했어요')
    expect(screen.getByText('r1 본문')).toBeInTheDocument()
    await u.click(screen.getByRole('button', { name: '다시 시도' }))
    expect(await screen.findByText('r2 본문')).toBeInTheDocument()
  })
})

describe('등록', () => {
  const baseRoutes = (extra: Record<string, Parameters<typeof installFakeApi>[0][string]>) =>
    installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': () => json(threadPage([thread(comment({ id: 'a' }))])),
      ...extra,
    })
  const created = (id: string, body: string) => json({ comment: comment({ id, body, by: ME, canDelete: true }) }, 201)
  const write = async (u: ReturnType<typeof user>, text: string) => u.type(await screen.findByRole('textbox', { name: '댓글' }), text)

  it('등록하면 같은 요청 본문으로 한 번 보내고, 응답을 목록에 붙이고 입력을 비운다', async () => {
    const api = baseRoutes({ 'POST /posts/p1/comments': () => created('n', '새 댓글') })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await write(u, '새 댓글')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))

    expect(await screen.findByText('새 댓글', { selector: 'p' })).toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: '댓글' })).toHaveValue('')
    await waitFor(() => expect(screen.getByRole('article', { name: '나의 댓글' })).toHaveFocus()) // 등록한 댓글로 포커스
    const [post] = api.callsTo('POST', '/posts/p1/comments')
    expect(post.body).toEqual({ body: '새 댓글', replyToCommentId: null })
    expect(post.headers['Idempotency-Key']).toBeTruthy()
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(1) // 끝까지 읽은 목록이라 재조회 없이 병합
  })

  it('요청 중 다시 눌러도 등록은 한 번만 나간다', async () => {
    const pending = deferred()
    const api = baseRoutes({ 'POST /posts/p1/comments': pending.handler })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await write(u, '한 번만')
    const submit = screen.getByRole('button', { name: '댓글 등록' })
    await u.click(submit)
    await u.click(await screen.findByRole('button', { name: '등록 중…' }))
    expect(api.callsTo('POST', '/posts/p1/comments')).toHaveLength(1)
  })

  it('같은 틱에 제출이 두 번 들어와도 등록은 한 번만 나간다(렌더 사이의 틈)', async () => {
    const pending = deferred()
    const api = baseRoutes({ 'POST /posts/p1/comments': pending.handler })
    render(<ServerPostPage postId="p1" />)
    await write(user(), '틈')
    const form = screen.getByRole('textbox', { name: '댓글' }).closest('form')!
    act(() => {
      form.requestSubmit()
      form.requestSubmit()
    })
    expect(api.callsTo('POST', '/posts/p1/comments')).toHaveLength(1)
  })

  it('연결이 실패하면 입력을 남기고, 같은 내용의 재시도는 같은 Idempotency-Key 를 쓴다', async () => {
    const api = baseRoutes({
      'POST /posts/p1/comments': [
        () => {
          throw new TypeError('Failed to fetch')
        },
        () => created('n', '다시'),
      ],
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await write(u, '다시')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    expect(await screen.findByRole('alert')).toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: '댓글' })).toHaveValue('다시')

    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    expect(await screen.findByText('다시', { selector: 'p' })).toBeInTheDocument()
    const [first, second] = api.callsTo('POST', '/posts/p1/comments')
    expect(second.headers['Idempotency-Key']).toBe(first.headers['Idempotency-Key'])
  })

  it('실패 뒤 본문을 고치면 새 키를 쓴다', async () => {
    const api = baseRoutes({
      'POST /posts/p1/comments': [
        () => {
          throw new TypeError('Failed to fetch')
        },
        () => created('n', '고침!'),
      ],
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await write(u, '고침')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    await screen.findByRole('alert')
    await u.type(screen.getByRole('textbox', { name: '댓글' }), '!')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    await screen.findByText('고침!', { selector: 'p' })
    const [first, second] = api.callsTo('POST', '/posts/p1/comments')
    expect(second.headers['Idempotency-Key']).not.toBe(first.headers['Idempotency-Key'])
  })

  it('새로고침(다시 마운트) 후에도 초안과 같은 키를 복원한다', async () => {
    const api = baseRoutes({
      'POST /posts/p1/comments': [
        () => {
          throw new TypeError('Failed to fetch')
        },
        () => created('n', '복원'),
      ],
    })
    const first = render(<ServerPostPage postId="p1" />)
    const u = user()
    await write(u, '복원')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    await screen.findByRole('alert')
    first.unmount()

    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByRole('textbox', { name: '댓글' })).toHaveValue('복원')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    await screen.findByText('복원', { selector: 'p' })
    const [a, b] = api.callsTo('POST', '/posts/p1/comments')
    expect(b.headers['Idempotency-Key']).toBe(a.headers['Idempotency-Key'])
  })

  it('필터가 사람/AI 일 때 원댓글을 등록하면 전체로 바꿔 처음부터 다시 읽는다', async () => {
    const api = installFakeApi({
      'GET /posts/p1': postOk,
      'GET /posts/p1/threads': [
        () => json(threadPage([thread(comment({ id: 'a' }))])),
        () => json(threadPage([thread(comment({ id: 'a' }))])),
        () => json(threadPage([thread(comment({ id: 'a' })), thread(comment({ id: 'n', body: '새 댓글', by: ME }))])),
      ],
      'POST /posts/p1/comments': () => created('n', '새 댓글'),
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await screen.findByText('a 본문')
    await u.click(screen.getByRole('button', { name: /^사람 원댓글/ }))
    await screen.findByText('a 본문')
    await write(u, '새 댓글')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))

    expect(await screen.findByText('새 댓글', { selector: 'p' })).toBeInTheDocument()
    const reads = api.callsTo('GET', '/posts/p1/threads')
    expect(reads).toHaveLength(3)
    expect([authorKindOf(reads[2]), cursorOf(reads[2])]).toEqual([null, null])
    expect(screen.getByRole('button', { name: /^전체 원댓글/ })).toHaveAttribute('aria-pressed', 'true')
    await waitFor(() => expect(screen.getByRole('article', { name: '나의 댓글' })).toHaveFocus()) // 다시 읽은 목록이 도착한 뒤 포커스
  })
})

describe('삭제', () => {
  const mine = comment({ id: 'x', body: '내 댓글', by: ME, canDelete: true })
  const withMine = (extra: Record<string, Parameters<typeof installFakeApi>[0][string]>, threads: Parameters<typeof installFakeApi>[0][string] = () => json(threadPage([thread(mine)]))) =>
    installFakeApi({ 'GET /posts/p1': postOk, 'GET /posts/p1/threads': threads, ...extra })
  const openConfirm = async (u: ReturnType<typeof user>) => {
    await u.click(await screen.findByRole('button', { name: '나의 댓글 삭제' }))
    return screen.getByRole('group', { name: '삭제 확인' })
  }

  it('확인 후 삭제하면 자리표시자로 바뀌고 헤더 수를 다시 읽는다', async () => {
    const api = withMine({ 'DELETE /comments/x': noContent })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    const group = await openConfirm(u)
    await u.click(within(group).getByRole('button', { name: '삭제' }))

    expect(await screen.findByText('삭제된 댓글입니다')).toBeInTheDocument()
    expect(screen.queryByText('내 댓글')).not.toBeInTheDocument()
    expect(api.calls.filter((c) => c.method === 'GET' && c.path === '/posts/p1')).toHaveLength(2)
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(1) // 목록은 다시 읽지 않는다
  })

  it('취소하거나 Esc 를 누르면 요청 없이 닫힌다', async () => {
    const api = withMine({ 'DELETE /comments/x': noContent })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    const group = await openConfirm(u)
    await u.click(within(group).getByRole('button', { name: '취소' }))
    expect(screen.queryByRole('group', { name: '삭제 확인' })).not.toBeInTheDocument()
    await openConfirm(u)
    await u.keyboard('{Escape}')
    expect(screen.queryByRole('group', { name: '삭제 확인' })).not.toBeInTheDocument()
    expect(api.callsTo('DELETE', '/comments/x')).toHaveLength(0)
  })

  it('삭제 요청 중 다시 눌러도 요청은 한 번이다', async () => {
    const pending = deferred()
    const api = withMine({ 'DELETE /comments/x': pending.handler })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    const group = await openConfirm(u)
    await u.click(within(group).getByRole('button', { name: '삭제' }))
    await u.click(await within(group).findByRole('button', { name: '삭제 중…' }))
    expect(api.callsTo('DELETE', '/comments/x')).toHaveLength(1)
  })

  it('이미 지워졌거나 권한이 없다는 응답(404·403)이면 확인 영역에 오류를 보이고 목록과 건수를 서버 기준으로 다시 읽는다', async () => {
    const api = withMine({ 'DELETE /comments/x': () => apiError(403, 'FORBIDDEN') })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    const group = await openConfirm(u)
    await u.click(within(group).getByRole('button', { name: '삭제' }))

    await waitFor(() => expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(2))
    expect(await screen.findByText(/목록을 다시 불러와요/)).toBeInTheDocument()
    expect(api.calls.filter((c) => c.method === 'GET' && c.path === '/posts/p1')).toHaveLength(2)
  })

  it('목록을 다시 읽는 중에 삭제가 끝나면, 삭제 전 본문을 담은 새 응답이 와도 되살아나지 않는다', async () => {
    const del = deferred()
    const reloading = deferred()
    const api = withMine(
      { 'DELETE /comments/x': del.handler },
      [
        () => json(threadPage([thread(mine)])),
        reloading.handler,
        () => json(threadPage([thread(mine)])), // 삭제 뒤 다시 읽었는데도 서버 스냅샷이 아직 삭제 전 본문을 담은 경우
      ],
    )
    render(<ServerPostPage postId="p1" />)
    const u = user()
    const group = await openConfirm(u)
    await u.click(within(group).getByRole('button', { name: '삭제' }))
    await u.click(screen.getByRole('button', { name: /^AI 원댓글/ })) // 목록이 로딩으로 돌아가 댓글 UI 가 사라진다
    del.resolve(noContent())

    expect(await screen.findByText('삭제된 댓글입니다')).toBeInTheDocument()
    expect(screen.queryByText('내 댓글')).not.toBeInTheDocument()
    // 두 번째 목록 요청은 새 읽기가 시작되며 중단됐다
    expect(api.callsTo('GET', '/posts/p1/threads')[1].signal?.aborted).toBe(true)
  })
})

describe('늦게 도착한 응답', () => {
  it('헤더 수는 나중에 보낸 요청의 응답만 반영한다', async () => {
    const olderRefresh = deferred()
    const newerRefresh = deferred()
    const x = comment({ id: 'x', by: ME, canDelete: true })
    const api = installFakeApi({
      'GET /posts/p1': [postOk, olderRefresh.handler, newerRefresh.handler],
      'GET /posts/p1/threads': () => json(threadPage([thread(x)])),
      'DELETE /comments/x': noContent,
      'POST /posts/p1/comments': () => json({ comment: comment({ id: 'n', body: '새 댓글', by: ME }) }, 201),
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    // 삭제 → 첫 번째 재조회(older), 등록 → 두 번째 재조회(newer)
    await u.click(await screen.findByRole('button', { name: '나의 댓글 삭제' }))
    await u.click(within(screen.getByRole('group', { name: '삭제 확인' })).getByRole('button', { name: '삭제' }))
    await screen.findByText('삭제된 댓글입니다')
    await u.type(screen.getByRole('textbox', { name: '댓글' }), '새 댓글')
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    await waitFor(() => expect(api.calls.filter((c) => c.method === 'GET' && c.path === '/posts/p1')).toHaveLength(3))

    newerRefresh.resolve(json(postBody(9)))
    await waitFor(() => expect(heading()).toHaveTextContent('9'))
    olderRefresh.resolve(json(postBody(2))) // 늦게 도착한 이전 응답
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(heading()).toHaveTextContent('9')
  })

  it('다른 게시글로 바뀌면 이전 게시글의 응답은 버린다', async () => {
    const slow = deferred()
    installFakeApi({
      'GET /posts/p1': slow.handler,
      'GET /posts/p2': () => json({ ...postBody(), id: 'p2', title: '둘째 글' }),
      'GET /posts/p1/threads': () => json(threadPage([])),
      'GET /posts/p2/threads': () => json(threadPage([])),
    })
    const { rerender } = render(<ServerPostPage postId="p1" />)
    rerender(<ServerPostPage postId="p2" />)
    expect(await screen.findByText('둘째 글')).toBeInTheDocument()
    slow.resolve(json({ ...postBody(), title: '첫째 글' }))
    await new Promise((resolve) => setTimeout(resolve, 20))
    expect(screen.queryByText('첫째 글')).not.toBeInTheDocument()
  })
})
