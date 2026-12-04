// @vitest-environment jsdom
import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { focusManager } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { renderWithQuery as render } from '../../test/queryWrapper'
import { apiError, deferred, installFakeApi, json, type FakeHandler } from '../../test/fakeApi'
import { BOT, ME, comment, postBody, thread, threadPage } from '../../test/serverData'
import { ServerPostPage } from './ServerPostPage'

/**
 * AI 답글 진행 상태 폴링과 새로고침 후 복구(CEO 승인 2026-11-11). 가짜 서버로 요청과 화면만 본다.
 * 폴링 간격·5분·연속 실패는 가짜 타이머로 흘려 보낸다. 새로고침은 unmount 후 다시 render 하는 것으로 흉내 낸다.
 */

const PROGRESS = '나사가 답글을 준비하고 있어요.'
/** 제거된 문구(IMPLEMENTATION §5.5 "SUCCEEDED: 상태 안내 제거", CEO 2026-11-13). 어떤 경로에서도 보이면 안 된다. */
const ARRIVED = 'AI 답글이 도착했어요.'
const NOT_SCHEDULED_TEXT = '지금은 AI 답글을 제공하지 않아요.'
const FAILED = 'AI 답글을 불러오지 못했어요.'
const BUDGET = '오늘의 AI 응답 한도에 도달해 답글을 생성하지 못했어요.'

beforeEach(() => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  focusManager.setFocused(undefined)
})

const postOk = () => json(postBody())
const root = comment({ id: 'r1', by: BOT })
const mine = comment({ id: 'c1', by: ME, rootCommentId: 'r1', replyToCommentId: 'r1', canDelete: true })
const aiReply = comment({ id: 'ai1', by: BOT, rootCommentId: 'r1', replyToCommentId: 'c1' })

const jobBody = (over: Record<string, unknown> = {}) => ({ id: 'j1', triggerCommentId: 'c1', status: 'RUNNING', resultComment: null, failureCode: null, ...over })
const job = (over: Record<string, unknown> = {}): FakeHandler => () => json(jobBody(over))
const jobs = (...items: ReturnType<typeof jobBody>[]) => () => json({ items })
const created = (aiReplyBody: unknown): FakeHandler => () => json({ comment: mine, aiReply: aiReplyBody }, 201)
const queued = { jobId: 'j1', status: 'QUEUED', reason: null }

type Routes = Parameters<typeof installFakeApi>[0]
function setup(extra: Routes = {}) {
  return installFakeApi({
    'GET /posts/p1': postOk,
    'GET /posts/p1/threads': () => json(threadPage([thread(root, [])])),
    'GET /posts/p1/ai-reply-jobs': jobs(),
    ...extra,
  })
}

const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms) })
const jobCalls = (api: ReturnType<typeof installFakeApi>, id = 'j1') => api.callsTo('GET', `/ai-reply-jobs/${id}`)
const statusRegions = () => screen.getAllByRole('status')

/** 원댓글에 답글을 달아 등록한다(트리거). */
async function submitReply(u: ReturnType<typeof userEvent.setup>) {
  await u.click((await screen.findAllByRole('button', { name: '반테로봇에게 답글' }))[0])
  await u.type(screen.getByRole('textbox', { name: '반테로봇에게 보낼 답글' }), '질문이에요')
  await u.click(screen.getByRole('button', { name: '답글 등록' }))
}

const user = () => userEvent.setup({ advanceTimers: vi.advanceTimersByTime })

