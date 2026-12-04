import { PostDetailPage } from './features/post-detail/PostDetailPage'
import { ServerPostPage } from './features/post-detail/ServerPostPage'
import { mockPost, mockComments, currentUser } from './data/mockPost'

const params = new URLSearchParams(window.location.search)

// VITE_DATA_SOURCE=server 이면 백엔드(Vite 프록시 /api)에서 읽는다. 기본은 목업이다.
// 서버 화면은 게시글 id 가 필요하다: ?post=<id> 또는 VITE_POST_ID.
const useServer = import.meta.env.VITE_DATA_SOURCE === 'server'
const serverPostId = params.get('post') ?? import.meta.env.VITE_POST_ID

// ?empty 를 붙이면 댓글이 없는 상태를 확인할 수 있다(목업 화면 확인용).
// ?orphan 은 부모를 찾을 수 없는 답글(비정상 데이터)의 표시를 확인하기 위한 목업 변형이다.
const showEmpty = params.has('empty')
const comments = params.has('orphan')
  ? [
      ...mockComments,
      {
        ...mockComments[0],
        id: 'c-orphan',
        rootCommentId: 'c1',
        replyToCommentId: 'missing-parent',
        replyToAuthor: null,
        body: '부모 댓글을 불러오지 못한 답글',
        createdAt: '2026-10-27T05:00:00Z',
      },
    ]
  : mockComments

export function App() {
  if (useServer) {
    return serverPostId ? (
      <ServerPostPage postId={serverPostId} />
    ) : (
      <p role="alert">서버 모드에는 게시글 id 가 필요해요. 주소에 ?post=&lt;id&gt; 를 붙이거나 VITE_POST_ID 를 설정하세요.</p>
    )
  }
  return (
    <PostDetailPage
      post={mockPost}
      initialComments={showEmpty ? [] : comments}
      currentUser={currentUser}
    />
  )
}
