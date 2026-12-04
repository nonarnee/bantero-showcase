// 로컬 Chrome을 DevTools Protocol로 구동해 모바일 레이아웃을 확인한다. 추가 의존성 없음(Node 내장 WebSocket/fetch).
// 사용: yarn build && yarn check:browser   (선택: CHROME_PATH, OUT_DIR)
// 이것은 뷰포트 에뮬레이션 기반 레이아웃 검사다. 실기기 소프트 키보드 동작은 검증하지 못한다.
import { spawn } from 'node:child_process'
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const CHROME = process.env.CHROME_PATH ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
const OUT_DIR = process.env.OUT_DIR ?? join(tmpdir(), 'bantero-browser-check')
const PORT = 9333
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

const preview = spawn('yarn', ['vite', 'preview', '--port', '4180', '--strictPort'], { stdio: 'ignore' })
const profile = await mkdtemp(join(tmpdir(), 'bantero-chrome-'))
const chrome = spawn(CHROME, [`--remote-debugging-port=${PORT}`, `--user-data-dir=${profile}`, '--headless=new', '--disable-gpu', '--no-sandbox', 'about:blank'], { stdio: 'ignore' })

async function cleanup() {
  chrome.kill()
  preview.kill()
  await rm(profile, { recursive: true, force: true }).catch(() => {})
}

async function connect() {
  for (let i = 0; i < 50; i++) {
    try {
      const targets = await (await fetch(`http://localhost:${PORT}/json`)).json()
      const page = targets.find((t) => t.type === 'page')
      if (page) return new WebSocket(page.webSocketDebuggerUrl)
    } catch { /* Chrome이 아직 뜨는 중 */ }
    await sleep(200)
  }
  throw new Error('Chrome DevTools에 연결하지 못했다')
}

const ws = await connect()
await new Promise((r) => (ws.onopen = r))
let nextId = 1
const pending = new Map()
ws.onmessage = (e) => {
  const msg = JSON.parse(e.data)
  if (msg.id && pending.has(msg.id)) pending.get(msg.id)(msg)
}
const send = (method, params = {}) =>
  new Promise((resolve, reject) => {
    const id = nextId++
    pending.set(id, (m) => (m.error ? reject(new Error(m.error.message)) : resolve(m.result)))
    ws.send(JSON.stringify({ id, method, params }))
  })
const evaluate = async (expression) => {
  const r = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true })
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description ?? 'evaluate failed')
  return r.result.value
}
async function open(width, query = '') {
  await send('Emulation.setDeviceMetricsOverride', { width, height: 800, deviceScaleFactor: 2, mobile: width < 768 })
  await send('Page.navigate', { url: `http://localhost:4180/${query}` })
  await sleep(800)
}
async function shot(name, clip) {
  const { data } = await send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: true, ...(clip && { clip: { ...clip, scale: 1 } }) })
  await writeFile(join(OUT_DIR, `${name}.png`), Buffer.from(data, 'base64'))
}

const results = []
const check = (name, ok, detail = '') => {
  results.push(ok)
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  (${detail})` : ''}`)
}
const type = (text) => `(() => {
  const ta = document.querySelector('textarea')
  Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set.call(ta, ${JSON.stringify(text)})
  ta.dispatchEvent(new Event('input', { bubbles: true }))
})()`
const click = (label) => `[...document.querySelectorAll('button')].find((b) => b.textContent.trim().startsWith(${JSON.stringify(label)})).click()`
// 화면에 그려진 대화 구조: 각 article의 id와 직접 부모 article의 id(중첩된 li/ol 구조 기준)
const STRUCTURE = `(() => {
  const parentOf = (a) => a.closest('li')?.parentElement?.closest('li')?.querySelector(':scope > article')?.id ?? null
  return [...document.querySelectorAll('article')].map((a) => [a.id.replace('comment-', ''), parentOf(a)?.replace('comment-', '') ?? null])
})()`
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)

