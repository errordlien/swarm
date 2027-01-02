'use strict'

// What every page is put together from: the same parts as in the apps.

const $ = id => document.getElementById(id)
const dialog = $('dialog')

/** Makes an element. Text is always put in as text. */
function h(tag, props, ...children) {
  const [name, ...classes] = tag.split('.')
  const e = document.createElement(name || 'div')
  if (classes.length) e.className = classes.join(' ')
  for (const [key, value] of Object.entries(props || {})) {
    if (value == null || value === false) continue
    if (key.startsWith('on')) e.addEventListener(key.slice(2), value)
    else if (key === 'html') e.innerHTML = value // Only ever from html() on the server, which escapes everything.
    else if (key === 'class') e.classList.add(...value.split(' ').filter(Boolean))
    else if (key in e && key !== 'list') e[key] = value
    else e.setAttribute(key, value)
  }
  e.append(...tidy(children))
  return e
}
const tidy = children => [children].flat(9).filter(c => c != null && c !== false && c !== '')

const SVG = 'http://www.w3.org/2000/svg'
function svg(name, props, ...children) {
  const e = document.createElementNS(SVG, name)
  Object.entries(props).forEach(([key, value]) => e.setAttribute(key, value))
  e.append(...children)
  return e
}
/** With a [label], it's read out. Without, it's decoration. */
const icon = (name, size = 20, label) => svg('svg', { viewBox: '0 0 24 24', width: size, height: size, class: 'icon', ...label ? { role: 'img', 'aria-label': label } : { 'aria-hidden': 'true' } }, svg('path', { d: ICONS[name] || '' }))

/** Swarm's icon: one cell and the three it's joined to. While it's [busy] they light up in turn. */
function mark(size, busy) {
  const cell = (x, y, r) => `M${[0, 1, 2, 3, 4, 5].map(i => { const turn = Math.PI / 3 * i - Math.PI / 2; return `${(x + r * Math.cos(turn)).toFixed(2)} ${(y + r * Math.sin(turn)).toFixed(2)}` }).join('L')}Z`
  return svg('svg', { viewBox: '-32 -38 64 64', width: size, height: size, class: busy ? 'mark busy' : 'mark', 'aria-hidden': 'true' },
    ...['#ffd15c', '#ffa81e', '#f26b1d'].map((fill, i) => {
      const turn = Math.PI * 2 / 3 * i - Math.PI / 2, x = Math.cos(turn), y = Math.sin(turn)
      return svg('g', {}, svg('path', { d: `M0 0L${19 * x} ${19 * y}`, class: 'line' }), svg('path', { d: cell(26.4 * x, 26.4 * y, 9), fill }))
    }), svg('path', { d: cell(0, 0, 13.5), class: 'middle' }))
}

/**
 * [text] on one line, cut in the middle if it has to be. A local model's name ends
 * in what tells it from its neighbours, like its size, so the end stays.
 */
const shortened = (text, tail = 6) => text.length <= tail * 3 ? h('span', {}, text)
  : h('span.middle', { title: text }, h('span', {}, text.slice(0, -tail)), h('span', {}, text.slice(-tail)))

/** A button that's only a picture. */
const press = (name, label, onclick, props = {}) => h('button.press', { type: 'button', title: label, 'aria-label': label, onclick, ...props }, icon(name, props.size || 18))

// Asking the server

let out = false
/** Which tab this is, to the server. */
let live = ''
const newLive = () => { live = [...crypto.getRandomValues(new Uint8Array(18))].map(b => b.toString(16).padStart(2, '0')).join('') }
newLive()

