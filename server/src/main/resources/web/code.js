'use strict'

// What's beside a chat that works on code: what it changed, with comments on any
// line, the files it works in, and its pull requests.

/** The chat that what's beside it is open for. */
let codeOpen = null
let drawCode = () => {}
/** With [part], opens that one. */
function openCode(part) {
  codeOpen = state.open.id
  if (part) bench().part = part
  if (madeOpen) { madeOpen = null; drawMade() }
  drawCode(true)
}
const closeCode = () => { codeOpen = null; drawCode() }

/** What was typed and opened there, by chat. It stays while moving around the page. */
const benches = new Map()
const bench = (id = state.open.id) => { if (!benches.has(id)) benches.set(id, { part: null, notes: [], writing: null, unfolded: new Set(), seen: new Map(), changes: null, place: null, path: '', file: null }); return benches.get(id) }
/** Whether there's something in one that would be lost. */
const unsavedCode = () => [...benches.values()].some(b => b.notes.length || b.writing?.text || (b.file && b.file.text !== b.file.saved))
const CODE_PARTS = { changes: 'Changes', files: 'Files', terminal: 'Terminal', pulls: 'Pull requests' }
const codeParts = () => [...state.open?.files ? ['changes', 'files', 'terminal'] : [], ...state.open?.pulls ? ['pulls'] : []]

const MARKS = { bad: 'error_outline', good: 'check_circle', waits: 'schedule' }
const RESULTS = { PASSED: ['check_circle', 'Passed', 'good'], FAILED: ['error_outline', 'Failed', 'bad'], WAITING: ['schedule', 'Running', 'waits'], SKIPPED: ['block', 'Skipped', 'waits'] }

/** Above the message box: how the pull requests of this chat are going. */
const pullStrip = pulls => h('.checkstrip', {}, pulls.filter(p => !p.over).slice(0, 3).reverse().map(p => h('button.checkline.pull', { type: 'button', title: 'Show its checks', onclick: () => openCode('pulls') },
  h('span', { class: `mark-${p.mark}` }, icon(MARKS[p.mark], 18)), h('b', {}, p.short), h('span.grow.dim', {}, p.status), h('span.link', {}, p.ready ? 'Merge' : 'Details'))))

function pullCard(chat, p) {
  const where = `pull/${p.link}`, on = opened.has(where), problem = h('p.bad', { role: 'alert' }, p.trouble)
  const pull = act => here('pull', { id: chat, act, repository: p.repository, number: p.number })
  const press_ = act => async event => {
    const button = event.currentTarget, was = button.textContent
    button.disabled = true
    button.textContent = 'Working…'
    problem.textContent = ''
    try { await pull(act) } catch (e) { problem.textContent = e.message } finally { button.disabled = false; button.textContent = was }
  }
  const few = 6, some = on || p.checks.length <= few ? p.checks : p.checks.filter(c => c.result === 'FAILED' || c.result === 'WAITING').slice(0, few)
  const busy = !!state.chats[chat]?.busy
  return h('section.card.pull-card', {},
    h('.row.flat.top', {}, h('.grow', {}, h('b', {}, p.title || p.short), h('p.small.about-pull', {}, p.about)), h('a.press', { href: p.link, target: '_blank', rel: 'noopener noreferrer', title: 'Open on GitHub', 'aria-label': 'Open on GitHub' }, icon('open_in_new', 18))),
    h('.row.flat.status', { class: `mark-${p.mark}` }, icon(MARKS[p.mark], 20), h('b', {}, p.status)),
    problem,
    !p.over && h('.row', {},
      p.ready && h('button.main', { type: 'button', onclick: () => ask({ title: `Merge ${p.short}?`, yes: 'Merge', body: h('p', {}, `${p.title} goes into ${p.base}.`), work: async () => { await pull('MERGE') } }) }, 'Merge'),
      p.broken && h('button.main', { type: 'button', disabled: busy, onclick: press_('FIX') }, busy ? 'Working on it' : 'Fix it now'),
      h('button', { type: 'button', onclick: press_('LOOK') }, 'Look again')),
    some.length > 0 && h('ul.pull-checks', {}, some.map(c => { const [name, says, tone] = RESULTS[c.result]; return h('li', {}, h('span', { class: `mark-${tone}` }, icon(name, 16)), c.link ? h('a.grow', { href: c.link, target: '_blank', rel: 'noopener noreferrer' }, c.name) : h('span.grow', {}, c.name), h('span.small', {}, says)) })),
    p.checks.length > few && h('button.text', { type: 'button', onclick: () => { on ? opened.delete(where) : opened.add(where); drawCode(true) } }, on ? 'Show fewer' : `Show all ${p.checks.length} checks`),
    !p.over && [toggle('Fix what comes up', p.fixes, on => pull(on ? 'FIXES' : 'NO_FIXES'), 'Failed checks, conflicts and comments from people who work on it'),
      toggle("Merge when it's ready", p.merges, on => pull(on ? 'MERGES' : 'NO_MERGES'), 'Once the checks have passed and GitHub allows it')],
    h('button.text', { type: 'button', onclick: press_('FORGET') }, p.over ? 'Take it off this list' : 'Stop looking after it'))
}