describe('등록 직후 폴링', () => {
  it('QUEUED 응답이면 진행 안내를 보이고 3초마다 작업을 읽다가, 성공하면 결과 댓글을 목록에 붙이고 멈춘다', async () => {
    const api = setup({
      'POST /posts/p1/comments': created(queued),
      'GET /ai-reply-jobs/j1': [job({ status: 'RUNNING' }), job({ status: 'RUNNING' }), job({ status: 'SUCCEEDED', resultComment: aiReply })],
    })
    render(<ServerPostPage postId="p1" />)
    await submitReply(user())

    expect(await screen.findByText(PROGRESS)).toBeInTheDocument()
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1)) // 마운트 직후 한 번
    await advance(3_000)
    expect(jobCalls(api)).toHaveLength(2)
    await advance(3_000)
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument() // 도착 안내는 없다: 결과 댓글이 목록에 붙는 것이 신호
    expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument()

    await advance(30_000)
    expect(jobCalls(api)).toHaveLength(3) // 최종 상태 뒤에는 더 읽지 않는다
    expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(1) // 끝까지 읽은 목록이라 재조회 없이 병합
  })

  it('aiReply 가 없으면(모드 꺼짐·트리거 아님) 작업을 읽지 않는다', async () => {
    const api = setup({ 'POST /posts/p1/comments': created(null) })
    render(<ServerPostPage postId="p1" />)
    await submitReply(user())
    await screen.findByText('c1 본문')
    await advance(10_000)
    expect(api.callsTo('GET', '/ai-reply-jobs')).toHaveLength(0)
    expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument()
  })

  it('NOT_SCHEDULED(BUDGET_LIMIT)는 작업이 없으므로 폴링 없이 "지금은 AI 답글을 제공하지 않아요." 만 보이고, 접수 뒤 실패(FAILED BUDGET_LIMIT)의 문구와 다르다', async () => {
    const api = setup({ 'POST /posts/p1/comments': created({ jobId: null, status: 'NOT_SCHEDULED', reason: 'BUDGET_LIMIT' }) })
    render(<ServerPostPage postId="p1" />)
    await submitReply(user())
    expect(await screen.findByText(NOT_SCHEDULED_TEXT)).toBeInTheDocument()
    expect(screen.queryByText(BUDGET)).not.toBeInTheDocument()
    await advance(10_000)
    expect(api.callsTo('GET', '/ai-reply-jobs')).toHaveLength(0)
  })

  it('FAILED 는 공개 코드별 문구(GENERATION_FAILED·BUDGET_LIMIT)를 보이고 멈춘다', async () => {
    for (const [code, copy] of [['GENERATION_FAILED', FAILED], ['BUDGET_LIMIT', BUDGET]] as const) {
      const api = setup({ 'POST /posts/p1/comments': created(queued), 'GET /ai-reply-jobs/j1': job({ status: 'FAILED', failureCode: code }) })
      const view = render(<ServerPostPage postId="p1" />)
      await submitReply(user())
      expect(await screen.findByText(copy)).toBeInTheDocument()
      await advance(10_000)
      expect(jobCalls(api)).toHaveLength(1)
      view.unmount()
    }
  })

  it('SKIPPED·CANCELLED 는 실패 안내를 표시하지 않고 진행 안내도 사라진다', async () => {
    for (const status of ['SKIPPED', 'CANCELLED']) {
      setup({ 'POST /posts/p1/comments': created(queued), 'GET /ai-reply-jobs/j1': job({ status }) })
      const view = render(<ServerPostPage postId="p1" />)
      await submitReply(user())
      await screen.findByText('c1 본문')
      await advance(1_000)
      expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument()
      expect(screen.queryByText(FAILED)).not.toBeInTheDocument()
      expect(screen.queryByText(BUDGET)).not.toBeInTheDocument()
      expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
      view.unmount()
    }
  })

  it('결과 댓글이 이미 목록에 있으면(같은 id) 두 번 붙이지 않는다', async () => {
    const api = setup({
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [aiReply])])),
      'POST /posts/p1/comments': created(queued),
      'GET /ai-reply-jobs/j1': job({ status: 'SUCCEEDED', resultComment: aiReply }),
    })
    render(<ServerPostPage postId="p1" />)
    await submitReply(user())
    await screen.findByText('c1 본문')
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1)) // 작업을 읽어 결과 댓글 병합을 시도한 뒤에 중복 여부를 본다
    await advance(1_000)
    expect(screen.getAllByText('ai1 본문')).toHaveLength(1)
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
  })

  it('그 스레드의 답글을 끝까지 읽지 못했다면 병합하지 않고 화면을 비우지 않은 채 목록을 다시 읽는다(커서 구조 유지)', async () => {
    const api = setup({
      'GET /posts/p1/threads': [
        () => json(threadPage([thread(root, [], 'rc1')])),
        () => json(threadPage([thread(root, [mine], 'rc1')])), // 내 답글 등록 뒤 재조회
        () => json(threadPage([thread(root, [mine, aiReply], 'rc1')])), // AI 결과 뒤 백그라운드 재조회
      ],
      'POST /posts/p1/comments': created(queued),
      'GET /ai-reply-jobs/j1': job({ status: 'SUCCEEDED', resultComment: aiReply }),
    })
    render(<ServerPostPage postId="p1" />)
    await submitReply(user())
    await waitFor(() => expect(api.callsTo('GET', '/posts/p1/threads')).toHaveLength(3))
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
    expect(screen.queryByText('댓글을 불러오는 중이에요…')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '답글 더 보기' })).toBeInTheDocument() // 답글 커서가 그대로 남아 있다
  })

  it('StrictMode 에서도 같은 작업을 한 번만 추적해 한 번만 붙인다', async () => {
    setup({ 'POST /posts/p1/comments': created(queued), 'GET /ai-reply-jobs/j1': job({ status: 'SUCCEEDED', resultComment: aiReply }) })
    render(
      <StrictMode>
        <ServerPostPage postId="p1" />
      </StrictMode>,
    )
    await submitReply(user())
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    expect(screen.getAllByText('ai1 본문')).toHaveLength(1)
  })
})

