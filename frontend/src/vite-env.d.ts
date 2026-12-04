/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** 'server' 이면 백엔드에서 읽는다. 그 밖의 값·미설정은 목업. */
  readonly VITE_DATA_SOURCE?: string
  /** 서버 모드의 기본 게시글 id(주소의 ?post= 가 우선). */
  readonly VITE_POST_ID?: string
}