// Changes

const sameSpot = (a, b) => a.key === b.key && a.file === b.file && a.line === b.line && a.old === b.old
const flip = (set, one) => { set.has(one) ? set.delete(one) : set.add(one) }
const codeSays = (text, bad) => h('p', { class: bad ? 'bad paper' : 'quiet paper' }, text)

function changesView(id) {
  const b = bench(id), list = h('.changes', {}), foot = h('.row.code-foot', {}), e = h('.code-body.flush', {}, list)
  const ask_ = (what, body = {}) => send(`bench/${what}`, { id, ...body })
  function ending() {
    foot.hidden = !b.notes.length
    foot.replaceChildren(h('b.grow', {}, count(b.notes.length, 'comment')), h('button.text', { type: 'button', onclick: () => { b.notes = []; draw() } }, 'Discard'),
      h('button.main', { type: 'button', async onclick() { this.disabled = true; try { await here('bench/send', { id, notes: b.notes }); b.notes = []; draw() } catch (problem) { tell(problem.message) } finally { this.disabled = false } } }, 'Send'))
  }
  /** What was said about a line, or what's being said. */
  function noted(spot, redraw) {
    const said = b.notes.find(n => sameSpot(n, spot))
    if (b.writing && sameSpot(b.writing, spot)) {
      const add = h('button.main', { type: 'button', disabled: !b.writing.text.trim(), onclick: () => { const now = { ...b.writing }; b.notes = said ? b.notes.map(n => n === said ? now : n) : [...b.notes, now]; b.writing = null; redraw() } }, 'Add comment')
      const box = h('textarea', { rows: 2, value: b.writing.text, placeholder: 'What should be different?', 'aria-label': 'Comment', maxLength: 4000, oninput() { b.writing.text = this.value; add.disabled = !this.value.trim() } })
      return h('.noting', {}, box, h('.row', {}, h('span.grow', {}), said && h('button.danger', { type: 'button', onclick: () => { b.notes = b.notes.filter(n => n !== said); b.writing = null; redraw() } }, 'Delete'), h('button.text', { type: 'button', onclick: () => { b.writing = null; redraw() } }, 'Cancel'), add))
    }
    return said && h('button.noted', { type: 'button', title: 'Change your comment', onclick: () => { b.writing = { ...said }; redraw() } }, said.text)
  }
  function fileView(f) {
    const at = `${f.key}\n${f.path}`, on = b.unfolded.has(at), seen = b.seen.get(at)
    const redraw = () => { const next = fileView(f); section.replaceWith(next); ending(); next.querySelector('.noting textarea')?.focus({ preventScroll: true }) }
    const about = line => ({ key: f.key, file: f.whole, line: line?.number ?? null, old: line?.sign === '-', code: line?.text || '', text: '' })
    const write = spot => { b.writing = { ...b.notes.find(n => sameSpot(n, spot)) || spot }; redraw() }
    const section = h('section.change', {},
      h('button.change-head', { type: 'button', 'aria-expanded': String(on), onclick: () => { flip(b.unfolded, at); if (on) return redraw(); redraw(); look(f) } }, icon(on ? 'keyboard_arrow_down' : 'chevron_right', 18),
        h('span.grow', {}, h('b', {}, f.name), h('span.small', {}, f.within)), f.kind !== 'CHANGED' && h('span.small', {}, f.kind === 'MADE' ? 'New' : 'Deleted'), 'added' in f && h('span.small.strong', {}, `+${f.added} -${f.removed}`)),
      on && (!seen ? codeSays('Looking…') : seen.problem ? codeSays(seen.problem, true) : h('.lines.flat', {}, singleLines(seen.rows).map(line => line.skipped ? skippedLines(line.skipped)
        : [h('button.line', { type: 'button', title: 'Comment on this line', class: line.kind, onclick: () => write(about(line)) }, h('span.number', {}, line.number), h('span.code', {}, `${line.sign} ${line.text}`)), noted(about(line), redraw)]))),
      on && [noted(about(), redraw), !(b.writing && sameSpot(b.writing, about())) && h('button.text', { type: 'button', onclick: () => write(about()) }, 'Comment on the file')])
    section.at = at
    return section
  }
  async function look(f) {
    const at = `${f.key}\n${f.path}`
    try { b.seen.set(at, await ask_('change', { key: f.key, path: f.path })) } catch (problem) { b.seen.set(at, { problem: problem.message }) }
    const old = [...list.children].find(s => s.at === at)
    if (!old) return
    const typing = old.contains(document.activeElement) && document.activeElement.selectionStart
    const next = fileView(f)
    old.replaceWith(next)
    const box = typing !== false && next.querySelector('.noting textarea')
    if (box) { box.focus({ preventScroll: true }); box.setSelectionRange(typing, typing) }
  }
  function draw() {
    const c = b.changes
    list.replaceChildren(...!c ? [codeSays('Looking…')] : !c.files.length ? [codeSays('Nothing has changed yet. What the AI changes in files shows here, and you can comment on any line.')] : [...c.files.map(fileView), ...c.more ? [codeSays(`And ${count(c.more, 'more file')}.`)] : []])
    ending()
  }
  async function load() {
    try { b.changes = await ask_('changes') } catch (problem) { if (!b.changes) return list.replaceChildren(codeSays(problem.message, true)); return say(problem.message) }
    const top = e.scrollTop
    draw()
    e.scrollTop = top
    b.changes.files.filter(f => b.unfolded.has(`${f.key}\n${f.path}`)).forEach(look)
  }
  draw()
  load()
  return [[e, foot], load]
}

