// @vitest-environment jsdom
import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { renderWithQuery as render } from '../../test/queryWrapper'
import { installFakeApi, json } from '../../test/fakeApi'
import { ME, comment, postBody, thread, threadPage } from '../../test/serverData'
import { ServerPostPage } from './ServerPostPage'

/**
 * 악성 HTML 문자열이 들어 있는 댓글 본문이 JSX 텍스트로만 렌더링되는지 확인하는 회귀 시험(IMPLEMENTATION-v01 §11, CEO 2026-11-14).
 * 이것은 jsdom 에서 DOM 구조를 확인하는 시험이다: 본문 안에 script·img·iframe 같은 요소가 생기지 않고 문자 그대로 보인다.
 * **실제 브라우저에서 스크립트가 실행되지 않는지 확인하는 시험이 아니다**(실제 브라우저 보안 점검은 후속 과제).
 */

afterEach(() => vi.unstubAllGlobals())

const PAYLOADS = [
  '<script>alert(1)</script>',
  '<img src=x onerror=alert(1)>',
  '<b onmouseover="alert(\'x\')">&lt;&amp; "q"</b><iframe src=javascript:alert(1)></iframe>',
]

/** 본문 문단이 문자 그대로의 텍스트이고, 그 안팎에 HTML 요소가 생기지 않았음을 확인한다. */
async function expectRenderedAsText(payload: string) {
  const paragraph = await screen.findByText(payload, { selector: 'p' })
  expect(paragraph.children).toHaveLength(0) // 자식 요소 없음: 텍스트 노드뿐이다
  const article = paragraph.closest('article')!
  expect(article.querySelector('script, img, iframe, b, [onerror], [onmouseover]')).toBeNull()
  expect(document.body.querySelector('script, img[src="x"], iframe')).toBeNull()
}

describe('악성 HTML 댓글의 화면 표시', () => {
  it('목록으로 받은 원댓글·답글 본문은 JSX 텍스트로만 그려진다', async () => {
    const root = comment({ id: 'r1', body: PAYLOADS[0] })
    const replies = [comment({ id: 'r2', body: PAYLOADS[1], rootCommentId: 'r1', replyToCommentId: 'r1' }), comment({ id: 'r3', body: PAYLOADS[2], rootCommentId: 'r1', replyToCommentId: 'r1' })]
    installFakeApi({
      'GET /posts/p1': () => json(postBody()),
      'GET /posts/p1/threads': () => json(threadPage([thread(root, replies)])),
    })
    render(<ServerPostPage postId="p1" />)
    for (const payload of PAYLOADS) await expectRenderedAsText(payload)
  })

  it.each(PAYLOADS)('등록 직후 목록에 반영되는 본문도 JSX 텍스트로만 그려진다: %s', async (payload) => {
    installFakeApi({
      'GET /posts/p1': () => json(postBody()),
      'GET /posts/p1/threads': () => json(threadPage([thread(comment({ id: 'a' }))])),
      'POST /posts/p1/comments': () => json({ comment: comment({ id: 'n', body: payload, by: ME, canDelete: true }) }, 201),
    })
    render(<ServerPostPage postId="p1" />)
    const u = userEvent.setup()
    await u.type(await screen.findByRole('textbox', { name: '댓글' }), payload, { skipClick: false })
    await u.click(screen.getByRole('button', { name: '댓글 등록' }))
    await expectRenderedAsText(payload)
  })
})