describe('새로고침 후 복구', () => {
  it('진행 중 작업 목록(activeOnly)을 읽어 이어서 폴링하고, 성공하면 결과 댓글을 붙인다', async () => {
    const api = setup({
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [mine])])), // 트리거(내 답글)가 이미 목록에 있다
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': [job({ status: 'RUNNING' }), job({ status: 'SUCCEEDED', resultComment: aiReply })],
    })
    render(<ServerPostPage postId="p1" />)

    expect(await screen.findByText(PROGRESS)).toBeInTheDocument()
    const [list] = api.callsTo('GET', '/posts/p1/ai-reply-jobs')
    expect(list.path).toContain('activeOnly=true')
    await advance(3_000)
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
    expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument()
  })

  it('진행 중인 작업이 없으면(이미 끝났거나 없음) 아무것도 복원하지 않고 작업을 읽지 않는다 — 끝난 FAILED 는 복원되지 않는다', async () => {
    const api = setup()
    render(<ServerPostPage postId="p1" />)
    await screen.findByText('r1 본문')
    await advance(10_000)
    expect(api.callsTo('GET', '/ai-reply-jobs')).toHaveLength(0)
    expect(screen.queryByText(FAILED)).not.toBeInTheDocument()
  })

  it('목록 조회가 실패해도 화면은 정상이고 안내가 생기지 않는다(복구만 건너뜀)', async () => {
    setup({ 'GET /posts/p1/ai-reply-jobs': () => apiError(500, 'INTERNAL') })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText('r1 본문')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('복구된 작업이 등록 응답과 같은 id 여도 한 번만 추적한다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created(queued),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await submitReply(user())
    await screen.findByText('c1 본문')
    await advance(3_000)
    // 한 작업을 두 번 추적하면 3초 사이에 두 번 읽힌다(마운트 1 + 3초 1 = 2)
    expect(jobCalls(api).length).toBeLessThanOrEqual(3)
    expect(new Set(jobCalls(api).map((c) => c.path)).size).toBe(1)
  })
})

