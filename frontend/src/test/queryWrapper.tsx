import { QueryClientProvider } from '@tanstack/react-query'
import { render } from '@testing-library/react'
import type { ReactElement, ReactNode } from 'react'
import { createQueryClient } from '../features/post-detail/lib/queryClient'

/** 시험마다 새 QueryClient(앱과 같은 기본 동작)를 쓴다. 새로고침을 흉내 내려면 render 를 다시 호출한다. */
export function renderWithQuery(ui: ReactElement) {
  const client = createQueryClient()
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>
  return { client, ...render(ui, { wrapper }) }
}
