'use strict'

// The AI's browser, as it happens. The person can step in, and what they type goes straight there.

/** What draws the one that's open again, when something in the chat is different. */
let browserShown = null

/** Anything that isn't a letter. */
const KEYS = new Set(['Enter', 'Tab', 'Backspace', 'Delete', 'Escape', 'ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End'])

/** The browser at [place]. With a [chat], it's the one that its AI uses. */
async function browserWindow(place, chat) {
  let id
  try { ({ id } = await here('browser/open', { place, chat })) } catch (e) { return tell(e.message) }
  const app = place.startsWith('preview:'), name = place === 'honeycomb' ? 'your Honeycomb' : state.devices.find(d => d.id === place)?.name || 'a device'
  let n = 0, seen = { tabs: [] }, over = false, size = null, zoom = 1, left = 0, top = 0

  // One after the other, as the order matters. Of moves only the newest does.
  const waiting = []
  let sending = false
  async function does(what, more) {
    if (what === 'move' && waiting.at(-1)?.do === 'move') waiting.pop()
    const last = waiting.at(-1)
    if (what === 'scroll' && last?.do === 'scroll') { last.right += more.right; last.down += more.down } else if (what === 'write' && last?.do === 'write') last.text += more.text
    else waiting.push({ do: what, ...more })
    if (sending) return
    sending = true
    try { while (waiting.length && !over) await here('browser/do', { id, all: waiting.splice(0, 100) }) } catch (e) { waiting.length = 0; say(e.message) } finally { sending = false }
  }

  /** The reply that uses it now, and what it asked them to do here. */
  const reply = () => { const O = state.open; if (!chat || O?.id !== chat) return null; const m = O.messages[O.path.at(-1)]; return m?.state === 'STREAMING' ? m : null }
  const asked = m => { const step = (m?.steps?.length || 0) - 1, call = step < 0 ? -1 : m.steps[step].calls.findIndex(c => c.asking && c.name === HAND_OVER); return call < 0 ? null : { chat, message: m.id, step, call, why: m.steps[step].calls[call].why } }
  const own = () => { const m = reply(); return !m || seen.held || !!asked(m) }

  const tabs = h('.browser-tabs', { role: 'tablist' }), picture = h('img', { alt: 'The page', draggable: false }), note = h('p.quiet', {}), view = h('.browser-page', {}, picture, note)
  const back = press('arrow_back', 'Back', () => does('back'), { size: 20 }), reload = press('refresh', 'Load again', () => does('reload'), { size: 20 })
  const address = h('input', { 'aria-label': 'Address', inputMode: 'url', autocomplete: 'off', autocapitalize: 'none', spellcheck: false })
  const bar = h('form.browser-bar', { onsubmit(e) { e.preventDefault(); does('go', { text: address.value }); address.blur() } }, back, reload, address)
  // Always has one space in it, so that deleting shows too. Nothing typed stays in it.
  const typing = h('input', { value: ' ', 'aria-label': 'Type on the page', autocomplete: 'off', autocapitalize: 'none', spellcheck: false, enterKeyHint: 'go' })
  typing.setAttribute('autocorrect', 'off')
  const type = h('label.browser-type', {}, icon('keyboard', 18), h('span.grow', {}, h('span', {}, 'Tap a field on the page, then type here'), typing))
  const words = h('p', { role: 'status' }), buttons = h('.row', {}), question = h('form.browser-asks', { hidden: true })
  const box = h('dialog.browser', { 'aria-label': app ? 'Your app' : `Browser on ${name}` }, h('.row.flat.browser-top', {}, h('b.grow.one', {}, app ? 'Your app' : `Browser on ${name}`), press('close', 'Close', () => close())), tabs, bar, view, question, type, h('.browser-foot', {}, words, buttons))
  document.body.append(box)
  box.addEventListener('cancel', e => { e.preventDefault(); close() })
  box.showModal()
  box.focus()

  function close() {
    if (over) return
    over = true
    browserShown = null
    here('browser/close', { id }).catch(() => {})
    if (picture.src) URL.revokeObjectURL(picture.src)
    box.close()
    box.remove()
  }
  const button = (label, work, kind = 'button') => h(kind, { type: 'button', async onclick(e) { const b = e.currentTarget; b.disabled = true; try { await work() } catch (x) { say(x.message) } finally { b.disabled = false } } }, label)

  let had = ''
  function draw() {
    if (over) return
    const m = reply(), ask = asked(m), mine = own()
    const now = JSON.stringify([!!m, ask, seen.held, seen.tabs, seen.tab, seen.problem, seen.asks, seen.showing, mine])
    if (now === had) return
    had = now
    tabs.hidden = seen.tabs.length < 2
    tabs.replaceChildren(...seen.tabs.map(t => h('button.chip', { type: 'button', role: 'tab', 'aria-selected': String(t.id === seen.tab), onclick: () => does('tab', { text: t.id }) }, (t.title || 'New tab').slice(0, 30))))
    const url = seen.tabs.find(t => t.id === seen.tab)?.url
    if (document.activeElement !== address) address.value = url && url !== 'about:blank' ? url : ''
    back.disabled = reload.disabled = address.disabled = !mine
    type.hidden = !mine || !seen.showing
    view.classList.toggle('own', mine)
    picture.hidden = !seen.showing || !!seen.problem
    note.hidden = !picture.hidden
    note.replaceChildren(...[seen.problem || (n && !seen.tabs.length ? 'No page is open.' : spinner('Loading'))])
    words.className = ask ? '' : 'quiet'
    words.textContent = ask ? ask.why || 'The AI needs you to do something here.' : !m ? "What you do here goes straight to the browser. The AI doesn't see what you type."
      : seen.held ? "The AI waits while you use the browser. It doesn't see what you type, but it can read the page afterwards, apart from passwords, codes and card details." : 'The AI is using the browser.'
    const hold = on => () => here('browser/hold', { id, on })
    const answer = said => async () => { const { why, ...at } = ask; await send('call/answer', { ...at, answer: said }); close() }
    buttons.replaceChildren(...tidy([m && [ask ? [button("I'm done", answer('yes'), 'button.main'), button('Skip this', answer('no'), 'button.text')] : seen.held ? button('Give it back to the AI', hold(false), 'button.main') : button('Step in', hold(true), 'button.main'),
      button('Stop the AI', () => here('halt'))]]))
    question.hidden = !seen.asks || !mine
    if (!question.hidden) {
      const text = seen.asks.words && h('input', { 'aria-label': 'Your answer', autocomplete: 'off' })
      question.onsubmit = e => { e.preventDefault(); does('reply', { yes: true, ...text && { text: text.value } }) }
      question.replaceChildren(...tidy([h('b', {}, 'The page asks'), h('p.lines-kept', {}, seen.asks.text), text, h('.row', {}, h('button.main', { type: 'submit' }, 'OK'), h('button.text', { type: 'button', onclick: () => does('reply', { yes: false }) }, 'Cancel'))]))
    }
  }
  browserShown = draw

  function show(frame) {
    const bytes = Uint8Array.from(atob(frame.picture), c => c.charCodeAt(0))
    const old = picture.src
    size = frame
    picture.src = URL.createObjectURL(new Blob([bytes], { type: 'image/jpeg' }))
    if (old) setTimeout(() => URL.revokeObjectURL(old), 1000)
  }
  ;(async () => {
    let failed = 0
    while (!over) {
      try {
        const answer = await fetch(`api/browser?${new URLSearchParams({ live, id, n })}`)
        if (over) return
        if (answer.status === 409 || answer.status === 401) { close(); return say('The browser was closed here. Open it again.') }
        if (!answer.ok) throw new Error()
        failed = 0
        if (answer.status === 204) continue
        const { frame, ...now } = await answer.json()
        seen = now
        n = now.n
        if (frame) show(frame)
        draw()
      } catch {
        if (over) return
        if (++failed > 8) { close(); return say("Couldn't reach your server. Check your connection.") }
        await new Promise(done => setTimeout(done, 400 * failed))
      }
    }
  })()

  // What's pressed is worked out from where the page is drawn, which is as big as fits, at the top in the middle.
  function onPage(e) {
    const at = view.getBoundingClientRect(), fits = Math.min(at.width / size.width, at.height / size.height)
    return { x: ((e.clientX - at.left - left) / zoom - (at.width - size.width * fits) / 2) / fits, y: (e.clientY - at.top - top) / zoom / fits, fits }
  }
  const at = e => { const { x, y } = onPage(e); return { x, y } }
  const ready = () => size && seen.showing && own()
  function place_() {
    const box = view.getBoundingClientRect()
    left = Math.min(0, Math.max(box.width * (1 - zoom), left)); top = Math.min(0, Math.max(box.height * (1 - zoom), top))
    picture.style.transform = `translate(${left}px, ${top}px) scale(${zoom})`
  }
  const fingers = new Map()
  let start = null, moved = false, several = false
  view.addEventListener('pointerdown', e => {
    if (e.pointerType === 'mouse') { if (e.button === 0 && ready()) { view.setPointerCapture(e.pointerId); does('press', { ...at(e), down: true }) } return }
    view.setPointerCapture(e.pointerId)
    fingers.set(e.pointerId, e)
    if (fingers.size === 1) { start = e; moved = several = false } else several = true
  })
  view.addEventListener('pointermove', e => {
    if (e.pointerType === 'mouse') { if (ready()) does('move', at(e)); return }
    const was = fingers.get(e.pointerId)
    if (!was) return
    if (fingers.size > 1) {
      // Two fingers look closer, and only here.
      const other = [...fingers.entries()].find(([id]) => id !== e.pointerId)[1], box = view.getBoundingClientRect()
      const far = (a, b) => Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY) || 1
      const closer = Math.min(5, Math.max(1, zoom * far(e, other) / far(was, other)))
      const x = (e.clientX + other.clientX) / 2 - box.left, y = (e.clientY + other.clientY) / 2 - box.top
      left = x - (x - left) * closer / zoom + (e.clientX - was.clientX) / 2; top = y - (y - top) * closer / zoom + (e.clientY - was.clientY) / 2
      zoom = closer
      place_()
    } else if (!several) {
      moved ||= Math.hypot(e.clientX - start.clientX, e.clientY - start.clientY) > 10
      if (moved && ready()) { const { x, y, fits } = onPage(start); does('scroll', { x, y, right: (was.clientX - e.clientX) / (fits * zoom), down: (was.clientY - e.clientY) / (fits * zoom) }) }
    }
    fingers.set(e.pointerId, e)
  })
  const up = e => {
    if (e.pointerType === 'mouse') { if (e.button === 0 && ready() && e.type === 'pointerup') { does('press', { ...at(e), down: false }); typing.focus({ preventScroll: true }) } return }
    if (fingers.delete(e.pointerId) && !fingers.size && e.type === 'pointerup' && !moved && !several && ready()) { does('tap', at(e)); typing.focus({ preventScroll: true }) }
  }
  view.addEventListener('pointerup', up)
  view.addEventListener('pointercancel', up)
  view.addEventListener('wheel', e => { e.preventDefault(); if (ready()) { const lines = e.deltaMode === 1 ? 33 : 1; does('scroll', { ...at(e), right: e.deltaX * lines, down: e.deltaY * lines }) } }, { passive: false })

  const typed = () => {
    const now = typing.value
    typing.value = ' '
    typing.setSelectionRange(1, 1)
    if (!now) does('key', { text: 'Backspace' }); else if (now.length > 1) does('write', { text: now.startsWith(' ') ? now.slice(1) : now })
  }
  typing.addEventListener('input', e => { if (!e.isComposing) typed() })
  typing.addEventListener('compositionend', typed)
  typing.addEventListener('keydown', e => {
    if (e.isComposing || !KEYS.has(e.key) || e.ctrlKey || e.metaKey || e.altKey) return
    e.preventDefault()
    does('key', { text: e.key, shift: e.shiftKey })
  })
  draw()
}