// Files

function filesView(id) {
  const b = bench(id), e = h('.code-body.flush', {})
  const ask_ = (what, body = {}) => send(`bench/${what}`, { id, ...body })
  const within = name => b.path ? `${b.path}/${name}` : name
  async function open(key, path) { try { const { text, version, inks } = await ask_('file', { key, path }); b.file = { key, path, text, saved: text, version, inks }; draw() } catch (problem) { say(problem.message) } }
  function newFile(key) {
    ask({ title: 'New file', yes: 'Make it', body: field('Name', 'name', { required: true, maxLength: 200 }), work: async f => {
      const path = within(f.get('name').trim())
      const { version } = await ask_('save', { key, path, text: '' })
      b.file = { key, path, text: '', saved: '', version, inks: [] }
      draw()
    } })
  }
  let asked = 0
  async function draw() {
    const mine = ++asked
    if (b.file) return e.replaceChildren(...fileEditor(b, ask_, draw))
    if (!e.children.length || e.querySelector('.editor')) e.replaceChildren(codeSays('Looking…'))
    try {
      const { places } = await ask_('changes')
      if (mine !== asked) return
      // With only one there's nothing to pick.
      const place = places.find(p => p.key === b.place) || (places.length === 1 && places[0])
      if (!place) return e.replaceChildren(...places.length ? places.map(p => openRow(icon(p.repository ? 'code' : 'folder_open'), p.name, p.where, () => { b.place = p.key; b.path = ''; draw() })) : [codeSays('This chat has no folders or repositories.')])
      const up = () => { if (b.path) b.path = b.path.split('/').slice(0, -1).join('/'); else b.place = null; draw() }
      const top = h('.row.flat.file-top', {}, (b.path || places.length > 1) && press('arrow_back', 'Up', up), h('b.grow', {}, place.name + (b.path ? `/${b.path}` : '')), !place.readOnly && press('note_add', 'New file', () => newFile(place.key)))
      let all
      try { all = await ask_('folder', { key: place.key, path: b.path }) } catch (problem) { if (mine === asked) e.replaceChildren(top, codeSays(problem.message, true)); return }
      if (mine !== asked) return
      e.replaceChildren(top, ...all.entries.map(one => h('button.file-row', { type: 'button', onclick: () => { if (one.folder) { b.path = within(one.name); draw() } else open(place.key, within(one.name)) } }, h('span', { class: one.folder ? 'mark-folder' : 'mark-waits' }, icon(one.folder ? 'folder' : 'description', 18, one.folder ? 'Folder' : undefined)), h('span.grow', {}, one.name))),
        ...all.entries.length ? [] : [codeSays("It's empty.")], ...all.more ? [codeSays(`And ${all.more} more.`)] : [])
    } catch (problem) { if (mine === asked) e.replaceChildren(codeSays(problem.message, true)) }
  }
  draw()
  return [[e], draw]
}

/** Where the colours are after [was] became [now], until the server has looked at it. */
function movedInks(inks, was, now) {
  let start = 0, end = 0
  const most = Math.min(was.length, now.length)
  while (start < most && was[start] === now[start]) start++
  while (end < most - start && was[was.length - 1 - end] === now[now.length - 1 - end]) end++
  const by = now.length - was.length, out = []
  for (let i = 0; i < inks.length; i += 3) if (inks[i + 1] <= start) out.push(inks[i], inks[i + 1], inks[i + 2]); else if (inks[i] >= was.length - end) out.push(inks[i] + by, inks[i + 1] + by, inks[i + 2])
  return out
}