describe('중지와 재개', () => {
  it('실제 폴링 활성 누적 5분이 되면 자동 폴링을 멈추고 서버 실패가 아니라는 안내와 상태 확인 버튼을 보인다. 버튼으로 다시 시작한다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': [...Array(200).fill(job({ status: 'RUNNING' })), job({ status: 'SUCCEEDED', resultComment: aiReply })],
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)

    await advance(5 * 60 * 1_000 + 1_000)
    expect(await screen.findByText(/오래 걸리고 있어요/)).toHaveTextContent('서버 작업이 실패했다는 뜻은 아니에요')
    const stopped = jobCalls(api).length
    await advance(60_000)
    expect(jobCalls(api).length).toBe(stopped) // 멈췄다

    await user().click(screen.getByRole('button', { name: '상태 확인' }))
    await waitFor(() => expect(jobCalls(api).length).toBeGreaterThan(stopped)) // 바로 한 번 읽는다
    expect(screen.queryByText(/오래 걸리고 있어요/)).not.toBeInTheDocument()
    expect(screen.getByText(PROGRESS)).toBeInTheDocument()
  })

  it('멈춘 작업은 새 답글(새 작업)을 등록해도 자동으로 다시 시작되지 않는다 — 새 작업만 처음부터 5분을 센다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created({ jobId: 'j2', status: 'QUEUED', reason: null }),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await advance(5 * 60 * 1_000 + 1_000)
    expect(await screen.findByText(/오래 걸리고 있어요/)).toBeInTheDocument()
    const stoppedJ1 = jobCalls(api, 'j1').length

    await submitReply(user())
    await waitFor(() => expect(jobCalls(api, 'j2').length).toBeGreaterThanOrEqual(1))
    await advance(6_000)
    expect(jobCalls(api, 'j2').length).toBeGreaterThanOrEqual(2) // 새 작업은 계속 읽는다
    expect(jobCalls(api, 'j1').length).toBe(stoppedJ1) // 멈춘 작업은 그대로
    expect(screen.getByText(/오래 걸리고 있어요/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '상태 확인' })).toBeInTheDocument()
  })

  it('5분 제한은 작업별이다: 4분 뒤에 시작한 새 작업이 먼저 시작한 작업의 시간을 되돌리지 않아 먼저 시작한 작업만 5분에 멈춘다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created({ jobId: 'j2', status: 'QUEUED', reason: null }),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await advance(4 * 60 * 1_000)
    await submitReply(user())
    await waitFor(() => expect(jobCalls(api, 'j2').length).toBeGreaterThanOrEqual(1))

    await advance(61 * 1_000) // j1 은 5분(4분+61초), j2 는 약 1분
    expect(await screen.findByText(/오래 걸리고 있어요/)).toBeInTheDocument()
    const j1Stopped = jobCalls(api, 'j1').length
    const j2Before = jobCalls(api, 'j2').length
    await advance(9_000)
    expect(jobCalls(api, 'j1').length).toBe(j1Stopped) // j1 만 멈췄다
    expect(jobCalls(api, 'j2').length).toBeGreaterThan(j2Before) // j2 는 계속
  })

  it('한 작업이 멈춰도 다른 작업은 자기 5분까지 계속 읽고, 상태 확인은 멈춘 작업만 되살려 다른 작업의 시간을 되돌리지 않는다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created({ jobId: 'j2', status: 'QUEUED', reason: null }),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await advance(4 * 60 * 1_000)
    await submitReply(user())
    await waitFor(() => expect(jobCalls(api, 'j2').length).toBeGreaterThanOrEqual(1))
    await advance(61 * 1_000) // j1 이 5분에 멈춘다(j2 는 약 1분)
    await screen.findByRole('button', { name: '상태 확인' })
    await advance(60_000) // j1 이 멈춰 있는 동안에도 j2 의 시간은 계속 간다(j2 약 2분)

    await user().click(screen.getByRole('button', { name: '상태 확인' })) // j1 만 다시 시작(시간 0), j2 는 약 2분 그대로
    await advance(3 * 60 * 1_000 + 5_000) // j2 는 자기 5분에 닿아 멈추고, j1 은 약 3분이라 계속 읽는다
    const j2Stopped = jobCalls(api, 'j2').length
    const j1Before = jobCalls(api, 'j1').length
    await advance(9_000)
    expect(jobCalls(api, 'j2').length).toBe(j2Stopped) // j2 는 자기 5분에 멈췄다(상태 확인이 j2 의 시간을 되돌리지 않았다)
    expect(jobCalls(api, 'j1').length).toBeGreaterThan(j1Before) // j1 은 계속
  })

  it('연속 실패는 작업별로 센다: 한 작업의 성공이 다른 작업의 연속 실패를 되돌리지 않고, 멈추는 것도 실패한 작업뿐이다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), jobBody({ id: 'j2', status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': () => apiError(503, 'UNAVAILABLE'),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await waitFor(() => expect(jobCalls(api, 'j1')).toHaveLength(1))
    await advance(3_000)
    await advance(3_000) // j1 실패 3회, 사이에 j2 는 계속 성공
    expect(await screen.findByText(/연속 3회 실패/)).toBeInTheDocument()
    const j1Stopped = jobCalls(api, 'j1').length
    const j2Before = jobCalls(api, 'j2').length
    expect(j1Stopped).toBe(3)
    await advance(9_000)
    expect(jobCalls(api, 'j1').length).toBe(j1Stopped)
    expect(jobCalls(api, 'j2').length).toBeGreaterThan(j2Before)
  })

  it('상태 확인 버튼은 멈춘 작업만 다시 시작하고 그 작업의 시간·횟수만 되돌린다', async () => {
    let j1Fails = true
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [mine])])), // 트리거 댓글이 목록에 있어야 결과 댓글을 병합할 수 있다
      'GET /ai-reply-jobs/j1': () => (j1Fails ? apiError(500, 'X') : json(jobBody({ status: 'SUCCEEDED', resultComment: aiReply }))),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1))
    await advance(6_000)
    expect(await screen.findByText(/연속 3회 실패/)).toBeInTheDocument()
    j1Fails = false
    await user().click(screen.getByRole('button', { name: '상태 확인' }))
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
  })

  it('숨겨진 탭에서는 폴링도 5분 계산도 멈추고, 돌아오면 바로 다시 읽는다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1))

    Object.defineProperty(document, 'visibilityState', { value: 'hidden', configurable: true })
    act(() => {
      document.dispatchEvent(new Event('visibilitychange', { bubbles: true }))
    })
    const before = jobCalls(api).length
    await advance(6 * 60 * 1_000) // 숨겨진 동안 6분이 지나도
    expect(jobCalls(api).length).toBe(before) // 읽지 않고
    expect(screen.queryByText(/오래 걸리고 있어요/)).not.toBeInTheDocument() // 5분으로 세지도 않는다

    Object.defineProperty(document, 'visibilityState', { value: 'visible', configurable: true })
    act(() => {
      document.dispatchEvent(new Event('visibilitychange', { bubbles: true }))
    })
    await waitFor(() => expect(jobCalls(api).length).toBeGreaterThan(before)) // 복귀 즉시 재조회
    expect(screen.getByText(PROGRESS)).toBeInTheDocument()
  })

  it('네트워크·5xx 오류가 연속 3회면 자동 폴링을 멈추고 연속 실패 횟수를 알린다. 자체 재시도는 없다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': () => apiError(503, 'UNAVAILABLE'),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1)) // 실패 1(재시도 없이 한 번)
    await advance(3_000) // 실패 2
    await advance(3_000) // 실패 3
    expect(await screen.findByText(/연속 3회 실패/)).toBeInTheDocument()
    const stopped = jobCalls(api).length
    expect(stopped).toBe(3)
    await advance(30_000)
    expect(jobCalls(api).length).toBe(stopped)
    expect(screen.getByRole('button', { name: '상태 확인' })).toBeInTheDocument()

    // 상태 확인 버튼: 실패 횟수를 다시 세고 바로 한 번 읽는다
    await user().click(screen.getByRole('button', { name: '상태 확인' }))
    await waitFor(() => expect(jobCalls(api).length).toBe(stopped + 1))
    expect(screen.queryByText(/연속 3회 실패/)).not.toBeInTheDocument()
  })

  it('실패 사이에 성공이 끼면 연속으로 세지 않는다(2번 실패 → 성공 → 2번 실패는 멈추지 않는다)', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': [() => apiError(500, 'X'), () => apiError(500, 'X'), job({ status: 'RUNNING' }), () => apiError(500, 'X'), () => apiError(500, 'X'), job({ status: 'RUNNING' })],
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await advance(3_000 * 5)
    expect(jobCalls(api).length).toBeGreaterThanOrEqual(5)
    expect(screen.queryByText(/연속 \d회 실패/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '상태 확인' })).not.toBeInTheDocument()
  })

  it.each([
    [401, 'UNAUTHENTICATED', /권한이 없어요/],
    [403, 'FORBIDDEN', /권한이 없어요/],
    [404, 'JOB_NOT_FOUND', /찾을 수 없어요/],
    [400, 'VALIDATION_ERROR', /확인하지 못했어요/],
  ])('%i %s 는 자동으로 다시 시도하지 않고 상태 안내를 보인다(조용히 끝내지 않는다)', async (status, code, copy) => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': () => apiError(status, code),
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(copy)).toHaveTextContent('자동으로 다시 확인하지 않아요')
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1))
    await advance(30_000)
    expect(jobCalls(api)).toHaveLength(1) // 재시도·폴링 없음
    expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument()
    expect(screen.queryByText(/연속/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '상태 확인' })).not.toBeInTheDocument()
  })

  it.each([[408, 'TIMEOUT'], [429, 'TOO_MANY_REQUESTS'], [500, 'INTERNAL']])('%i 는 연속 3회 정책을 적용한다(그 전에는 멈추지 않는다)', async (status, code) => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': () => apiError(status, code),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await waitFor(() => expect(jobCalls(api)).toHaveLength(1))
    await advance(3_000)
    expect(screen.queryByText(/연속 3회 실패/)).not.toBeInTheDocument()
    await advance(3_000)
    expect(await screen.findByText(/연속 3회 실패/)).toBeInTheDocument()
    expect(jobCalls(api)).toHaveLength(3)
  })
})

