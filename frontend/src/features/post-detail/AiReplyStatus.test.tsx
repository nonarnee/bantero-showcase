// @vitest-environment jsdom
import { render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AiReplyStatus } from './AiReplyStatus'

/** 안내 줄의 React key 는 문구가 아니라 종류다: 문구가 같은 줄이 둘이어도 모두 그려지고 key 충돌 경고가 없다. */

const base = { inProgress: false, outcome: null, stopped: null, paused: null, failures: 0, checkNow: () => {} }

afterEach(() => vi.restoreAllMocks())

describe('AiReplyStatus 안내 줄', () => {
  it('문구가 같은 두 줄(종료 안내와 중단 이유)도 모두 그리고 key 충돌 경고를 내지 않는다. 한 줄이 사라져도 나머지는 남는다', () => {
    const errors = vi.spyOn(console, 'error').mockImplementation(() => {})
    const same = '같은 문구의 안내'
    const view = render(<AiReplyStatus ai={{ ...base, outcome: same, stopped: same }} />)
    expect(screen.getAllByText(same)).toHaveLength(2)

    view.rerender(<AiReplyStatus ai={{ ...base, outcome: same, stopped: null }} />)
    expect(screen.getAllByText(same)).toHaveLength(1)
    view.rerender(<AiReplyStatus ai={{ ...base, outcome: same, stopped: same }} />)
    expect(screen.getAllByText(same)).toHaveLength(2)
    expect(errors.mock.calls.filter((call) => String(call[0]).includes('same key'))).toHaveLength(0)
  })

  it('네 종류의 안내가 있으면 진행 → 종료 → 멈춤 → 중단 이유 순서로 모두 보인다', () => {
    render(<AiReplyStatus ai={{ ...base, inProgress: true, outcome: '종료 안내', paused: 'timeout', stopped: '중단 이유' }} />)
    const lines = screen.getAllByText(/./, { selector: 'p' }).map((p) => p.textContent ?? '')
    expect(lines).toHaveLength(4)
    expect(lines[0]).toContain('준비하고 있어요')
    expect(lines[1]).toBe('종료 안내')
    expect(lines[2]).toContain('오래 걸리고 있어요')
    expect(lines[3]).toBe('중단 이유')
  })
})
