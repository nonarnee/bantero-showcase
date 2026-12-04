export interface Draft {
  body: string
  replyToCommentId: string | null
}

const keyOf = (userId: string, postId: string) => `bantero:draft:${userId}:${postId}`

/** sessionStorage는 차단·비공개 모드에서 예외를 던질 수 있어 모든 접근을 감싼다. */
export function loadDraft(userId: string, postId: string): Draft | null {
  try {
    const raw = sessionStorage.getItem(keyOf(userId, postId))
    if (!raw) return null
    const parsed: unknown = JSON.parse(raw)
    if (
      typeof parsed === 'object' &&
      parsed !== null &&
      'body' in parsed &&
      typeof parsed.body === 'string' &&
      'replyToCommentId' in parsed &&
      (typeof parsed.replyToCommentId === 'string' || parsed.replyToCommentId === null)
    ) {
      return { body: parsed.body, replyToCommentId: parsed.replyToCommentId }
    }
  } catch {
    // 저장소를 쓸 수 없으면 초안 없이 동작한다.
  }
  return null
}

export function saveDraft(userId: string, postId: string, draft: Draft): void {
  try {
    if (draft.body === '' && draft.replyToCommentId === null) {
      sessionStorage.removeItem(keyOf(userId, postId))
    } else {
      sessionStorage.setItem(keyOf(userId, postId), JSON.stringify(draft))
    }
  } catch {
    // 무시: 초안은 보존 실패해도 입력 자체는 계속 가능해야 한다.
  }
}

export function clearDraft(userId: string, postId: string): void {
  try {
    sessionStorage.removeItem(keyOf(userId, postId))
  } catch {
    // 무시
  }
}

export interface RestoredDraft {
  draft: Draft
  /** 저장된 답글 대상이 현재 댓글 목록에 없어 해제됐는지. */
  replyTargetDropped: boolean
}

/**
 * 저장된 초안을 현재 댓글 목록에 맞춰 복원한다.
 * 댓글 목록은 메모리 상태라 새로고침 후 로컬로 추가한 댓글은 사라진다.
 * 그 댓글을 가리키던 답글 대상만 해제하고 본문은 보존한다.
 */
export function resolveDraft(saved: Draft | null, commentIds: readonly string[]): RestoredDraft {
  if (!saved) return { draft: { body: '', replyToCommentId: null }, replyTargetDropped: false }
  const target = saved.replyToCommentId
  if (target === null || commentIds.includes(target)) return { draft: saved, replyTargetDropped: false }
  return { draft: { body: saved.body, replyToCommentId: null }, replyTargetDropped: true }
}

/**
 * 서버 모드 초안. 인증이 없어 사용자 id 없이 게시글별로만 둔다(인증 도입 때 키 체계를 바꾼다).
 * 서버 모드는 첫 페이지만 불러오므로 답글 대상은 id 와 작성자 이름을 함께 저장한다(목록에 없어도 composer 에 표시하려고).
 * submit 은 마지막 제출에 쓴 Idempotency-Key 와 그때의 내용이다(같은 내용 재전송에 같은 키를 쓰려고, 새로고침 후에도 유지한다).
 */
export interface ServerDraft {
  body: string
  replyTo: { id: string; authorName: string } | null
  submit: { key: string; body: string; replyToCommentId: string | null } | null
}

export const EMPTY_SERVER_DRAFT: ServerDraft = { body: '', replyTo: null, submit: null }

const serverKeyOf = (postId: string) => `bantero:draft:server:${postId}`

function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null
}

function parseServerDraft(parsed: unknown): ServerDraft | null {
  if (!isRecord(parsed) || typeof parsed.body !== 'string') return null
  let replyTo: ServerDraft['replyTo'] = null
  if (parsed.replyTo !== null && parsed.replyTo !== undefined) {
    const r = parsed.replyTo
    if (!isRecord(r) || typeof r.id !== 'string' || typeof r.authorName !== 'string') return null
    replyTo = { id: r.id, authorName: r.authorName }
  }
  let submit: ServerDraft['submit'] = null
  if (parsed.submit !== null && parsed.submit !== undefined) {
    const s = parsed.submit
    if (!isRecord(s) || typeof s.key !== 'string' || typeof s.body !== 'string') return null
    if (s.replyToCommentId !== null && typeof s.replyToCommentId !== 'string') return null
    submit = { key: s.key, body: s.body, replyToCommentId: s.replyToCommentId }
  }
  return { body: parsed.body, replyTo, submit }
}

export function loadServerDraft(postId: string): ServerDraft {
  try {
    const raw = sessionStorage.getItem(serverKeyOf(postId))
    if (raw) return parseServerDraft(JSON.parse(raw)) ?? EMPTY_SERVER_DRAFT
  } catch {
    // 저장소를 쓸 수 없거나 값이 손상됐으면 초안 없이 동작한다.
  }
  return EMPTY_SERVER_DRAFT
}

export function saveServerDraft(postId: string, draft: ServerDraft): void {
  try {
    if (draft.body === '' && draft.replyTo === null && draft.submit === null) {
      sessionStorage.removeItem(serverKeyOf(postId))
    } else {
      sessionStorage.setItem(serverKeyOf(postId), JSON.stringify(draft))
    }
  } catch {
    // 무시: 보존 실패해도 입력은 계속 가능해야 한다.
  }
}
