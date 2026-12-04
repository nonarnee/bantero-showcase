import { describe, expect, it } from 'vitest'
import { DELETE_IDLE, deleteFlowReducer, type DeleteAction, type DeleteFlow } from './deleteFlow'

const run = (actions: DeleteAction[], from: DeleteFlow = DELETE_IDLE) => actions.reduce(deleteFlowReducer, from)

describe('deleteFlowReducer', () => {
  it('삭제 버튼(open)은 확인 단계를 연다', () => {
    expect(run([{ type: 'open' }])).toEqual({ step: 'confirm', error: null })
  })

  it('확인 단계에서 취소(Esc 포함)하면 원래 상태로 돌아간다', () => {
    expect(run([{ type: 'open' }, { type: 'cancel' }])).toEqual(DELETE_IDLE)
  })

  it('확인 전(idle)에는 삭제 요청을 시작할 수 없다', () => {
    expect(run([{ type: 'submit' }])).toEqual(DELETE_IDLE)
  })

  it('확인 후 삭제하면 요청 중이 되고, 요청 중 다시 삭제를 눌러도 상태가 그대로다(중복 요청 방지)', () => {
    const deleting = run([{ type: 'open' }, { type: 'submit' }])
    expect(deleting).toEqual({ step: 'deleting' })
    expect(run([{ type: 'submit' }, { type: 'submit' }], deleting)).toBe(deleting)
  })

  it('요청 중에는 취소·Esc·다시 열기가 무시된다(서버에 이미 보냈다)', () => {
    const deleting = run([{ type: 'open' }, { type: 'submit' }])
    expect(run([{ type: 'cancel' }, { type: 'open' }], deleting)).toBe(deleting)
  })

  it('성공하면 idle 이다(화면은 삭제 자리표시자로 바뀐다)', () => {
    expect(run([{ type: 'open' }, { type: 'submit' }, { type: 'succeed' }])).toEqual(DELETE_IDLE)
  })

  it('실패하면 확인 단계로 돌아가 오류를 보이고, 같은 확인 단계에서 다시 시도할 수 있다', () => {
    const failed = run([{ type: 'open' }, { type: 'submit' }, { type: 'fail', message: '삭제하지 못했어요.' }])
    expect(failed).toEqual({ step: 'confirm', error: '삭제하지 못했어요.' })
    expect(run([{ type: 'submit' }], failed)).toEqual({ step: 'deleting' })
    expect(run([{ type: 'cancel' }], failed)).toEqual(DELETE_IDLE) // 실패 뒤에도 취소해 원래 모습으로
  })

  it('다시 시도하면 이전 오류는 사라진다', () => {
    const retry = run([{ type: 'open' }, { type: 'submit' }, { type: 'fail', message: 'x' }, { type: 'submit' }, { type: 'fail', message: 'y' }])
    expect(retry).toEqual({ step: 'confirm', error: 'y' })
  })

  it('요청 중이 아닐 때 오는 늦은 succeed·fail 은 무시한다', () => {
    expect(run([{ type: 'succeed' }, { type: 'fail', message: 'late' }])).toEqual(DELETE_IDLE)
  })
})