describe('이미 처리된 작업의 멱등 재생 응답', () => {
  const replayed = (status: string): FakeHandler => created({ jobId: 'j1', status, reason: null })

  it('복구 목록이 먼저 처리해 실패 안내가 떠 있는 작업의 재생 응답은 안내를 지우지 않고 작업을 다시 읽지 않는다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': replayed('FAILED'),
      'GET /ai-reply-jobs/j1': job({ status: 'FAILED', failureCode: 'GENERATION_FAILED' }),
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(FAILED)).toBeInTheDocument()
    const calls = jobCalls(api).length
    await submitReply(user())
    await screen.findByText('c1 본문')
    await advance(10_000)
    expect(screen.getByText(FAILED)).toBeInTheDocument() // 기존 안내 유지
    expect(jobCalls(api)).toHaveLength(calls) // 추가 조회 없음
  })

  it('중단(권한 없음)으로 처리한 작업의 재생 응답도 그 안내를 지우지 않고 다시 읽지 않는다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': replayed('QUEUED'),
      'GET /ai-reply-jobs/j1': () => apiError(403, 'FORBIDDEN'),
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(/권한이 없어요/)).toBeInTheDocument()
    await submitReply(user())
    await screen.findByText('c1 본문')
    await advance(10_000)
    expect(screen.getByText(/권한이 없어요/)).toBeInTheDocument()
    expect(jobCalls(api)).toHaveLength(1)
  })

  it('예외는 이미 처리된 같은 작업에만 적용된다: 새 jobId 는 이전 안내를 지우고 새 추적을 시작한다(일반 댓글의 안내 초기화는 안내 수명 시험이 고정)', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created({ jobId: 'j2', status: 'QUEUED', reason: null }),
      'GET /ai-reply-jobs/j1': job({ status: 'FAILED', failureCode: 'GENERATION_FAILED' }),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(FAILED)).toBeInTheDocument()
    const u = user()
    await submitReply(u)
    expect(await screen.findByText(PROGRESS)).toBeInTheDocument() // 새 작업 j2 추적 시작
    expect(screen.queryByText(FAILED)).not.toBeInTheDocument() // 이전 종료 안내는 새 등록으로 지워졌다
    await waitFor(() => expect(jobCalls(api, 'j2').length).toBeGreaterThanOrEqual(1))
  })
})

