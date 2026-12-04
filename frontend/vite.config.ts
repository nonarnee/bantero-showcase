import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  plugins: [react()],
  // 개발 서버만: /api 를 로컬 백엔드(루프백)로 넘긴다. 같은 origin 이라 백엔드 CORS 설정을 쓰지 않는다.
  // strictPort: 서버 CORS 허용 origin(localhost:5173)과 어긋나지 않게 포트를 고정한다. 쓰기(POST)는 Origin 검사를 받는다.
  server: { strictPort: true, proxy: { '/api': process.env.BANTERO_API_TARGET ?? 'http://127.0.0.1:8080' } },
  // 기본은 node(순수 함수). 화면 시험은 파일 맨 위에 `// @vitest-environment jsdom` 을 쓴다.
  test: { environment: 'node', include: ['src/**/*.test.{ts,tsx}'], setupFiles: ['src/test/setup.ts'] },
})
