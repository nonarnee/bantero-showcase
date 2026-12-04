import { QueryClient } from '@tanstack/react-query'

/**
 * 서버 조회의 기본 동작. 라이브러리 기본값에 기대지 않고 현재 화면의 동작을 그대로 명시한다.
 * - retry: false — 실패하면 "다시 시도" 버튼으로 사용자가 다시 읽는다(자동 재시도·백오프는 도입하지 않는다).
 * - refetchOnWindowFocus·refetchOnReconnect: false — 창 포커스나 재연결로 몰래 다시 읽지 않는다.
 * - staleTime: Infinity — 읽은 데이터는 상한 없이 신선하다고 본다. 다시 읽는 것은 등록·삭제 뒤 명시적 무효화·재설정뿐이다.
 * - gcTime: 0 — 화면을 떠나거나 필터를 바꾸면 캐시를 버린다. 돌아오면 항상 처음부터 읽는다(커서·삭제 재적용 규칙이 이 전제 위에 있다).
 * 캐시를 오래 두거나 자동 재조회를 켜는 것은 동작이 바뀌므로 별도 결정이다.
 */
export function createQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: { retry: false, refetchOnWindowFocus: false, refetchOnReconnect: false, staleTime: Infinity, gcTime: 0 },
    },
  })
}