describe('안내 수명과 표시 우선순위(여러 작업)', () => {
  const STOPPED = /권한이 없어요/
  const j2Body = (over: Record<string, unknown> = {}) => jobBody({ id: 'j2', triggerCommentId: 'c2', ...over })

  it('이전 종료 안내(권한 없음)는 AI 와 무관한 일반 댓글을 등록하면 지워지지만, 다른 작업의 폴링은 그대로 이어진다', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created(null),
      'GET /ai-reply-jobs/j1': () => apiError(403, 'FORBIDDEN'),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(STOPPED)).toBeInTheDocument()
    expect(screen.getByText(PROGRESS)).toBeInTheDocument() // 종료 안내가 진행 중인 j2 의 안내를 가리지 않는다
    await submitReply(user())
    await screen.findByText('c1 본문')
    await waitFor(() => expect(screen.queryByText(STOPPED)).not.toBeInTheDocument())
    const before = jobCalls(api, 'j2').length
    await advance(6_000)
    expect(jobCalls(api, 'j2').length).toBeGreaterThan(before) // j2 폴링 상태는 삭제되지 않았다
    expect(screen.getByText(PROGRESS)).toBeInTheDocument()
  })

  it('멈춘 작업의 안내(상태 확인 버튼)는 일반 댓글 등록으로 사라지지 않고, 새 작업의 진행 안내와 함께 보인다', async () => {
    setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created({ jobId: 'j2', status: 'QUEUED', reason: null }),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    await advance(5 * 60 * 1_000 + 1_000)
    await screen.findByRole('button', { name: '상태 확인' })
    await submitReply(user())
    await waitFor(() => expect(screen.getByText(PROGRESS)).toBeInTheDocument()) // 새 작업 j2 진행 안내
    expect(screen.getByText(/오래 걸리고 있어요/)).toBeInTheDocument() // j1 멈춤 안내도 그대로
    expect(screen.getByRole('button', { name: '상태 확인' })).toBeInTheDocument()
  })

  it('다른 작업의 종료 안내(권한 없음)가 있어도 다른 작업의 성공은 결과 댓글을 붙이고 종료 안내는 그대로 남는다', async () => {
    setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': () => apiError(403, 'FORBIDDEN'),
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [mine])])), // 트리거 댓글이 목록에 있어야 결과 댓글을 병합할 수 있다
      'GET /ai-reply-jobs/j2': [job({ id: 'j2', status: 'RUNNING' }), job({ id: 'j2', status: 'SUCCEEDED', resultComment: aiReply })],
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(STOPPED)
    await advance(3_000)
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
    expect(screen.getByText(STOPPED)).toBeInTheDocument()
    expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument()
  })

  it.each([
    ['SUCCEEDED', { resultComment: aiReply }],
    ['FAILED', { failureCode: 'GENERATION_FAILED' }],
    ['SKIPPED', {}],
    ['CANCELLED', {}],
  ])('여러 작업이 동시에 진행 중일 때 한 작업이 %s 로 끝나도 다른 작업의 진행 안내는 사라지지 않는다', async (status, extra) => {
    setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [mine])])), // 트리거 댓글이 목록에 있어야 결과 댓글을 병합할 수 있다
      'GET /ai-reply-jobs/j1': job({ status, ...extra }),
      'GET /ai-reply-jobs/j2': job({ id: 'j2', status: 'RUNNING' }),
    })
    render(<ServerPostPage postId="p1" />)
    await advance(4_000)
    expect(screen.getByText(PROGRESS)).toBeInTheDocument() // j2 는 아직 진행 중
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
    if (status === 'FAILED') expect(screen.getByText(FAILED)).toBeInTheDocument()
    else expect(screen.queryByText(FAILED)).not.toBeInTheDocument()
    if (status === 'SUCCEEDED') expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
  })

  it('실패 안내가 떠 있는 동안 다른 작업이 SKIPPED 로 끝나도(안내 없음) 실패 안내는 지워지지 않는다', async () => {
    setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': job({ status: 'FAILED', failureCode: 'GENERATION_FAILED' }),
      'GET /ai-reply-jobs/j2': [job({ id: 'j2', status: 'RUNNING' }), job({ id: 'j2', status: 'SKIPPED' })],
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(FAILED)).toBeInTheDocument()
    await advance(4_000)
    await waitFor(() => expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument())
    expect(screen.getByText(FAILED)).toBeInTheDocument()
  })

  it('작업 A 의 실패 안내가 떠 있을 때 작업 B 가 SUCCEEDED 로 끝나면 실패 안내는 유지되고 B 의 결과 댓글이 보이며, 이후 새 댓글을 등록하면 오래된 안내가 지워진다', async () => {
    setup({
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [mine])])), // 트리거 댓글이 목록에 있어야 결과 댓글을 병합할 수 있다
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'POST /posts/p1/comments': created(null),
      'GET /ai-reply-jobs/j1': job({ status: 'FAILED', failureCode: 'GENERATION_FAILED' }),
      'GET /ai-reply-jobs/j2': [job({ id: 'j2', status: 'RUNNING' }), job({ id: 'j2', status: 'SUCCEEDED', resultComment: aiReply })],
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText(FAILED)).toBeInTheDocument() // A 실패 안내
    expect(screen.getByText(PROGRESS)).toBeInTheDocument() // B 는 아직 진행 중
    await advance(3_000) // B 성공
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument() // B 의 결과 댓글
    await waitFor(() => expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument())
    expect(screen.getByText(FAILED)).toBeInTheDocument() // A 의 실패 안내는 유지
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()

    await submitReply(user()) // 새 댓글 등록(aiReply 없음) → 오래된 안내 초기화
    await waitFor(() => expect(screen.queryByText(FAILED)).not.toBeInTheDocument())
    expect(screen.getByText('ai1 본문')).toBeInTheDocument() // 이미 붙은 결과 댓글은 그대로
  })

  it('두 작업이 모두 끝나면 진행 안내가 사라지고, SUCCEEDED 에는 별도 안내가 남지 않는다', async () => {
    setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'GET /posts/p1/threads': () => json(threadPage([thread(root, [mine])])), // 트리거 댓글이 목록에 있어야 결과 댓글을 병합할 수 있다
      'GET /ai-reply-jobs/j1': job({ status: 'SUCCEEDED', resultComment: aiReply }),
      'GET /ai-reply-jobs/j2': [job({ id: 'j2', status: 'RUNNING' }), job({ id: 'j2', status: 'SKIPPED' })],
    })
    render(<ServerPostPage postId="p1" />)
    expect(await screen.findByText('ai1 본문')).toBeInTheDocument()
    await advance(3_000)
    await waitFor(() => expect(screen.queryByText(PROGRESS)).not.toBeInTheDocument())
    expect(screen.queryByText(ARRIVED)).not.toBeInTheDocument()
    expect(screen.queryByText(FAILED)).not.toBeInTheDocument()
  })

  it('timeout 으로 멈춘 작업과 연속 실패로 멈춘 작업이 섞여도 안내는 줄별로 보이고, 상태 확인은 둘 다 다시 읽는다(새 작업 생성 아님)', async () => {
    const api = setup({
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' }), j2Body({ status: 'QUEUED' })),
      'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }),
      'GET /ai-reply-jobs/j2': () => apiError(500, 'X'),
    })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS) // 복구 목록을 읽고 추적이 시작된 뒤에 시간을 흘린다
    await advance(9_000) // j2 가 연속 3회 실패로 멈춘다
    expect(await screen.findByText(/연속 3회 실패/)).toBeInTheDocument()
    await advance(5 * 60 * 1_000)
    await screen.findByRole('button', { name: '상태 확인' })
    const posts = api.callsTo('POST', '/ai-reply-jobs').length
    const j1 = jobCalls(api, 'j1').length
    const j2 = jobCalls(api, 'j2').length
    await user().click(screen.getByRole('button', { name: '상태 확인' }))
    await waitFor(() => expect(jobCalls(api, 'j1').length).toBeGreaterThan(j1))
    expect(jobCalls(api, 'j2').length).toBeGreaterThan(j2)
    expect(api.callsTo('POST', '/ai-reply-jobs').length).toBe(posts)
  })
})

