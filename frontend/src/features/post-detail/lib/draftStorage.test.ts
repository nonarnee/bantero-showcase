import { afterEach, describe, expect, it } from 'vitest'
import { clearDraft, EMPTY_SERVER_DRAFT, loadDraft, loadServerDraft, resolveDraft, saveDraft, saveServerDraft } from './draftStorage'

function stubStorage(): Map<string, string> {
  const map = new Map<string, string>()
  globalThis.sessionStorage = {
    getItem: (k: string) => map.get(k) ?? null,
    setItem: (k: string, v: string) => void map.set(k, v),
    removeItem: (k: string) => void map.delete(k),
  } as unknown as Storage
  return map
}

afterEach(() => {
  // @ts-expect-error 테스트용 스텁 제거
  delete globalThis.sessionStorage
})

describe('draftStorage', () => {
  it('게시글·사용자별로 키가 분리된다', () => {
    const map = stubStorage()
    saveDraft('u1', 'post-a', { body: 'A', replyToCommentId: null })
    saveDraft('u1', 'post-b', { body: 'B', replyToCommentId: 'c1' })
    saveDraft('u2', 'post-a', { body: 'C', replyToCommentId: null })
    expect(map.size).toBe(3)
    expect(loadDraft('u1', 'post-a')?.body).toBe('A')
    expect(loadDraft('u1', 'post-b')).toEqual({ body: 'B', replyToCommentId: 'c1' })
    expect(loadDraft('u2', 'post-a')?.body).toBe('C')
    clearDraft('u1', 'post-a')
    expect(loadDraft('u1', 'post-a')).toBeNull()
    expect(loadDraft('u1', 'post-b')).not.toBeNull()
  })

  it('빈 초안을 저장하면 항목을 지운다', () => {
    const map = stubStorage()
    saveDraft('u1', 'p', { body: 'x', replyToCommentId: null })
    saveDraft('u1', 'p', { body: '', replyToCommentId: null })
    expect(map.size).toBe(0)
  })

  it('손상된 값은 초안 없음으로 처리한다', () => {
    const map = stubStorage()
    map.set('bantero:draft:u1:p', '{broken')
    expect(loadDraft('u1', 'p')).toBeNull()
    map.set('bantero:draft:u1:p', JSON.stringify({ body: 1 }))
    expect(loadDraft('u1', 'p')).toBeNull()
  })

  it('저장소 접근이 예외를 던져도 읽기·쓰기·삭제가 예외를 전파하지 않는다', () => {
    const boom = () => {
      throw new DOMException('denied', 'SecurityError')
    }
    globalThis.sessionStorage = { getItem: boom, setItem: boom, removeItem: boom } as unknown as Storage
    expect(loadDraft('u', 'p')).toBeNull()
    expect(() => saveDraft('u', 'p', { body: 'x', replyToCommentId: null })).not.toThrow()
    expect(() => clearDraft('u', 'p')).not.toThrow()
  })

  it('sessionStorage가 아예 없어도 예외를 전파하지 않는다', () => {
    expect(loadDraft('u', 'p')).toBeNull()
    expect(() => saveDraft('u', 'p', { body: 'x', replyToCommentId: null })).not.toThrow()
  })
})

describe('resolveDraft', () => {
  const ids = ['c1', 'c2']

  it('저장된 초안이 없으면 빈 초안', () => {
    expect(resolveDraft(null, ids)).toEqual({
      draft: { body: '', replyToCommentId: null },
      replyTargetDropped: false,
    })
  })

  it('답글 대상이 존재하면 그대로 복원', () => {
    const saved = { body: '내용', replyToCommentId: 'c2' }
    expect(resolveDraft(saved, ids)).toEqual({ draft: saved, replyTargetDropped: false })
  })

  it('답글 대상이 없으면 본문은 보존하고 대상만 해제한다', () => {
    expect(resolveDraft({ body: '내용', replyToCommentId: 'local-uuid' }, ids)).toEqual({
      draft: { body: '내용', replyToCommentId: null },
      replyTargetDropped: true,
    })
  })

  it('일반 댓글 초안은 안내 없이 복원', () => {
    expect(resolveDraft({ body: '내용', replyToCommentId: null }, ids).replyTargetDropped).toBe(false)
  })
})

describe('서버 모드 초안', () => {
  const full = {
    body: '본문',
    replyTo: { id: 'c1', authorName: '나사' },
    submit: { key: 'k', body: '본문', replyToCommentId: 'c1' },
  }

  it('게시글별로 저장하고 답글 대상(id·이름)과 멱등 키를 새로고침 후에도 복원한다', () => {
    const map = stubStorage()
    saveServerDraft('p1', full)
    saveServerDraft('p2', { ...EMPTY_SERVER_DRAFT, body: '다른 글' })
    expect(map.size).toBe(2)
    expect(loadServerDraft('p1')).toEqual(full)
    expect(loadServerDraft('p2').body).toBe('다른 글')
    expect(map.has('bantero:draft:server:p1')).toBe(true)
  })

  it('본문이 비어도 키가 남아 있으면 지우지 않고, 전부 비면 항목을 지운다', () => {
    const map = stubStorage()
    saveServerDraft('p', { body: '', replyTo: null, submit: { key: 'k', body: 'x', replyToCommentId: null } })
    expect(map.size).toBe(1)
    saveServerDraft('p', EMPTY_SERVER_DRAFT)
    expect(map.size).toBe(0)
  })

  it('저장 항목이 없거나 손상됐거나 모양이 틀리면 빈 초안이다', () => {
    const map = stubStorage()
    expect(loadServerDraft('p')).toEqual(EMPTY_SERVER_DRAFT)
    map.set('bantero:draft:server:p', '{broken')
    expect(loadServerDraft('p')).toEqual(EMPTY_SERVER_DRAFT)
    map.set('bantero:draft:server:p', JSON.stringify({ body: 'x', replyTo: { id: 1 } }))
    expect(loadServerDraft('p')).toEqual(EMPTY_SERVER_DRAFT)
    map.set('bantero:draft:server:p', JSON.stringify({ body: 'x', submit: { key: 'k' } }))
    expect(loadServerDraft('p')).toEqual(EMPTY_SERVER_DRAFT)
  })

  it('replyTo·submit 이 없는 값(이전 형식)도 받는다', () => {
    const map = stubStorage()
    map.set('bantero:draft:server:p', JSON.stringify({ body: '옛 초안' }))
    expect(loadServerDraft('p')).toEqual({ body: '옛 초안', replyTo: null, submit: null })
  })

  it('저장소가 없거나 예외를 던져도 전파하지 않는다', () => {
    expect(loadServerDraft('p')).toEqual(EMPTY_SERVER_DRAFT)
    expect(() => saveServerDraft('p', full)).not.toThrow()
  })
})