function fileEditor(b, ask_, back) {
  const f = b.file, problem = h('p.bad.paper', { role: 'alert', hidden: true }), most = 60000
  const wrong = text => { problem.textContent = text || ''; problem.hidden = !text }
  let waiting = null, saving = false
  const under = h('.painted', { 'aria-hidden': 'true' })
  // With a letter at the end, an empty last line has its height too.
  const paint = () => under.replaceChildren(coloured(`${f.text} `, f.text.length > most ? [] : f.inks))
  const button = h('button.main', { type: 'button', hidden: f.text === f.saved, onclick: store }, 'Save')
  const box = h('textarea', { value: f.text, spellcheck: false, wrap: 'off', autocapitalize: 'off', 'aria-label': f.path, oninput() {
    f.inks = movedInks(f.inks, f.text, this.value)
    f.text = this.value
    button.hidden = f.text === f.saved
    paint()
    clearTimeout(waiting)
    if (f.text.length <= most) waiting = setTimeout(async () => { const text = f.text; try { const { inks } = await ask_('inks', { path: f.path, text }); if (text === f.text) { f.inks = inks; paint() } } catch { /* The old colours do. */ } }, 500)
  }, onkeydown(e) {
    if ((e.ctrlKey || e.metaKey) && e.key === 's') { e.preventDefault(); if (f.text !== f.saved) store() }
  } })
  async function store() {
    if (saving) return
    saving = button.disabled = true
    wrong()
    const text = f.text
    try { f.version = (await ask_('save', { key: f.key, path: f.path, text, over: f.version })).version; f.saved = text } catch (e) { wrong(e.message) } finally { saving = button.disabled = false; button.hidden = f.text === f.saved }
  }
  const leave = () => { clearTimeout(waiting); b.file = null; back() }
  paint()
  return [h('.row.flat.file-top', {}, press('arrow_back', 'Back to the folder', () => f.text === f.saved ? leave() : ask({ title: 'Close without saving?', yes: "Don't save", no: 'Keep editing', danger: true, body: h('p', {}, `What you changed in ${f.path.split('/').pop()} isn't saved.`), work: async () => { leave() } })), h('b.grow', {}, f.path), button),
    problem, h('.editor', {}, h('.sheet', {}, under, box))]
}

function codePanel() {
  const panel = h('section', { id: 'code', hidden: true, 'aria-label': 'Code' })
  let shown = null, pulls = null, did = null, again = () => {}
  drawCode = force => {
    const O = state?.open, parts = O ? codeParts() : [], on = !!codeOpen && O?.id === codeOpen && parts.length > 0 && !madeOpen
    panel.hidden = !on
    if (!on) { shown = pulls = did = null; panel.replaceChildren(); return }
    const b = bench(O.id), part = parts.includes(b.part) ? b.part : parts[0], is = `${O.id} ${part} ${parts}`
    // Anything the chat does may have changed something.
    const now = part === 'changes' && Object.values(O.messages).reduce((n, m) => n + (m.edits ? 1000 : 0) + (m.steps || []).reduce((k, s) => k + s.calls.filter(c => c.state === 'DONE').length, 0), 0)
    const pulled = part === 'pulls' && JSON.stringify([O.pulls, !!state.chats[O.id]?.busy])
    const fresh = shown !== is
    if (!fresh && part === 'changes' && did !== now) { did = now; return again() }
    if (!fresh && (part !== 'pulls' || (!force && pulls === pulled))) return
    const top = fresh ? 0 : panel.lastChild?.scrollTop || 0
    shown = is; did = now; pulls = pulled
    const [body, load] = part === 'changes' ? changesView(O.id) : part === 'files' ? filesView(O.id) : part === 'terminal' ? terminalView(O.id) : [[h('.code-body', {}, O.pulls.map(p => pullCard(O.id, p)))], null]
    again = load || (() => {})
    panel.replaceChildren(...tidy([h('.row.head.one', {}, parts.length > 1 ? h('.choices.grow', {}, parts.map(p => h('button', { type: 'button', 'aria-pressed': String(p === part), onclick: () => { b.part = p; drawCode(true) } }, CODE_PARTS[p]))) : h('h2.grow', {}, CODE_PARTS[part]), load && press('refresh', 'Look again', () => again()), press('close', 'Close', closeCode)), body]))
    panel.lastChild.scrollTop = top
  }
  return panel
}
