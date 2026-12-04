import '@testing-library/jest-dom/vitest'
import { afterEach } from 'vitest'

// node 환경(순수 함수 시험)에서는 DOM 이 없으므로 jsdom 일 때만 준비한다.
if (typeof window !== 'undefined') {
  const { cleanup } = await import('@testing-library/react')
  afterEach(() => {
    cleanup()
    sessionStorage.clear()
  })

  // jsdom 에 없는 브라우저 API. 화면 코드가 호출만 하고 결과는 쓰지 않는 것들이다.
  window.matchMedia ??= ((query: string) => ({ matches: false, media: query, addEventListener() {}, removeEventListener() {} })) as typeof window.matchMedia
  globalThis.ResizeObserver ??= class {
    observe() {}
    unobserve() {}
    disconnect() {}
  }
  Element.prototype.scrollIntoView ??= () => {}
}