async function answered(answer) {
  const json = await answer.json().catch(() => ({}))
  if (answer.status === 401) signedOut()
  if (!answer.ok) throw Object.assign(new Error(json.problem || 'Something went wrong. Try again.'), json)
  return json
}
const unreached = () => { throw new Error("Couldn't reach your server. Check your connection.") }
const send = async (what, body = {}) => answered(await fetch(`api/${what}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }).catch(unreached))
/** For what depends on, or changes, what this tab has open. */
const here = (what, body = {}) => send(what, { ...body, live })
const sendFile = async (what, body, asked = {}) => answered(await fetch(`api/${what}?${new URLSearchParams(asked)}`, { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body }).catch(unreached))

/** For buttons outside dialogs, where a problem has nowhere else to go. */
const act = (what, body, how = send) => async event => {
  const button = event?.currentTarget
  if (button) button.disabled = true
  try { await how(what, body) } catch (e) { tell(e.message) } finally { if (button) button.disabled = false }
}
const quietly = (what, body, how = send) => how(what, body).catch(e => say(e.message))

/** What [patch] on the server says is different. What's the same stays the very same object, which is how the page knows what to draw again. */
function patched(old, by) {
  if ('v' in by) return by.v
  if ('s' in by) return old + by.s
  if ('a' in by) {
    const list = old.slice(0, by.n)
    Object.entries(by.a).forEach(([at, one]) => { list[at] = patched(old[at], one) })
    return list
  }
  const now = { ...old }
  Object.entries(by.o || {}).forEach(([name, one]) => { now[name] = patched(now[name], one) })
  by.x?.forEach(name => { delete now[name] })
  return now
}

// Dialogs

/** [work] gets the form's values. It returns true to keep the dialog open. */
function ask({ title, body = [], yes = 'Save', danger, work, wide, no = 'Cancel' }) {
  const problem = h('p.bad', { role: 'alert' })
  const go = yes && h(danger ? 'button.danger.solid' : 'button.main', { type: 'submit' }, yes)
  const form = h('form', {
    async onsubmit(event) {
      event.preventDefault()
      if (!go) return
      go.disabled = true
      go.textContent = 'Working…'
      problem.textContent = ''
      try {
        if (!await work(new FormData(form), form) && form.isConnected) dialog.close()
      } catch (e) {
        problem.textContent = e.message
        form.failed?.(e)
      } finally {
        go.disabled = false
        go.textContent = yes
      }
    },
  }, h('.row.top', {}, h('h2.grow', {}, title), press('close', 'Close', () => dialog.close())), body, problem, h('.end', {}, h('button.text', { type: 'button', onclick: () => dialog.close() }, no), go))
  open(form, wide)
  return form
}
function open(what, wide) {
  dialog.className = wide ? 'wide' : ''
  dialog.replaceChildren(what)
  if (!dialog.open) dialog.showModal()
}

const confirm = (title, text, yes, what, body) => () => ask({ title, body: h('p', {}, text), yes, danger: true, work: async () => { await send(what, body) } })
const tell = text => open(h('form', { method: 'dialog' }, h('p', {}, text), h('.end', {}, h('button.main', {}, 'OK'))))
/** In passing, at the bottom, for what doesn't need an answer. */
let saying = null
function say(text) {
  clearTimeout(saying)
  const box = $('said')
  // Shown again each time, which puts it above any dialog that came since.
  box.hidePopover()
  box.showPopover()
  box.replaceChildren(h('p', {}, text))
  saying = setTimeout(() => box.hidePopover(), 6000)
}
const field = (label, name, props = {}, hint) => h('label', {}, label, h(props.rows ? 'textarea' : 'input', { name, autocomplete: 'off', ...props }), hint && h('span.quiet', {}, hint))
const count = (n, what) => `${n} ${what}${n === 1 ? '' : 's'}`
const toggle = (label, checked, onchange, about) => h('label.switch', {}, h('span.grow', {}, label, about && h('span.quiet', {}, about)), h('input', { type: 'checkbox', role: 'switch', checked, onchange: e => onchange(e.target.checked).catch(problem => { e.target.checked = !e.target.checked; tell(problem.message) }) }))

// Menus

/** [items] are [icon, name, what to do, more about it], and may have false ones among them. */
const menuBox = $('menu')
function menu(button, items, props = {}) {
  const box = menuBox, top = button.closest('dialog') || document.body
  // Nothing outside an open dialog can be pressed.
  if (box.parentNode !== top) top.append(box)
  box.replaceChildren(...items.filter(Boolean).map(([picture, name, work, about, off]) => h('button', { type: 'button', role: 'menuitem', disabled: off, onclick: () => { box.hidePopover(); work() } },
    picture && (typeof picture === 'string' ? icon(picture) : picture), h('span.grow', {}, name, about && h('span.quiet', {}, about)))))
  box.showPopover()
  const at = button.getBoundingClientRect(), { offsetWidth: w, offsetHeight: t } = box
  box.style.left = `${Math.max(8, Math.min(props.right ? at.right - w : at.left, innerWidth - w - 8))}px`
  box.style.top = `${Math.max(8, props.above || at.bottom + t + 8 > innerHeight ? at.top - t - 6 : at.bottom + 6)}px`
  box.querySelector('button:not(:disabled)')?.focus({ preventScroll: true })
}
menuBox.addEventListener('keydown', e => {
  const step = { ArrowDown: 1, ArrowUp: -1 }[e.key]
  if (!step) return
  e.preventDefault()
  const all = [...menuBox.querySelectorAll('button:not(:disabled)')]
  all[(all.indexOf(document.activeElement) + step + all.length) % all.length]?.focus()
})

// Pictures of things

/** By the name saved in a project. Names can be added, but not changed. */
const SYMBOLS = {
  work: 'work', home: 'home', code: 'code', server: 'storage', idea: 'lightbulb', people: 'groups', study: 'school', science: 'science',
  money: 'account_balance', shopping: 'shopping_cart', travel: 'flight', car: 'directions_car', health: 'favorite', food: 'restaurant', garden: 'yard', pets: 'pets',
  tools: 'build', photos: 'camera_alt', music: 'music_note', games: 'sports_esports', chat: 'forum', news: 'newspaper', calendar: 'calendar_month', watch: 'visibility',
}
const COLOURS = ['', 'red', 'pink', 'purple', 'blue', 'teal', 'green', 'grey']
const isEmoji = text => !!text && !/^[a-z]+$/.test(text)
function projectIcon(p, size = 28) {
  const e = h('span.project-icon', { class: `colour-${p.color || 'amber'}`, 'aria-hidden': 'true' }, isEmoji(p.icon) ? p.icon : icon(SYMBOLS[p.icon] || 'topic', size * 0.64))
  e.style.width = e.style.height = `${size}px`
  e.style.borderRadius = `${size / 3.5}px`
  e.style.fontSize = `${size * 0.56}px`
  return e
}

const STATES = { QUEUED: ['schedule', 'Waiting its turn'], WORKING: ['', 'Working'], NEEDS_YOU: ['pan_tool', 'Needs you'], DONE: ['check', 'Done'], FAILED: ['error_outline', "Didn't work"], STOPPED: ['close', 'Stopped'] }
const spinner = (label = 'Working') => h('span.spinner', { role: 'img', 'aria-label': label })
const threadMark = state => h('span.thread-mark', { class: state === 'NEEDS_YOU' || state === 'FAILED' ? 'bad' : 'dim' }, state === 'WORKING' ? spinner() : icon(STATES[state][0], 18, STATES[state][1]))
const badge = n => h('span.badge', {}, n > 99 ? '99+' : `${n}`)

/** A row that leads somewhere. */
const openRow = (picture, title, about, onclick, end) => h('button.open', { type: 'button', onclick }, picture, h('span.grow', {}, h('b', {}, title), about && h('span.quiet.short', {}, about)), end, icon('chevron_right', 20))
const tile = (name, size = 38) => { const e = h('span.tile', {}, icon(name, size * 0.52)); e.style.width = e.style.height = `${size}px`; return e }

/** A time, roughly, as people say it. */
function ago(at) {
  const minutes = Math.floor((Date.now() - at) / 60000)
  return minutes < 1 ? 'Just now' : minutes < 60 ? `${minutes} min ago` : minutes < 1440 ? `${Math.floor(minutes / 60)} h ago` : minutes < 2880 ? 'Yesterday' : minutes < 10080 ? `${Math.floor(minutes / 1440)} days ago`
    : new Date(at).toLocaleDateString('en-AU', minutes < 432000 ? { day: 'numeric', month: 'short' } : { month: 'short', year: 'numeric' })
}
const fileSize = bytes => bytes < 1e6 ? `${Math.max(1, Math.floor(bytes / 1000))} KB` : `${(bytes / 1e6).toFixed(1)} MB`

/** Whether it's on the clipboard now. Without https the browser doesn't let a page do this. */
const copyText = text => navigator.clipboard ? navigator.clipboard.writeText(text).then(() => true, () => false) : Promise.resolve(false)
/** Says that it worked, as nothing else shows it. */
function copyButton(text, words) {
  const show = done => button.replaceChildren(icon(done ? 'check' : 'content_copy', words ? 15 : 17), ...words ? [done ? 'Copied' : 'Copy'] : [])
  const button = h(words ? 'button.text.copy' : 'button.press', { type: 'button', title: 'Copy', 'aria-label': 'Copy', async onclick() {
    if (!await copyText(text())) return say("That didn't copy. Select it and copy it yourself.")
    show(true)
    setTimeout(() => show(false), 1800)
  } })
  show(false)
  return button
}

/** Hands something to the person to keep. */
function save(name, text) {
  const url = URL.createObjectURL(new Blob([text]))
  h('a', { href: url, download: name }).click()
  setTimeout(() => URL.revokeObjectURL(url), 60000)
}
const fileLink = (f, show) => `api/file?${new URLSearchParams({ id: f.id, name: f.name, ...show && { show: 1 } })}`

// Text and code

/** Code, coloured. [inks] is where each colour starts and ends, one after the other. */
function coloured(code, inks = []) {
  const all = []
  let at = 0
  for (let i = 0; i < inks.length; i += 3) {
    if (inks[i] > at) all.push(code.slice(at, inks[i]))
    all.push(h('span', { className: `ink-${inks[i + 2]}` }, code.slice(inks[i], inks[i + 1])))
    at = inks[i + 1]
  }
  all.push(code.slice(at))
  return h('pre', { tabIndex: 0 }, h('code', {}, all))
}

const skippedLines = n => h('.skipped', {}, n === 1 ? '1 line that stays the same' : `${n} lines that stay the same`)
/** The lines of a change in one column. What was taken out comes before what replaced it, a whole stretch at a time. */
function singleLines(rows) {
  const all = [], later = []
  const settle = () => all.push(...later.splice(0))
  rows.forEach(r => {
    if (r.skipped) { settle(); all.push(r) }
    else if (r.old === r.new) { settle(); all.push({ number: r.r, sign: ' ', text: r.new, kind: '' }) }
    else { if ('old' in r) all.push({ number: r.l, sign: '-', text: r.old, kind: 'gone' }); if ('new' in r) later.push({ number: r.r, sign: '+', text: r.new, kind: 'added' }) }
  })
  settle()
  return all
}

/** What changed, side by side where there's room and in one column on a phone. */
function diff(rows, name, end) {
  const added = rows.filter(r => 'new' in r && r.old !== r.new).length, gone = rows.filter(r => 'old' in r && r.old !== r.new).length
  const half = (number, text, kind) => [h('span.number', { class: text === undefined ? 'nothing' : kind }, number), h('span.code', { class: text === undefined ? 'nothing' : kind }, text)]
  const pairs = h('.pairs', {}, rows.map(r => r.skipped ? skippedLines(r.skipped) : [half(r.l, r.old, r.old === r.new ? '' : 'gone'), half(r.r, r.new, r.old === r.new ? '' : 'added')]))
  return h('.diff', {}, h('.bar', {}, h('span.grow', {}, name || 'Changes'), h('span', {}, `+${added}  -${gone}`), end), h('.lines', { tabIndex: 0 }, pairs, h('.single', {}, singleLines(rows).map(l => l.skipped ? skippedLines(l.skipped) : [h('span.number', { class: l.kind }, l.number), h('span.code', { class: l.kind }, `${l.sign} ${l.text}`)]))))
}

/** Something a model wrote, block by block. [onMade] opens what's worth opening by itself. */
function block(b, onMade) {
  if (typeof b === 'string') return h('.said', { html: b })
  if (b.made && onMade) return h('button.made', { type: 'button', onclick: () => onMade(b.at) }, tile(b.kind === 'CODE' ? 'code' : b.kind === 'PAGE' ? 'language' : 'description', 40),
    h('span.grow', {}, h('b', {}, b.made), h('span.quiet', {}, `${b.label}, ${count(b.lines, 'line')}`)), h('span.link', {}, 'Open'))
  if (b.files) return h('.diffs', {}, b.files.map((f, i) => diff(f.rows, f.name, !i && copyButton(() => b.code, true))))
  if (b.code === undefined) return h('p.quiet', {}, `${b.label}: ${b.made}`)
  return h('.code-block', {}, h('.bar', {}, h('span.grow', {}, b.language || 'Code'), copyButton(() => b.code, true)), coloured(b.code, b.inks))
}
/** Draws only the blocks that are different from [old] again, so what's selected stays selected while the rest is written. */
function rich(into, blocks = [], old = [], onMade) {
  blocks.forEach((b, i) => {
    if (b === old[i] && into.children[i]) return
    const e = block(b, onMade)
    into.children[i] ? into.children[i].replaceWith(e) : into.append(e)
  })
  while (into.children.length > blocks.length) into.lastChild.remove()
  return into
}
