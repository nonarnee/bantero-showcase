import { useEffect, type RefObject } from 'react'

/**
 * 모바일 하단 고정 작성창의 실제 높이(--composer-height)와
 * 소프트 키보드가 가리는 높이(--keyboard-inset)를 CSS 변수로 노출한다.
 * 목록 하단 여백과 작성창 위치는 CSS가 이 값을 사용한다.
 */
export function useComposerLayout(ref: RefObject<HTMLElement | null>) {
  useEffect(() => {
    const el = ref.current
    if (!el) return
    const root = document.documentElement

    const observer = new ResizeObserver(() => {
      root.style.setProperty('--composer-height', `${el.offsetHeight}px`)
    })
    observer.observe(el)

    const vv = window.visualViewport
    const updateInset = () => {
      if (!vv) return
      const inset = Math.max(0, window.innerHeight - vv.height - vv.offsetTop)
      root.style.setProperty('--keyboard-inset', `${inset}px`)
    }
    updateInset()
    vv?.addEventListener('resize', updateInset)
    vv?.addEventListener('scroll', updateInset)

    return () => {
      observer.disconnect()
      vv?.removeEventListener('resize', updateInset)
      vv?.removeEventListener('scroll', updateInset)
      root.style.removeProperty('--composer-height')
      root.style.removeProperty('--keyboard-inset')
    }
  }, [ref])
}