describe('결과 댓글을 병합할 수 없을 때', () => {
  it('invalidate 로 백그라운드 재조회하고(로딩 화면 없음) 진행 중이던 답글 더 보기의 로딩 상태를 비운다', async () => {
    const more = deferred()
    let succeeded = false
    const rootBot = comment({ id: 'r1', by: BOT })
    const first = comment({ id: 'x1', by: BOT, rootCommentId: 'r1', replyToCommentId: 'r1' })
    const api = setup({
      'GET /posts/p1/threads': () => json(threadPage([thread(rootBot, [first], 'rc1')])),
      'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })),
      'GET /comments/r1/replies': more.handler,
      'GET /ai-reply-jobs/j1': () => json(jobBody(succeeded ? { status: 'SUCCEEDED', resultComment: aiReply } : { status: 'RUNNING' })),
    })
    render(<ServerPostPage postId="p1" />)
    const u = user()
    await u.click(await screen.findByRole('button', { name: '답글 더 보기' }))
    await waitFor(() => expect(api.callsTo('GET', '/comments/r1/replies')).toHaveLength(1))
    expect(screen.queryByRole('button', { name: '답글 더 보기' })).not.toBeInTheDocument() // 불러오는 중

    succeeded = true
    await advance(3_000)
    await waitFor(() => expect(api.callsTo('GET', '/posts/p1/threads').length).toBeGreaterThanOrEqual(2))
    expect(api.callsTo('GET', '/comments/r1/replies')[0].signal?.aborted).toBe(true)
    expect(screen.queryByText('댓글을 불러오는 중이에요…')).not.toBeInTheDocument()
    expect(screen.getByText('x1 본문')).toBeInTheDocument()
    expect(await screen.findByRole('button', { name: '답글 더 보기' })).toBeInTheDocument() // 로딩 상태가 남지 않고 다시 누를 수 있다
  })
})

describe('화면 구조', () => {
  it('진행 안내는 댓글 등록·삭제 안내와 별개의 알림 영역이라 서로 덮어쓰지 않는다', async () => {
    setup({ 'GET /posts/p1/ai-reply-jobs': jobs(jobBody({ status: 'QUEUED' })), 'GET /ai-reply-jobs/j1': job({ status: 'RUNNING' }) })
    render(<ServerPostPage postId="p1" />)
    await screen.findByText(PROGRESS)
    const regions = statusRegions()
    const aiRegion = regions.find((r) => within(r).queryByText(PROGRESS))
    expect(aiRegion).toBeDefined()
    expect(aiRegion).toHaveAttribute('aria-live', 'polite')
    expect(regions.length).toBeGreaterThanOrEqual(2)
  })

  it('고정 문구 "AI 답글은 아직 오지 않아요."를 더 이상 보이지 않는다', async () => {
    setup()
    render(<ServerPostPage postId="p1" />)
    await screen.findByText('r1 본문')
    expect(screen.queryByText(/AI 답글은 아직 오지 않아요/)).not.toBeInTheDocument()
  })
})
