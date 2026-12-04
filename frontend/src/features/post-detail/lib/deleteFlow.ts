/**
 * 삭제 확인 UI 의 상태 전이(인라인 2단계, CEO 승인 2026-10-30). 화면과 분리한 순수 reducer 라 DOM 없이 시험한다.
 * idle → open → confirm → submit → deleting → (succeed → idle | fail → confirm+오류). 취소·Esc 는 confirm 에서만 idle 로 돌아간다.
 */
export type DeleteFlow =
  | { step: 'idle' }
  | { step: 'confirm'; error: string | null }
  | { step: 'deleting' }

export type DeleteAction =
  | { type: 'open' }
  | { type: 'cancel' }
  | { type: 'submit' }
  | { type: 'succeed' }
  | { type: 'fail'; message: string }

export const DELETE_IDLE: DeleteFlow = { step: 'idle' }

export function deleteFlowReducer(state: DeleteFlow, action: DeleteAction): DeleteFlow {
  switch (action.type) {
    case 'open':
      return state.step === 'idle' ? { step: 'confirm', error: null } : state
    case 'cancel': // 요청 중에는 취소할 수 없다(서버에 이미 보냈다).
      return state.step === 'confirm' ? DELETE_IDLE : state
    case 'submit': // confirm 에서만 요청을 시작한다: 이미 요청 중이거나 확인 전이면 무시해 중복 요청을 막는다.
      return state.step === 'confirm' ? { step: 'deleting' } : state
    case 'succeed':
      return state.step === 'deleting' ? DELETE_IDLE : state
    case 'fail': // 원본 댓글은 그대로 두고 확인 상태로 돌아가 오류를 보이며 다시 시도할 수 있다.
      return state.step === 'deleting' ? { step: 'confirm', error: action.message } : state
  }
}