try {
  await send('Page.enable')
  await mkdir(OUT_DIR, { recursive: true })
  await sleep(1500) // preview 서버 기동 대기

  for (const width of [1440, 390, 360]) {
    await open(width)
    const o = await evaluate('({ s: document.documentElement.scrollWidth, c: document.documentElement.clientWidth })')
    check(`${width}px 가로 넘침 없음`, o.s === o.c, `scroll ${o.s} / client ${o.c}`)
    await shot(`detail-${width}`)
  }

  // --- 구조·필터·정렬 (390px) ---
  await open(390)
  const pairs = await evaluate(STRUCTURE)
  const parent = Object.fromEntries(pairs)
  check(
    '화면 중첩이 replyToCommentId(부모) 관계와 일치',
    parent.c2 === 'c1' && parent.c3 === 'c2' && parent.c4 === 'c3' && parent.c5 === 'c1' && parent.c7 === 'c6' && parent.c8 === 'c7' &&
      parent.c14 === 'c13' && parent.c21 === 'c14' && parent.c19 === 'c18' && parent.c20 === 'c19' && parent.c16 === 'c15' && parent.c1 === null,
    JSON.stringify(parent),
  )
  check('같은 부모(c1)의 답글 순서: 오래된 순(c2 → c5), 화면 순서는 부모 우선', same(pairs.map(([id]) => id).slice(0, 5), ['c1', 'c2', 'c3', 'c4', 'c5']))
  const del = await evaluate(`(() => {
    const a = (id) => document.getElementById('comment-' + id)
    return { text: a('c15').textContent, hasBtn15: !!a('c15').querySelector('button'), hasBtn19: !!a('c19').querySelector('button'), kidText: a('c16').textContent.includes('이어서 답해봤어요') }
  })()`)
  check('삭제된 원댓글·중간 부모는 자리표시자(답글 버튼 없음), 자식 답글은 유지', del.text.includes('삭제된 댓글입니다') && !del.hasBtn15 && !del.hasBtn19 && del.kidText)

  const chipText = await evaluate(`[...document.querySelectorAll('button[aria-pressed]')].slice(0, 3).map((b) => b.textContent.trim())`)
  check('필터 숫자는 원댓글 수(전체 5·사람 3·AI 2)', same(chipText, ['전체 5', '사람 3', 'AI 2']), chipText.join(' / '))
  check('필터 안내(원댓글 작성자 기준) 표시', await evaluate(`document.body.textContent.includes('원댓글 작성자 기준이에요')`))

  await evaluate(click('사람'))
  await sleep(80)
  const human = (await evaluate(STRUCTURE)).map(([id]) => id)
  check('사람 필터: 사람 원댓글 대화 전체(AI 답글 포함)만, 일부가 잘리지 않음', same(human, ['c6', 'c7', 'c8', 'c9', 'c10', 'c11', 'c12', 'c13', 'c14', 'c21', 'c15', 'c16', 'c17']), human.join(','))
  await evaluate(click('AI'))
  await sleep(80)
  const aiPairs = await evaluate(STRUCTURE)
  check('AI 필터: AI 원댓글 대화 전체(사람 답글 포함), 중첩 구조 유지', same(aiPairs.map(([id]) => id), ['c1', 'c2', 'c3', 'c4', 'c5', 'c18', 'c19', 'c20']) && Object.fromEntries(aiPairs).c4 === 'c3')

  await evaluate(click('전체'))
  await evaluate(click('인기순'))
  await sleep(80)
  const popPairs = await evaluate(STRUCTURE)
  const roots = popPairs.filter(([, p]) => p === null).map(([id]) => id)
  check('인기순: 원댓글만 정렬(공감 8·8·3·2·0, 동률은 오래된 순)', same(roots, ['c1', 'c6', 'c18', 'c9', 'c15']), roots.join(','))
  check('인기순에서도 하위 답글 순서는 오래된 순(공감 9인 c5가 c2 뒤)', popPairs.findIndex(([id]) => id === 'c2') < popPairs.findIndex(([id]) => id === 'c5'))
  await evaluate(click('등록순'))

  // --- 부모를 찾지 못한 답글(?orphan): 임시 예외 표시 ---
  await open(390, '?orphan')
  const orphan = await evaluate(`(() => {
    const a = document.getElementById('comment-c-orphan')
    const li = a.closest('li'), parentLi = li.parentElement.closest('li')
    return { parent: parentLi.querySelector(':scope > article').id, notice: a.textContent.includes('답글 대상 댓글을 불러오지 못했습니다'),
      normalHasNotice: document.getElementById('comment-c2').textContent.includes('불러오지 못했습니다') }
  })()`)
  check('부모를 찾지 못한 답글: 원댓글 아래에 두고 안내 표시(정상 답글에는 없음)', orphan.parent === 'comment-c1' && orphan.notice && !orphan.normalHasNotice, JSON.stringify(orphan))
  await shot('orphan-390')

  // --- 깊은 답글·긴 텍스트 ---
  for (const width of [390, 360]) {
    await open(width)
    const m = await evaluate(`(() => {
      const a = (id) => document.getElementById('comment-' + id)
      const left = (id) => Math.round(a(id).getBoundingClientRect().left)
      const bodyW = (id) => Math.round(a(id).querySelector('p:last-of-type, p[class*=body]')?.getBoundingClientRect().width ?? 0)
      const bodyEl = (id) => a(id).querySelector('p[class*=body]')
      return {
        left: { c9: left('c9'), c10: left('c10'), c11: left('c11'), c12: left('c12'), c13: left('c13'), c14: left('c14'), c21: left('c21') },
        bodyW: { c12: Math.round(bodyEl('c12').getBoundingClientRect().width), c21: Math.round(bodyEl('c21').getBoundingClientRect().width) },
        label13: a('c13').textContent.includes('4단계 답글'), label21: a('c21').textContent.includes('6단계 답글'), label12: a('c12').textContent.includes('단계 답글'),
        overflow: [...document.querySelectorAll('article')].filter((x) => x.scrollWidth > x.clientWidth + 1 || x.getBoundingClientRect().right > innerWidth + 0.5).map((x) => x.id),
        sw: document.documentElement.scrollWidth, cw: document.documentElement.clientWidth,
      }
    })()`)
    const L = m.left
    check(`${width}px 들여쓰기는 단계마다 커지다 4단계에서 멈춤`, L.c9 < L.c10 && L.c10 < L.c11 && L.c11 < L.c12 && L.c12 < L.c13 && L.c13 === L.c14 && L.c14 === L.c21, JSON.stringify(L))
    check(`${width}px 상한 이후 깊이 라벨 표시(4·6단계), 상한 이전에는 없음`, m.label13 && m.label21 && !m.label12)
    check(`${width}px 깊은 답글 본문 폭이 충분함(6단계 ≥ 180px)`, m.bodyW.c21 >= 180, `c12 ${m.bodyW.c12}px / c21 ${m.bodyW.c21}px`)
    check(`${width}px 깊은 답글·긴 URL이 가로로 넘치지 않음`, m.overflow.length === 0 && m.sw === m.cw, `overflow: ${m.overflow.join(',') || '없음'}`)
    const r = await evaluate(`(() => { const r = document.getElementById('comment-c9').closest('li').getBoundingClientRect(); return { x: 0, y: r.top + scrollY, width: innerWidth, height: r.height } })()`)
    await shot(`deep-thread-${width}`, r)
  }

  // --- 재답글 제출: 올바른 부모 아래, 가려지지 않음 ---
  for (const width of [390, 360]) {
    await open(width)
    await evaluate(`document.getElementById('comment-c21').querySelector('button').click()`)
    await sleep(100)
    await evaluate(type('깊은 곳에 단 재답글입니다'))
    await sleep(100)
    await evaluate(click('답글 등록'))
    await sleep(1500) // 부드러운 스크롤 종료 대기
    const s = await evaluate(`(() => {
      const art = [...document.querySelectorAll('article')].find((a) => a.textContent.includes('깊은 곳에 단 재답글입니다'))
      const parentId = art.closest('li').parentElement.closest('li').querySelector(':scope > article').id
      const r = art.getBoundingClientRect(), f = document.querySelector('form').getBoundingClientRect()
      return { parentId, top: Math.round(r.top), bottom: Math.round(r.bottom), formTop: Math.round(f.top), focused: document.activeElement === art,
        mention: art.textContent.includes('@출퇴근길에게임기를꺼내는사람입니다'), filterAll: [...document.querySelectorAll('button[aria-pressed=true]')].some((b) => b.textContent.startsWith('전체')),
        sw: document.documentElement.scrollWidth, cw: document.documentElement.clientWidth }
    })()`)
    check(`${width}px 재답글이 실제 부모(c21) 아래에 표시`, s.parentId === 'comment-c21' && s.mention, `parent ${s.parentId}`)
    check(`${width}px 제출 후 새 답글이 보이고 하단 고정 작성창에 가려지지 않음·포커스`, s.top >= 0 && s.bottom <= s.formTop + 0.5 && s.focused, `top ${s.top}, bottom ${s.bottom}, form top ${s.formTop}`)
    check(`${width}px 제출 후 필터 전체·가로 넘침 없음`, s.filterAll && s.sw === s.cw)
    await shot(`after-deep-reply-${width}`)
  }

  for (const width of [390, 360]) {
    // 긴 입력: 입력창 확장 + 마지막 댓글 가림 여부
    await open(width)
    await evaluate(type(`https://${'a'.repeat(200)}\n${'줄'.repeat(40)}\n둘\n셋\n넷\n다섯\n여섯\n일곱`))
    await sleep(150)
    const m = await evaluate(`(() => {
      const form = document.querySelector('form').getBoundingClientRect()
      const ta = document.querySelector('textarea')
      const last = [...document.querySelectorAll('article')].at(-1)
      window.scrollTo(0, document.documentElement.scrollHeight)
      const lastRect = last.getBoundingClientRect()
      return { formTop: form.top, taH: ta.offsetHeight, vh: innerHeight, lastBottom: lastRect.bottom,
        sw: document.documentElement.scrollWidth, cw: document.documentElement.clientWidth }
    })()`)
    check(`${width}px 입력창이 늘어나도 화면 안에 있음(40dvh 상한)`, m.taH <= m.vh * 0.4 + 1 && m.formTop >= 0, `textarea ${m.taH}px, form top ${Math.round(m.formTop)}`)
    check(`${width}px 맨 아래 스크롤 시 마지막 댓글이 작성창에 가리지 않음`, m.lastBottom <= m.formTop + 0.5, `last bottom ${Math.round(m.lastBottom)} / form top ${Math.round(m.formTop)}`)
    check(`${width}px 긴 입력 후 가로 넘침 없음`, m.sw === m.cw)
    await shot(`composer-long-${width}`)

    // 답글 대상 표시
    await open(width)
    await evaluate(`document.querySelector('[aria-label="나사에게 답글"]').click()`)
    await sleep(100)
    const t = await evaluate(`({ chip: document.querySelector('form').textContent.includes('@나사'), focus: document.activeElement === document.querySelector('textarea') })`)
    check(`${width}px 답글 대상 칩 표시 + 입력 포커스`, t.chip && t.focus)
    await shot(`reply-target-${width}`)

    // 긴 닉네임이 줄바꿈으로 전체 표시되는지(잘림 없음)
    const n = await evaluate(`(() => {
      const name = document.getElementById('comment-c9').querySelector('span:nth-of-type(2)')
      return { text: name.textContent, clipped: name.scrollWidth > name.clientWidth, w: name.getBoundingClientRect().right <= innerWidth }
    })()`)
    check(`${width}px 긴 닉네임 전체 표시`, n.text.length > 12 && !n.clipped && n.w, n.text)

    // 빈 상태
    await open(width, '?empty')
    const e = await evaluate(`document.body.textContent.includes('아직 댓글이 없어요')`)
    check(`${width}px 빈 상태 문구`, e)
    await shot(`empty-${width}`)
  }

  // 로컬로 추가한 댓글에 답글을 쓰다 새로고침 → 본문 보존, 답글 대상 해제 + 안내
  await open(390)
  await evaluate(type('첫 로컬 댓글'))
  await evaluate(click('댓글 등록'))
  await sleep(700)
  await evaluate(`(() => { const a = [...document.querySelectorAll('article')].at(-1); a.querySelector('button').click() })()`)
  await sleep(100)
  await evaluate(type('답글 쓰는 중'))
  await sleep(150)
  await send('Page.reload')
  await sleep(800)
  const r = await evaluate(`({ body: document.querySelector('textarea').value, chip: document.querySelector('form').textContent.includes('답글 대상'),
    notice: document.body.textContent.includes('답글 대상 댓글이 사라져') })`)
  check('새로고침 후 본문 보존·답글 대상 해제·안내 표시', r.body === '답글 쓰는 중' && !r.chip && r.notice, JSON.stringify(r))
  await shot('restored-draft-390')
} catch (err) {
  console.error('ERROR', err.message)
  results.push(false)
} finally {
  await cleanup()
  console.log(`스크린샷: ${OUT_DIR}`)
  const failed = results.filter((r) => !r).length
  console.log(failed === 0 ? `전체 통과 (${results.length})` : `실패 ${failed}건`)
  process.exit(failed === 0 ? 0 : 1)
}
