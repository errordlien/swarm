'use strict'

// One chat: what was said, what it's doing, and the box to write in.

const COORDINATOR = 'Coordinator'
/** What's typed in each chat, kept while moving around. '' is the new chat. */
const drafts = new Map()
const draftOf = id => { if (!drafts.has(id)) drafts.set(id, { text: '', files: [] }); return drafts.get(id) }
/** Details that were opened, by where they are, so they stay open when what's around them is drawn again. */
const opened = new Set()
const touch = matchMedia('(pointer: coarse)')

const mainChannel = 'channel-main'
const projectOf = chat => chat && state.projects[chat.project]
const skillName = id => state.skills.find(s => s.id === id)?.name
const deviceName = id => state.devices.find(d => d.id === id)?.name
const waitsFor = id => state.mail[id]?.texts || []

// Going places

const goChat = (id, message) => go(`chat/${id}`, () => here('open', { id, message }))
const goNew = project => go('chat', () => here('open/project', { id: project }))
const goLead = id => go(`lead/${id}`, () => here('open/lead', { id }))
const goChannel = id => go(`lead/${id}`, () => here('open/channel', { id }))

// Tools

const TOOL_ICONS = [
  [/^update_checklist$|_todos?$/, 'checklist'], [/^propose_rule$/, 'gavel'], [/^draft_/, 'drafts'], [/^suggest_threads$/, 'lightbulb'], [/^ask_person$/, 'forum'], [/_project$/, 'topic'], [/^propose_plan$/, 'map'],
  [/^run_command$|^run_in_repository$/, 'terminal'], [/^run_code$|pull_request|^push_changes$|^repository_changes$/, 'code'], [/^read_web_page$|^browser_|web/, 'language'],
  [/^(edit_file|edit_github_file|write_file|save_to_folder|update_project_doc|create_project_doc|edit_document|edit_spreadsheet|edit_pdf)$/, 'edit_note'],
  [/^search|search$/, 'search'], [/^(make|edit)_image$/, 'image'], [/_thread$/, 'hub'], [/_channel$/, 'forum'], [/^(remember|forget|recall)$/, 'bookmark'],
  [/^list_f/, 'folder_open'], [/mail/, 'mail'], [/event/, 'calendar_month'], [/^list_project_docs$/, 'description'], [/^use_skill$/, 'school'], [/^(make_|read_|open_document$)/, 'description'],
]
const toolIcon = name => TOOL_ICONS.find(([test]) => test.test(name))?.[1] || 'build'
const HAND_OVER = 'browser_hand_over'
const ALWAYS = {
  run_command: 'Allow this exact command in this chat', read_pull_request: 'Allow this repository in this chat', read_github_file: 'Allow this repository in this chat',
  edit_github_file: 'Allow changes on this branch in this chat', review_pull_request: 'Allow on this pull request in this chat', read_web_page: 'Allow this site in this chat',
}
const CALLS = { WAITING: ['schedule', 'Waiting'], DONE: ['check', 'Done'], FAILED: ['error_outline', "Didn't work"], REFUSED: ['close', 'Not allowed'], STOPPED: ['close', 'Stopped'] }

const textBlock = (label, text) => {
  const lines = text.split('\n').length
  // Otherwise it isn't clear there's more below.
  return h('.detail', {}, h('span.quiet', {}, lines > 12 ? `${label} (${lines} lines, scroll to see them all)` : label), h('pre', { tabIndex: 0 }, text))
}

const CHECKS = { DONE: ['check_circle', 'Done'], DOING: ['play_circle', 'Working on it'], TODO: ['radio_button_unchecked', 'To do'] }
const howFar = items => `${items.filter(i => i.state === 'DONE').length} of ${items.length} done`
const checkItems = items => h('ul.checks', {}, items.map(i => h('li', { class: i.state.toLowerCase() }, icon(CHECKS[i.state][0], 18, CHECKS[i.state][1]), h('span', {}, i.text))))

function callDetails(c, d) {
  if (c.checklist) return [checkItems(c.checklist)]
  if (c.plan) return [rich(h('.rich.plan', { tabIndex: 0 }), c.plan), c.state === 'FAILED' && d.result && textBlock('Result', d.result)]
  return [d.arguments.map(([name, value]) => textBlock(name, value)),
    d.about && textBlock(['remember', 'forget'].includes(c.name) ? 'The note now' : c.name.endsWith('_thread') ? 'Thread' : 'Where', d.about),
    d.change && diff(d.change), !c.asking && d.result && textBlock('Result', d.result)]
}

/** What a tool server asks while one of its tools runs. [answer] sends what was filled in, or a no. */
function formView(f, answer) {
  const problem = h('p.bad', { role: 'alert' })
  const no = h('button.text', { type: 'button', onclick: () => answer('no').catch(e => { problem.textContent = e.message }) }, 'No')
  const says = [h('p.quiet', {}, `${f.from} asks:`), f.message && h('p.said', {}, f.message)]
  const go = (e, filled) => { e.preventDefault(); problem.textContent = ''; answer('yes', filled).catch(e => { problem.textContent = e.message }) }
  if (f.url) return h('.fill', {}, says, h('p.quiet', {}, 'It wants you to go to this page. Check the address first. What you do there is between you and that page.'), h('pre', { tabIndex: 0 }, f.url),
    h('.row', {}, h('a.button.main', { href: f.url, target: '_blank', rel: 'noopener noreferrer' }, 'Open the page'), h('button', { type: 'button', onclick: e => go(e, {}) }, 'Carry on'), no), problem)
  const TYPES = { EMAIL: 'email', LINK: 'url', DATE: 'date' }
  const one = (x, i) => {
    const name = `f${i}`, title = x.title + (x.needed || x.kind === 'YES_NO' ? '' : ' (optional)'), about = x.about && h('span.quiet', {}, x.about)
    if (x.kind === 'YES_NO') return h('label.switch', {}, h('span.grow', {}, title, about), h('input', { type: 'checkbox', role: 'switch', name, value: 'true', checked: x.start[0] === 'true' }))
    if (x.kind === 'MANY') return h('fieldset', {}, h('legend', {}, title, about), x.options.map(([value, label]) => h('label.pick', {}, h('input', { type: 'checkbox', name, value, checked: x.start.includes(value) }), label)))
    if (x.kind === 'ONE') return h('label', {}, title, about, h('select', { name }, h('option', { value: '' }, x.needed ? 'Pick one' : 'None'), x.options.map(([value, label]) => h('option', { value, selected: x.start[0] === value }, label))))
    return field(title, name, { rows: x.kind === 'TEXT' ? 2 : undefined, type: x.kind === 'TEXT' ? undefined : TYPES[x.kind] || 'text', inputMode: ['NUMBER', 'WHOLE'].includes(x.kind) ? 'decimal' : undefined, value: x.start[0] || '', placeholder: x.kind === 'TIME' ? '2026-12-31T09:00:00+10:00' : '' }, x.about)
  }
  const read = form => { const d = new FormData(form); return Object.fromEntries(f.fields.map((x, i) => [x.name, x.kind === 'YES_NO' ? [String(d.has(`f${i}`))] : d.getAll(`f${i}`).filter(v => v !== '')])) }
  return h('form.fill', { noValidate: true, onsubmit: e => go(e, read(e.currentTarget)) }, says, f.fields.map(one),
    f.fields.length > 0 && h('p.quiet', {}, `This goes to ${f.from}. Don't put passwords or card numbers here.`), problem, h('.row', {}, h('button.main', { type: 'submit' }, f.fields.length ? 'Send' : 'Yes'), no))
}

/** One use of a tool: a line to press for the details, or a question to answer. */
function toolView(c, at) {
  const where = `${at.message}/${at.step}/${at.call}`
  const inside = h('.inside', {})
  const answer = said => act('call/answer', { ...at, answer: said })
  const watch = c.browser && at.last && (() => browserWindow(c.browser, at.chat))
  const head = [tile(toolIcon(c.name), 30), h('b', {}, c.asking && c.name !== HAND_OVER && !c.form ? `${c.title}?` : c.title)]
  const status = c.state === 'RUNNING' ? spinner('Running') : h('span', { class: c.state === 'FAILED' ? 'bad' : 'dim' }, icon(CALLS[c.state][0], 18, CALLS[c.state][1]))
  if (c.asking) {
    const hands = c.name === HAND_OVER
    inside.append(...tidy([c.why && h('p', {}, c.why), !hands && callDetails(c, c.details), c.form ? formView(c.form, (said, filled) => send('call/answer', { ...at, answer: said, filled })) : h('.row', {}, hands
      ? [watch && h('button.main', { onclick: watch }, 'Open the browser'), h('button', { onclick: answer('yes') }, "I'm done"), h('button.text', { onclick: answer('no') }, 'Skip this')]
      : c.plan ? [h('button.main', { onclick: answer('yes') }, 'Approve and start'), h('button', { onclick: answer('no') }, 'Keep planning')]
      : [h('button.main', { onclick: answer('yes') }, c.once ? 'Allow' : 'Allow once'), !c.once && h('button', { onclick: answer('always') }, c.always || ALWAYS[c.name] || 'Always allow in this chat'), h('button.text', { onclick: answer('no') }, "Don't allow")])]))
    return h('.tool-use.asking', { role: 'group', 'aria-label': c.title }, h('.line', {}, head, h('span.grow', {}), status), inside)
  }
  const hint = h('span.grow.hint', {}, c.hint)
  const line = h('button.line', { type: 'button', 'aria-expanded': 'false', onclick: () => { opened.has(where) ? opened.delete(where) : opened.add(where); show() } }, head, hint, status)
  function show() {
    const on = opened.has(where)
    line.setAttribute('aria-expanded', String(on))
    hint.textContent = on ? '' : c.hint || ''
    inside.hidden = !on
    if (on && !inside.firstChild) {
      inside.append(spinner('Loading'))
      send('call', at).then(d => inside.replaceChildren(...tidy([c.why && h('p', {}, c.why), callDetails(c, d)])), e => inside.replaceChildren(h('p.bad', {}, e.message)))
    }
  }
  show()
  return h('.tool-use', {}, h('.row.flat', {}, line, watch && h('button.text', { onclick: watch }, 'Watch')), inside)
}

const SCREEN = 'application/vnd.swarm.screen+json'
/** Which are open, by file. Drawing the chat again keeps them as they are, with what was done in them. */
const screens = new Map()
/** Puts a draft that was changed from elsewhere on screen. */
let drafted = () => {}

/** A tool server's own screen for what its tool came back with. It opens below its card. */
function screenCard(f, chat) {
  if (screens.has(f.id)) return screens.get(f.id)
  const name = f.name.replace(/\.screen$/, ''), problem = h('p.bad', { role: 'alert' }), inside = h('div', {})
  const says = h('span.link', {}, 'Open')
  let stop = null
  const box = h('.picture', {}, h('button.made', { type: 'button', onclick: () => stop ? close() : show() }, tile('extension'), h('span.grow', {}, h('b', {}, name), h('span.quiet', {}, 'A screen from the service')), says), problem, inside)
  function close() { stop(); stop = null; screens.delete(f.id); inside.replaceChildren(); says.textContent = 'Open' }
  async function show() {
    problem.textContent = ''
    try {
      const screen = await send('screen/open', { id: f.id })
      const frame = h('iframe.screen', { title: screen.title, sandbox: 'allow-scripts allow-forms' })
      // It listens before there's anything to hear.
      stop = hostScreen(frame, screen, {
        dark: state.theme ? state.theme === 'dark' : matchMedia('(prefers-color-scheme: dark)').matches,
        agree: text => new Promise(done => { let yes = false; ask({ title: screen.from, body: h('p.said', {}, text), yes: 'Allow', no: "Don't allow", work: async () => { yes = true } }); dialog.addEventListener('close', () => done(yes), { once: true }) }),
        service: what => send('screen/ask', { id: f.id, ...what }),
        open: url => { window.open(url, '_blank', 'noopener,noreferrer') },
        draft: text => { const d = draftOf(chat || ''); d.text = [d.text.trimEnd(), text].filter(Boolean).join('\n\n'); drafted(); say('Added to your message.') },
        size: height => { frame.style.height = `${Math.min(Math.max(height, 120), 720)}px` },
      })
      screens.set(f.id, box)
      frame.src = `api/screen?${new URLSearchParams({ id: f.id })}`
      inside.replaceChildren(h('p.quiet', {}, `From ${screen.from}. It can't see your chats or keys, and asks before it uses a tool.${screen.reaches.length ? ` It can reach ${screen.reaches.join(', ')}.` : ''}`), frame)
      says.textContent = 'Close'
    } catch (e) { problem.textContent = e.message }
  }
  return box
}

/** Prompts and files that services have ready. */
function pickOffer(onPick) {
  const body = h('div', {}, spinner('Loading'))
  ask({ title: 'From a service', yes: null, no: 'Close', body: [h('p.quiet', {}, 'What you pick goes in your message, so you can read it before you send it.'), body] })
  const take = async (o, filled) => { const got = await send('offers/take', { server: o.server, kind: o.kind, name: o.name, filled }); dialog.close(); onPick(got.text, got.files) }
  const show = all => {
    const list = h('div', {})
    const fill = words => {
      const some = all.filter(o => `${o.title} ${o.about} ${o.from}`.toLowerCase().includes(words.trim().toLowerCase()))
      list.replaceChildren(...[...new Set(some.map(o => o.server))].flatMap(id => { const own = some.filter(o => o.server === id).slice(0, 100); return [h('h3.quiet', {}, own[0].from), h('.models', {}, own.map(o => h('button.pick', { type: 'button', onclick: e => pick(o, e.currentTarget) }, icon(o.kind === 'PROMPT' ? 'edit_note' : 'description'), h('span.grow', {}, o.title, h('span.quiet', {}, o.about)))))] }))
    }
    const pick = async (o, button) => {
      if (o.form.fields.length) return body.replaceChildren(formView(o.form, (said, filled) => said === 'no' ? Promise.resolve(show(all)) : take(o, filled)))
      button.disabled = true
      try { await take(o, {}) } catch (e) { button.disabled = false; list.prepend(h('p.bad', { role: 'alert' }, e.message)) }
    }
    fill('')
    body.replaceChildren(...tidy([!all.length && h('p', {}, 'None of your services have prompts or files of their own. Models can still use their tools.'), all.length > 8 && h('input', { type: 'search', placeholder: 'Find', 'aria-label': 'Find', oninput() { fill(this.value) } }), list]))
  }
  send('offers').then(r => show(r.offers), e => body.replaceChildren(h('p.bad', {}, e.message)))
}

/** Something a tool made: a picture as it is, anything else as a card. */
function madeFile(f, at) {
  if (f.mime === SCREEN) return screenCard(f, at)
  const ending = f.name.split('.').pop().toLowerCase()
  const card = h('a.made', { href: fileLink(f), download: f.name }, tile(f.kind === 'IMAGE' ? 'image' : ['xlsx', 'csv'].includes(ending) ? 'table_chart' : ending === 'pptx' ? 'slideshow' : 'description'), h('span.grow', {}, h('b', {}, f.name), h('span.quiet', {}, fileSize(f.size))), icon('save_alt', 20, 'Save'))
  if (['mp3', 'wav', 'ogg', 'm4a', 'flac'].includes(ending)) return h('.picture', {}, h('audio', { src: fileLink(f, true), controls: true, preload: 'none', onerror() { this.remove() } }), card)
  if (f.kind !== 'IMAGE') return card
  return h('.picture', {}, h('a', { href: fileLink(f, true), target: '_blank' }, h('img', { src: fileLink(f, true), alt: f.name, loading: 'lazy', onerror() { this.parentNode.remove() } })), card)
}

function threadCard(id) {
  const t = state.chats[id]
  return h('button.made', { type: 'button', class: t.state === 'NEEDS_YOU' ? 'asking' : '', onclick: () => goChat(id) }, threadMark(t.state), h('b.grow', {}, t.title), h('span.quiet', {}, STATES[t.state][1]))
}

/** A channel Main suggests, to make with one press, or one that's there, to open. */
function channelCard(c) {
  const there = state.projects[c.id]
  if (there) return h('.card.list', {}, openRow(projectIcon(there, 34), there.name, 'Channel under Main', () => goChannel(c.id)))
  return h('.card.channel', {}, h('.row.start', {}, projectIcon(c, 34), h('.grow', {}, h('h3', {}, `New channel: ${c.name}`), h('p', {}, c.purpose), c.why && h('p.quiet', {}, c.why),
    c.notes && h('details', {}, h('summary', {}, "See what it's told from this chat"), h('p.quiet.lines-kept', {}, c.notes)),
    h('.row', {}, h('button.main', { onclick: act('channel/make', { idea: c }) }, 'Create'), h('button.text', { onclick: () => editChannel(null, c) }, 'Change first')))))
}

// Messages

function thinking(text, now, where) {
  const line = h('button.thinking', { type: 'button', onclick: () => { opened.has(where) ? opened.delete(where) : opened.add(where); show() } })
  const inside = h('p.thought', {}, text)
  function show() {
    const on = opened.has(where)
    line.replaceChildren(icon('psychology', 18), now ? 'Thinking…' : 'Thought about it', icon(on ? 'keyboard_arrow_up' : 'keyboard_arrow_down', 18))
    line.setAttribute('aria-expanded', String(on))
    inside.hidden = !on
  }
  show()
  return h('div', {}, line, inside)
}

function versions(id, busy) {
  const all = state.open.versions[id]
  if (!all) return false
  const at = all.indexOf(id)
  const to = (name, label, step) => press(name, label, act('version', { message: all[at + step] }, here), { disabled: busy || !all[at + step] })
  return [to('chevron_left', 'Earlier version', -1), h('span.small', {}, `${at + 1}/${all.length}`), to('chevron_right', 'Later version', 1)]
}

const fileChips = (files, onRemove) => h('.files', {}, files.map(f => {
  const picture = f.kind === 'IMAGE' && (f.url || f.id) && h('img', { src: f.url || fileLink(f, true), alt: f.name, loading: 'lazy' })
  const inside = [picture, (!picture || onRemove) && h('span.name', {}, f.name), f.sending && spinner('Uploading'), onRemove && press('close', `Remove ${f.name}`, () => onRemove(f))]
  return onRemove || !f.id ? h('span.file', {}, inside) : h('a.file', { href: fileLink(f, f.kind === 'IMAGE'), ...f.kind === 'IMAGE' ? { target: '_blank' } : { download: f.name } }, inside)
}))

function editMessage(id, text) {
  ask({ title: 'Edit message', yes: 'Send', wide: true, body: [h('textarea', { name: 'text', rows: 8, value: text, required: true, 'aria-label': 'Message' }), h('p.quiet', {}, 'The old one stays, with its answers. You can go back to it.')], async work(f) { await here('edit', { message: id, text: f.get('text') }) } })
}

function teamMessage(label, text, id) {
  const long = text.length > 400 || text.split('\n').length > 6
  const where = `team/${id}`
  const said = h('p.lines-kept', {}, text)
  const more = long && h('button.text', { onclick: () => { opened.has(where) ? opened.delete(where) : opened.add(where); show() } })
  function show() { if (!long) return; said.classList.toggle('few', !opened.has(where)); more.textContent = opened.has(where) ? 'Show less' : 'Show all' }
  show()
  return h('.team', {}, h('.row.quiet', {}, icon('hub', 15), label), said, more, state.open?.versions[id] && h('.tools', {}, versions(id, state.chats[state.open.id].busy)))
}

const used = n => !n ? '' : n < 1000 ? 'Under 1k tokens' : n < 1e6 ? `About ${Math.floor(n / 1000)}k tokens` : `About ${Math.floor(n / 1e5) / 10}m tokens`

/** The files a reply changed, and a way back to before it. */
function editsView(id, edits) {
  const where = `edits/${id}`, on = opened.has(where), chat = state.open.id, offer = state.open.undo?.[id]
  const undo = () => ask({ title: offer.title, yes: 'Undo', body: h('div', {}, h('p', {}, offer.words), h('ul.edited', {}, offer.files.map(f => h('li', {}, h('code', {}, f))))), work: async () => { await here('undo', { chat, message: id }) } })
  return h('.edits', {},
    h('.row', {}, h('button.checkline', { type: 'button', 'aria-expanded': String(on), title: on ? 'Hide the files' : 'Show the files', onclick() { on ? opened.delete(where) : opened.add(where); this.closest('.edits').replaceWith(editsView(id, edits)) } },
      icon('difference', 18), h('span.grow', {}, edits.title), icon(on ? 'keyboard_arrow_up' : 'keyboard_arrow_down', 18)),
    offer && h('button.plain', { type: 'button', onclick: undo, disabled: !!state.chats[chat]?.busy }, 'Undo')),
    on && h('ul.edited', {}, edits.files.map(f => h('li', {}, h('code', {}, f.name), h('span', { class: f.stuck ? 'small bad' : 'small' }, f.says))), edits.more && h('li.small', {}, `And ${edits.more} more, which can't be undone here.`)))
}

/** What a message looks like now, and how to bring it up to date. */
function messageView(id, m, with_) {
  const chat = state.open.id, busy = with_.busy
  if (m.from) {
    if (m.from === 'task') return { e: h('p.quiet.aside', {}, m.said) }
    if (m.from === 'watch') return { e: h('.report', {}, h('.row', {}, icon('visibility', 17), h('b.grow', {}, m.title), h('span.quiet', {}, ago(m.at))), rich(h('.rich', {}), m.text), (m.files || []).map(f => madeFile(f, state.place.open)), m.steps?.flatMap(s => s.calls).map(c => deskCard(c, chat)), m.question && askCard(m.question, state.open.answers[id], true)) }
    if (m.from !== 'me') return { e: teamMessage(m.from === 'github' ? 'From GitHub' : m.from === 'main' ? 'From Main' : m.from === 'project' ? 'From another project' : state.chats[chat].kind === 'lead' ? 'From a thread' : 'From the coordinator', m.said, id) }
    const about = [m.plan && 'Plan first', m.research ? 'Research' : m.review && 'Code review', m.skill && skillName(m.skill)].filter(Boolean)
    return { e: h('.message.mine', {}, m.files && fileChips(m.files), m.said && h('p.bubble', {}, m.said),
      h('.tools', {}, about.map(a => h('span.label', {}, a)), versions(id, busy), h('span.hover', {}, copyButton(() => m.said), press('edit', 'Edit', () => editMessage(id, m.said), { disabled: busy })))) }
  }
  // A reply. It changes many times while it's written, and only what's new is drawn then.
  const who = h('.who', {}), steps = h('.steps', {}), thought = h('div', {}), text = h('.rich', {}), asked = h('div', {}), end = h('.ending', {})
  const e = h('.message.reply', {}, who, steps, thought, text, asked, end)
  let had = {}
  const made = part => at => openMade(`${id}/${part}/${at}`)
  const stepView = (s, step) => {
    const into = h('.step', {}, s.reasoning && thinking(s.reasoning, false, `${id}/${step}`), s.text && rich(h('.rich', {}), s.text, [], made(step)))
    // The choices go under the reply's text, which is the question.
    s.calls.forEach((c, call) => c.question || into.append(
      deskCard(c, chat) || (c.channel && state.chats[chat].kind === 'lead' ? channelCard(c.channel) : c.thread && c.name === 'start_thread' && state.chats[c.thread] ? threadCard(c.thread) : toolView(c, { chat, message: id, step, call, last: with_.last })),
      ...(c.files || []).map(f => madeFile(f, chat))))
    return into
  }
  function update(m, now) {
    with_ = now
    const streaming = m.state === 'STREAMING', count = m.steps?.length || 0
    const wasSame = had.with === now.key
    if (!wasSame || had.m?.state !== m.state) who.replaceChildren(mark(22, streaming), h('span', {}, (m.model || 'Swarm') + (m.device && deviceName(m.device) ? ` on ${deviceName(m.device)}` : '')))
    ;(m.steps || []).forEach((s, i) => { if (!wasSame || had.m?.steps?.[i] !== s) { const view = stepView(s, i); steps.children[i] ? steps.children[i].replaceWith(view) : steps.append(view) } })
    while (steps.children.length > count) steps.lastChild.remove()
    const calls = m.steps?.at(-1)?.calls || []
    const waits = streaming && !m.text.length && !calls.some(c => c.state === 'RUNNING' || c.state === 'WAITING')
    thought.replaceChildren(...tidy([m.reasoning ? thinking(m.reasoning, streaming && !m.text.length, `${id}/end`) : waits && h('p.quiet', {}, 'Waiting for an answer…')]))
    rich(text, m.text, had.m ? had.m.text : [], made(count))
    if (!wasSame || had.m?.question !== m.question) asked.replaceChildren(...tidy(m.question && askCard(m.question, state.open.answers[id])))
    if (!wasSame || !had.m || had.m.state !== m.state || had.m.notice !== m.notice || had.m.edits !== m.edits) {
      const read = !streaming && (m.read || []).filter(c => state.projects[c])
      end.replaceChildren(...tidy([
        m.edits && editsView(id, m.edits),
        read && read.length > 0 && h('.row.read', {}, h('span.small', {}, 'Looked in'), read.map(c => h('button.chip', { onclick: () => goChannel(c) }, projectIcon(state.projects[c], 20), state.projects[c].name))),
        m.notice && h('p', { class: m.state === 'FAILED' ? 'failed' : 'quiet' }, now.corrected && m.state === 'STOPPED' ? 'You stepped in here.' : m.notice),
        !streaming && h('.tools', {}, versions(id, now.busy), copyButton(() => plainText(m)), press('refresh', 'Try again', act('retry', { message: id }, here), { disabled: now.busy }), h('span.small', {}, used(m.tokens))),
      ]))
    }
    had = { m, with: now.key }
  }
  update(m, with_)
  return { e, update }
}

/** A reply as text, for the clipboard. */
function plainText(m) {
  const one = b => { if (typeof b === 'string') { const e = h('div', { html: b }); e.querySelectorAll('li').forEach(l => l.prepend('- ')); e.querySelectorAll('br').forEach(l => l.replaceWith('\n')); e.querySelectorAll('p,li,tr,h1,h2,h3,h4,h5,h6').forEach(l => l.append('\n')); e.querySelectorAll('td,th').forEach(l => l.append('\t')); return e.textContent.trim() } return b.code === undefined ? b.made : '```' + b.language + '\n' + b.code + '\n```' }
  return [...(m.steps || []).map(s => s.text || []), m.text].flat().map(one).join('\n\n')
}

// What was made, beside the chat

/** {spot, newest}: with newest, it moves on to later versions. */
let madeOpen = null
let drawMade = () => {}
const openMade = spot => { madeOpen = { spot, newest: true, first: true }; codeOpen = null; drawCode(); drawMade(true) }

function madePanel() {
  const panel = h('section', { id: 'made', hidden: true, 'aria-label': 'What was made' })
  let asked = 0, had = null, code = false, now = null, tried = null
  function close() { madeOpen = null; drawMade() }
  function show(version) {
    const { spots, at } = version, last = spots.length - 1
    const go = to => { madeOpen = { spot: spots[to], newest: to === last }; drawMade(true) }
    const picked = (name, on) => h('button', { 'aria-pressed': String(code === on), onclick: () => { code = on; show(version) } }, name)
    const body = code || version.kind === 'CODE' ? coloured(version.code, version.inks)
      : version.kind === 'DOCUMENT' ? rich(h('.rich.paper', {}), version.text)
      : !version.finished ? h('p.quiet.paper', {}, "It'll show here once it's written.")
      : h('iframe', { title: version.name, sandbox: 'allow-scripts allow-forms allow-modals', src: `api/preview?${new URLSearchParams({ chat: state.open.id, spot: spots[at] })}` })
    const frame = panel.querySelector('iframe')
    // Loading the same page again would lose what was done in it.
    const keep = frame && body.tagName === 'IFRAME' && frame.src === body.src && now?.code === version.code
    const head = [h('.row.head', {}, h('h2.grow', {}, version.name), copyButton(() => version.code), press('save_alt', 'Save as a file', () => save(version.file, version.code)), press('close', 'Close', close)),
      h('.row.head', {}, version.kind !== 'CODE' && h('.choices', {}, picked('Preview', false), picked('Code', true)), h('span.grow', {}), last > 0 && [press('chevron_left', 'Earlier version', () => go(at - 1), { disabled: !at }), h('span.small', {}, `${at + 1}/${last + 1}`), press('chevron_right', 'Later version', () => go(at + 1), { disabled: at === last })])]
    if (keep) { while (panel.firstChild !== frame) panel.firstChild.remove(); frame.before(...tidy(head)) } else panel.replaceChildren(...tidy(head), body)
    now = version
  }
  async function draw(force) {
    const on = !!madeOpen && !!state.open
    panel.hidden = !on
    document.body.classList.toggle('making', on)
    if (!on) { had = now = null; code = false; panel.replaceChildren(); return }
    if (!force && had === state.open.messages) return
    had = state.open.messages
    const mine = ++asked, { spot, newest, first } = madeOpen
    if (first) { code = false; madeOpen.first = false }
    clearTimeout(tried)
    try {
      const version = await send('made', { chat: state.open.id, spot, newest })
      if (mine === asked && madeOpen) show(version)
    } catch (e) { if (mine === asked) { madeOpen = null; draw(); if (force) say(e.message) } }
  }
  drawMade = draw
  return panel
}

// Code, beside the chat

/** The chat that what's beside it is open for. */
let codeOpen = null
let drawCode = () => {}
const openCode = () => { codeOpen = state.open.id; if (madeOpen) { madeOpen = null; drawMade() } drawCode() }
const MARKS = { bad: 'error_outline', good: 'check_circle', waits: 'schedule' }
const RESULTS = { PASSED: ['check_circle', 'Passed', 'good'], FAILED: ['error_outline', 'Failed', 'bad'], WAITING: ['schedule', 'Running', 'waits'], SKIPPED: ['block', 'Skipped', 'waits'] }

/** Above the message box: how the pull requests of this chat are going. */
const pullStrip = pulls => h('.checkstrip', {}, pulls.filter(p => !p.over).slice(0, 3).reverse().map(p => h('button.checkline.pull', { type: 'button', title: 'Show its checks', onclick: openCode },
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

function codePanel() {
  const panel = h('section', { id: 'code', hidden: true, 'aria-label': 'Code' })
  let had = null
  drawCode = force => {
    const O = state?.open, on = !!codeOpen && O?.id === codeOpen && !!O.pulls && !madeOpen
    panel.hidden = !on
    if (!on) { had = null; panel.replaceChildren(); return }
    const now = JSON.stringify([O.pulls, !!state.chats[O.id]?.busy])
    if (!force && had === now) return
    had = now
    const top = panel.lastChild?.scrollTop || 0
    panel.replaceChildren(h('.row.head.one', {}, h('h2.grow', {}, O.pulls.length === 1 ? 'Pull request' : 'Pull requests'), press('close', 'Close', () => { codeOpen = null; drawCode() })), h('.code-body', {}, O.pulls.map(p => pullCard(O.id, p))))
    panel.lastChild.scrollTop = top
  }
  return panel
}

// The message box

/** Everything that can be picked to answer with. */
const EFFORTS = { '': 'Usual', low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra high' }
const inWords = ref => ref.model + (ref.effort ? `, ${ref.effort}` : '')

/** A row that says which model something runs on, or [usual] if none was picked for it, and lets another be. */
const modelRow = (title, picked, usual, onPick) => openRow(null, title, picked ? inWords(picked) : usual, () => pickModel(onPick, title, { ...picked, other: true }, usual).catch(e => tell(e.message)))

/** For the chat that's open, or in place of [instead]. Where [usual] can be picked as well, [onPick] gets nothing for it. */
async function pickModel(onPick = ref => here('pick', ref), title = 'Pick a model', instead = {}, usual) {
  const { groups, problem, now, fixed, ...more } = await here('models', instead)
  usual ||= more.usual
  const list = h('.models', { role: 'listbox', 'aria-label': 'Models' })
  const search = h('input', { type: 'search', placeholder: 'Search models', 'aria-label': 'Search models', oninput: draw })
  const pick = ref => async () => { try { await onPick(ref); dialog.close() } catch (e) { bad.textContent = e.message } }
  const bad = h('p.bad', { role: 'alert' }, problem)
  const effort = now && h('div', {}, h('h3.quiet', {}, `How hard ${now.model} thinks`),
    fixed ? h('p.quiet', {}, "It decides that itself when it's used straight from Claude's own service. Through OpenRouter you can choose.")
      : h('.choices', {}, Object.entries(EFFORTS).map(([value, name]) => h('button', { type: 'button', 'aria-pressed': String((now.effort || '') === value), onclick: pick({ ...now, effort: value }) }, name))))
  function draw() {
    const typed = search.value.trim(), small = typed.toLowerCase()
    const hidden = groups.reduce((n, g) => n + g.hidden, 0)
    list.replaceChildren(...tidy([usual && !typed && h('button.pick', { type: 'button', role: 'option', 'aria-selected': String(!now), onclick: pick() }, h('span.grow', {}, usual), !now && icon('check', 18, 'In use')), groups.map(g => {
      const some = g.models.filter(m => m.model.toLowerCase().includes(small))
      // Some providers don't list everything they serve.
      const other = typed && !g.models.some(m => m.model.toLowerCase() === small) && g.provider
      if (!some.length && !other) return false
      return [h('h3.quiet', {}, g.name), some.map(m => h('button.pick', { type: 'button', role: 'option', 'aria-selected': String(!!m.on), disabled: !m.ref || m.asleep, onclick: pick(m.ref) }, h('span.grow', {}, m.model, m.place && h('span.quiet', {}, `Runs on ${m.place}${m.asleep ? ", which isn't answering" : ''}`)), m.on && icon('check', 18, 'In use'))),
        other && h('button.pick', { type: 'button', onclick: pick({ provider: g.provider, device: g.device, model: typed }) }, `Use "${typed}"`)]
    }), hidden > 0 && h('p.quiet', {}, `${hidden} hidden. Change that in Settings, under Models.`), !groups.length && h('p.quiet', {}, 'No models yet. Add a provider in Settings, under Models.')]))
  }
  draw()
  ask({ title, yes: null, no: 'Close', body: [search, !problem && h('p.quiet', {}, 'Your server does the work, with models from any of your devices.'), bad, effort, list] })
}
const openModels = () => pickModel().catch(e => tell(e.message))

function pickSkill(onPick) {
  const on = state.skills.filter(s => s.on)
  ask({ title: 'Use a skill', yes: null, no: 'Close', body: [h('p.quiet', {}, 'Instructions for a kind of job. Models also pick one by themselves when a job calls for it.'),
    h('.models', {}, on.map(s => h('button.pick', { type: 'button', onclick: () => { dialog.close(); onPick(s.id) } }, h('span.grow', {}, s.name, h('span.quiet', {}, s.about))))), !on.length && h('p', {}, 'None are on.')] })
}

/** Where to write. [place] says which draft is there, [hint] what an empty one says, and [sent] is for afterwards. */
function composer(place, hint, typed, sent) {
  const problem = h('p.bad', { role: 'alert', hidden: true })
  const about = h('.about', {}), files = h('div', {})
  const wrong = text => { problem.textContent = text || ''; problem.hidden = !text }
  const box = h('textarea', { rows: 1, 'aria-label': 'Message', enterKeyHint: touch.matches ? 'enter' : 'send',
    oninput() { draftOf(place()).text = this.value; grow(); buttons(); typed?.() },
    onkeydown(e) { if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && !touch.matches) { e.preventDefault(); say_() } },
    onpaste(e) { const all = [...e.clipboardData?.files || []]; if (all.length) { e.preventDefault(); add(all) } } })
  const grow = () => { box.style.height = 'auto'; box.style.height = `${box.scrollHeight}px` }
  const model = h('button.model', { type: 'button', title: 'Pick a model', onclick: () => state.providers.length || state.devices.length ? openModels() : go('settings/models') })
  const ends = h('.row.flat', {})
  const file = h('input', { type: 'file', multiple: true, hidden: true, onchange() { const all = [...this.files]; this.value = ''; add(all) } })
  const change = how => { Object.assign(draftOf(place()), how); update(); box.focus() }
  const more = press('add', 'Add files, a folder, research, a code review, a plan or a skill', () => menu(more, [
    ['attach_file', 'Attach files', () => file.click(), 'Pictures, documents, text and code'],
    state.place.lends.length > 0 && ['folder_open', 'Work in a folder', pickFolder, `On ${state.place.lends.map(d => d.name).join(', ')}`, busy()],
    ['travel_explore', 'Research', () => change({ research: true, review: false, skill: null }), state.place.searches ? 'Search widely and write a report with sources' : 'Needs web search. See Tools in Settings.', !state.place.searches],
    ['rate_review', 'Review code', () => change({ research: false, review: true, skill: null }), 'A pull request, a folder\'s changes or code you paste'],
    ['map', 'Plan first', () => change({ plan: true }), 'See and approve a plan before anything is changed'],
    state.servers.some(s => s.on) && ['extension', 'From a service', () => pickOffer((text, all) => { const d = draftOf(place()); change({ text: [d.text.trimEnd(), text].filter(Boolean).join('\n\n'), files: [...d.files, ...all.filter(f => !d.files.some(x => x.id === f.id))] }) }), 'Prompts and files your services have ready'],
    ['school', 'Use a skill', () => pickSkill(skill => change({ skill, research: false, review: false })), 'Instructions for a kind of job, like changing code'],
  ], { above: true }), { class: 'round', size: 20 })
  const e = h('form.composer', { onsubmit(event) { event.preventDefault(); say_() },
    ondragover(e) { if ([...e.dataTransfer.types].includes('Files')) { e.preventDefault(); this.classList.add('over') } }, ondragleave() { this.classList.remove('over') },
    ondrop(e) { this.classList.remove('over'); if (e.dataTransfer.files.length) { e.preventDefault(); add([...e.dataTransfer.files]) } } },
  files, about, problem, box, h('.row.flat.under', {}, more, file, h('span.grow', {}), model, ends))

  /** Until the plan is approved, what's said next is still about it. */
  const plans = d => d.plan ?? !!(state.open?.id === state.place.open && state.open?.planning)
  const busy = () => !!state.chats[state.place.open]?.busy
  const ready = d => (d.text.trim() || d.files.length > 0) && !d.files.some(f => f.sending)
  function pickFolder() {
    ask({ title: 'Work in a folder', yes: null, no: 'Close', body: [h('p.quiet', {}, 'It can read, change and run things there, asking first.'),
      state.place.lends.map(d => [h('h3.quiet', {}, d.name), h('.models', {}, d.folders.map(folder => h('button.pick', { type: 'button', onclick: async () => { try { await here('folder', { folder, on: d.id }); dialog.close() } catch (e) { tell(e.message) } } }, icon('folder_open'), h('span.grow', {}, folder))))])] })
  }
  async function add(all) {
    const d = draftOf(place())
    wrong()
    for (const one of all) {
      if (one.size > 20 * 1024 * 1024) { wrong(`${one.name} is over 20 MB.`); continue }
      const f = { name: one.name || 'picture.png', size: one.size, kind: one.type.startsWith('image/') ? 'IMAGE' : 'FILE', sending: true, url: one.type.startsWith('image/') ? URL.createObjectURL(one) : null }
      d.files.push(f)
      update()
      try {
        const there = await sendFile('attach', one, { name: f.name, type: one.type })
        if (d.files.some(x => x !== f && x.id === there.id)) d.files.splice(d.files.indexOf(f), 1)
        Object.assign(f, there, { sending: false })
      } catch (e) { const at = d.files.indexOf(f); if (at >= 0) d.files.splice(at, 1); wrong(e.message) }
      update()
    }
  }
  let going = false
  async function say_() {
    const at = place(), d = draftOf(at)
    if (going || !ready(d)) return
    going = true
    wrong()
    const body = { text: d.text, files: d.files.map(({ id, name, mime, size, kind }) => ({ id, name, mime, size, kind })), research: !!d.research && state.place.searches, review: !!d.review, plan: plans(d), skill: d.skill || undefined }
    drafts.delete(at)
    update()
    try { await here('say', body); sent?.() } catch (e) {
      // It comes back, ahead of whatever was typed since.
      const now = draftOf(at)
      drafts.set(at, { ...d, text: now.text ? `${d.text}\n${now.text}` : d.text, files: [...d.files, ...now.files] })
      wrong(e.message)
    } finally { going = false; update() }
  }
  const honey = (name, label, onclick, disabled) => press(name, label, onclick, { class: 'honey', disabled, size: 20 })
  let drawn = ''
  function buttons() {
    const chat = state.chats[state.place.open], d = draftOf(place())
    const queued = chat?.kind === 'thread' && chat.state === 'QUEUED' && waitsFor(state.place.open).length > 0
    const is = `${!!ready(d)} ${busy()} ${queued}`
    if (is === drawn) return
    drawn = is
    const stop = act('halt', {}, here)
    ends.replaceChildren(...tidy(queued && !ready(d) ? honey('stop', 'Stop', act('thread/stop', { id: state.place.open })) : busy() && !ready(d) ? honey('stop', 'Stop', stop)
      // Sending ends the reply too, but not everyone who wants it to end has more to say.
      : [busy() && press('stop', 'Stop', stop, { size: 20 }), honey('arrow_upward', 'Send', say_, !ready(d))]))
  }
  const tag = (name, text, off, onclick, disabled) => h('.tag', {}, icon(name, 16), h('span.grow', {}, text), press('close', off, onclick, { disabled }))
  let was = null
  function update() {
    const at = place(), d = draftOf(at), P = state.place, chat = state.chats[P.open], talking = busy()
    if (box.value !== d.text || was !== at) { box.value = d.text; grow() }
    if (was !== at) { was = at; wrong(); drawn = ''; if (!touch.matches && !dialog.open) box.focus({ preventScroll: true }) }
    files.replaceChildren(...d.files.length ? [fileChips(d.files, f => { d.files.splice(d.files.indexOf(f), 1); update() })] : [])
    const project = state.projects[chat ? chat.project : P.project]
    const away = project?.folders?.filter(f => f.away).map(f => `${f.name}: ${f.away}`) || []
    const research = d.research && P.searches
    about.replaceChildren(...tidy([
      chat?.kind === 'lead' && teamStrip(P.open, chat),
      state.open?.id === P.open && state.open?.checklist && checkStrip(P.open, state.open.checklist),
      state.open?.id === P.open && state.open?.pulls?.some(p => !p.over) && pullStrip(state.open.pulls),
      P.folder && tag('folder_open', `Working in ${P.folder}${P.folderOn ? ` on ${P.folderOn}` : ''}`, 'Stop working in this folder', act('folder', {}, here), talking),
      P.obstacle && !talking && h('.row.flat', {}, h('span.grow.bad.small', {}, P.obstacle), h('button.text', { type: 'button', onclick: openModels }, 'Change')),
      project?.folders && h('p.small', { class: away.length ? 'bad' : 'quiet' }, [`Project folders: ${project.folders.map(f => f.name).join(', ')}`, ...away].join('\n')),
      (research || d.review) && tag(research ? 'travel_explore' : 'rate_review', research ? 'Research' : 'Code review', 'An ordinary answer instead', () => change({ research: false, review: false })),
      plans(d) && tag('map', 'Plan first', 'Go ahead without a plan', () => change({ plan: false })),
      d.skill && skillName(d.skill) && tag('school', skillName(d.skill), "Don't use this skill", () => change({ skill: null })),
    ]))
    box.placeholder = research ? 'What should be researched?' : d.review ? "Paste a pull request's link or code, or say what to review" : talking ? 'Add something, or change course' : plans(d) ? 'What should be planned?' : !chat || chat.empty ? hint : 'Reply'
    model.replaceChildren(h('span', {}, (P.picked || 'Pick a model') + (P.lender ? ` on ${P.lender}` : '')), icon('keyboard_arrow_down', 18))
    buttons()
  }
  return { e, update, change }
}

/** Above the message box: what it's on now, and all its steps when pressed. */
function checkStrip(id, items) {
  const where = `checks/${id}`, on = opened.has(where), now = items.find(i => i.state === 'DOING') || items.find(i => i.state === 'TODO')
  const line = h('button.checkline', { type: 'button', 'aria-expanded': String(on), title: on ? 'Hide the steps' : 'Show the steps', onclick() { on ? opened.delete(where) : opened.add(where); this.parentNode.replaceWith(checkStrip(id, items)) } },
    icon('checklist', 18), h('span.grow', {}, on ? '' : now?.text), h('span.small', {}, howFar(items)), icon(on ? 'keyboard_arrow_down' : 'keyboard_arrow_up', 18))
  return h('.checkstrip', {}, line, on && checkItems(items))
}

/** Above the message box in a coordinator's chat: how its threads are going, and what's held up. */
function teamStrip(id, chat) {
  const threads = Object.entries(state.chats).filter(([, t]) => t.kind === 'thread' && t.project === chat.project)
  const going = ['NEEDS_YOU', 'WORKING', 'QUEUED'].map(s => [s, threads.filter(([, t]) => t.state === s)]).filter(([, all]) => all.length)
  const waiting = state.mail[id]?.held ? waitsFor(id).length : 0
  if (!going.length && !waiting) return false
  const asking = going[0]?.[0] === 'NEEDS_YOU' && going[0][1][0]
  return h('.row.strip', {}, going.length > 0 && [h('span', { class: asking ? 'bad' : 'link' }, `Threads: ${going.map(([s, all]) => `${all.length} ${STATES[s][1].toLowerCase()}`).join(', ')}`),
    asking && h('button.text', { type: 'button', onclick: () => goChat(asking[0]) }, 'Open it'), h('button.text', { type: 'button', onclick: act('team/stop', { id: chat.project }) }, 'Stop all')],
  waiting > 0 && [h('span.link', {}, waiting === 1 ? 'A thread has news' : `${waiting} updates from threads`), h('button.text', { type: 'button', onclick: act('carry', { id }, here) }, 'Carry on')])
}

/** Who the next message goes to. It's a coordinator unless they want a separate chat. */
/** On the page of the project [at], talking to another one happens in a chat. */
function sessionPick(at) {
  const P = state.place, main = state.projects[mainChannel], project = state.projects[P.project]
  const open = id => () => at && id !== at ? go('chat', () => here('open/project', { id })) : quietly('open/project', { id }, here)
  const button = h('button.session', { type: 'button', title: 'Choose who to talk to', onclick: () => menu(button, [
    [projectIcon(main, 24), main.name, open(), "For anything that isn't in a project"],
    ...projectList().map(([id, p]) => [projectIcon(p, 24), p.name, open(id)]),
    ['chat_bubble_outline', 'A separate chat', () => quietly('open/solo', { on: true }, here), 'One conversation, with no coordinator'],
  ]) }, P.solo ? icon('chat_bubble_outline', 18) : projectIcon(project || main, 20), h('span', {}, P.solo ? `Separate chat${project ? ` in ${project.name}` : ''}` : `With ${(project || main).name}`), icon('keyboard_arrow_down', 18))
  return button
}

function greeting() {
  const P = state.place, project = state.projects[P.project], hour = new Date().getHours()
  const host = P.solo ? null : P.project || mainChannel
  const lead = Object.values(state.chats).find(c => c.kind === 'lead' && c.project === host)
  return h('.greeting', {}, mark(60), h('h1', {}, hour >= 5 && hour < 12 ? 'Good morning' : hour >= 12 && hour < 18 ? 'Good afternoon' : 'Good evening'),
    h('p', {}, project ? `What's next for ${project.name}?` : 'What are we working on?'),
    h('p.quiet', {}, !host ? "A separate chat knows nothing of the others, and can't start threads." : `${project ? 'The coordinator' : state.projects[host].name} ${!lead || lead.empty ? 'answers, and' : 'carries on from last time, and'} can split a big job into threads.`))
}

const way = (name, title, about, onclick) => openRow(tile(name, 40), title, about, onclick)
const welcome = () => h('.greeting', {}, mark(64), h('h1', {}, 'Welcome to Swarm'), h('p.quiet', {}, 'Connect a model to start. You can add more later and switch between them in any chat.'),
  h('.card.list', {}, way('cloud', 'Use a cloud model', 'OpenAI, Claude, OpenRouter and others, with an API key.', () => go('settings/models')),
    state.homeNetwork && way('computer', 'Use a model at home', 'Ollama, LM Studio or anything like them, on your network.', () => go('settings/models')),
    way('devices', 'Link another device', 'Use the models and chats on a phone or PC that already has Swarm.', () => go('settings/devices'))))

const meet = () => h('.greeting', {}, mark(60), h('h1', {}, 'What should get done?'), h('p.quiet', {}, 'The coordinator can split work into threads that run side by side, and tells you how they went. Open any thread to watch it or join in.'),
  h('p.quiet', {}, "It needs a model that's good with tools. Large ones do well. Small ones on your own PC often lose track, so give those a normal chat or a single thread. Every thread uses the model too, so this costs more than one chat."))

function chatHead() {
  const P = state.place, chat = state.chats[P.open], id = chat ? chat.project : P.project, project = state.projects[id]
  const channel = project?.channel, lead = chat?.kind === 'lead', inside = chat?.kind === 'thread' || chat?.kind === 'watch'
  const title = channel && lead ? project.name : chat ? chat.title : P.solo ? 'Separate chat' : project ? COORDINATOR : ''
  const up = () => channel ? goChannel(id) : inside ? goLead(id) : go(`projects/${id}`)
  const extra = project && (lead || (!chat && P.meeting)) && leadTools(id)
  const row = chat && !(channel && lead) && (button => button)(press('more_horiz', `Options for ${chat.title}`, e => chatMenu(e.currentTarget, P.open)))
  return h('header.chat-head', {}, menuButton(), project && h('button.plain', { title: `Open ${project.name}`, disabled: channel && lead, onclick: () => channel ? up() : go(`projects/${id}`) }, projectIcon(project, 32)),
    h('.grow', {}, title && h('h1', {}, title),
      channel && lead ? h('.sub', {}, id !== mainChannel && h('button.link', { onclick: () => goChannel(mainChannel) }, 'Under Main'), project.about && h('span', {}, project.about.split('\n').find(l => l.trim())))
        : project ? h('.sub', {}, h('button', { class: inside ? 'link' : 'dim', onclick: up }, channel ? `Back to ${project.name}` : chat?.kind === 'thread' ? `${project.name}, back to the coordinator` : project.name))
        : P.open === state.main && h('.sub', {}, state.room ? `Also in Matrix, with ${state.bot}` : 'Your assistant')),
    P.open === state.main && chat && !chat.empty && !chat.busy && h('button.text', { onclick: act('fresh', {}, here) }, 'Start over'), extra, row)
}

/** The whole page: everything in it is drawn again only when something it shows is different. */
function chatPage() {
  const head = h('div', {}), list = h('.messages', { id: 'chat' }), middle = h('.scroll', { tabIndex: -1 }, list), foot = h('.foot', {}), starters = h('.starters', {})
  const box = composer(() => state.place.open || '', 'Ask anything', () => { starters.hidden = !unused() })
  drafted = box.update
  const panel = madePanel(), beside = codePanel()
  const column = h('.chat', {}, head, middle, foot)
  const views = new Map()
  let was = null, follow = true, had = {}, tops = 0
  middle.addEventListener('scroll', () => {
    const low = middle.scrollHeight - middle.scrollTop - middle.clientHeight < 60
    // Up is always the person. Down may only be the page catching up.
    if (middle.scrollTop < tops - 2) follow = low; else if (low) follow = true
    tops = middle.scrollTop
  }, { passive: true })
  const down = () => { middle.scrollTop = middle.scrollHeight; tops = middle.scrollTop }
  // Pictures come in late, and would push the end out of sight.
  new ResizeObserver(() => { if (follow && state?.place?.open) down() }).observe(list)

  const starter = (name, text, onclick) => h('button.starter', { onclick }, icon(name, 18), text)
  const unused = () => { const d = draftOf(state.place.open || ''); return !d.text && !d.files.length && !d.research && !d.review && !d.plan && !d.skill }
  function messages() {
    const O = state.open, chat = state.chats[O.id], lead = chat.kind === 'lead'
    const last = O.path.at(-1)
    const around = [chat.busy, lead, state.skills, state.devices, state.projects, state.drafts, state.rules, O.answers]
    const same = had.around && around.every((a, i) => a === had.around[i]) && had.versions === O.versions && had.corrected === O.corrected && had.undo === O.undo
    let at = list.firstChild
    for (const id of O.path) {
      const m = O.messages[id], old = views.get(id)
      const corrected = O.corrected.includes(id)
      const threads = m.steps?.flatMap(s => s.calls).filter(c => c.thread).map(c => state.chats[c.thread]) || []
      const ideas = m.steps?.flatMap(s => s.calls).filter(c => c.channel || m.read).map(c => state.projects[c.channel?.id]?.name) || []
      const desk = m.steps?.flatMap(s => s.calls).filter(c => c.draft || c.rule || c.ideas).map(c => deskNow(c)) || []
      const key = same && old && old.last === (id === last) && !threads.length && !ideas.length && !desk.length ? old.key : JSON.stringify([!!chat.busy, id === last, corrected, O.versions[id], O.undo?.[id], threads.map(t => t && [t.title, t.state]), ideas, desk, O.answers[id], m.skill && skillName(m.skill), m.device && deviceName(m.device)])
      const with_ = { key, busy: !!chat.busy, last: id === last, corrected }
      let view = old
      if (!old || old.m !== m || old.key !== key) {
        if (old?.update) old.update(m, with_)
        else { view = messageView(id, m, with_); old?.e.replaceWith(view.e); if (at === old?.e) at = view.e }
        Object.assign(view, { m, key, last: id === last })
        views.set(id, view)
      }
      if (at === view.e) at = at.nextSibling; else list.insertBefore(view.e, at)
    }
    while (at) { const next = at.nextSibling; at.remove(); at = next }
    views.forEach((_, id) => { if (!(id in O.messages)) views.delete(id) })
    // On its way, once this chat is free or there's room for another thread.
    list.append(...waitsFor(O.id).map((text, i) => teamMessage(`${lead ? 'From a thread' : 'From the coordinator'}, waiting its turn`, text, `mail ${i}`)))
    had = { around, versions: O.versions, corrected: O.corrected, undo: O.undo }
  }
  function update() {
    const P = state.place, chat = state.chats[P.open], project = state.projects[chat ? chat.project : P.project]
    const connected = state.providers.length > 0 || state.devices.length > 0
    const at = P.open || `${P.project} ${P.solo} ${P.meeting}`
    if (was !== at) { was = at; follow = true; views.clear(); had = {}; list.replaceChildren(); madeOpen = null; codeOpen = null }
    const fresh = !chat && !P.meeting
    column.classList.toggle('fresh', fresh && connected)
    head.replaceChildren(chatHead())
    if (chat && state.open && !(chat.empty && chat.kind === 'lead' && project?.channel)) messages()
    else list.replaceChildren(!connected ? welcome() : chat ? channelStart(chat.project) : P.meeting ? meet() : greeting())
    starters.replaceChildren(...tidy(fresh && connected && [
      P.searches && starter('travel_explore', 'Research a topic', () => box.change({ research: true, review: false, skill: null })),
      starter('description', 'Make a document', () => box.change({ text: 'Make a Word document about ' })), starter('rate_review', 'Review code', () => box.change({ research: false, review: true, skill: null })),
      P.lends.length > 0 && starter('folder_open', 'Work in a folder', e => e.currentTarget.closest('.foot').querySelector('.round').click())]))
    starters.hidden = !unused()
    if (chat?.kind === 'watch') foot.replaceChildren(h('.row.watch-foot', {}, h('p.quiet.grow', {}, `This is where it works, and only its last few runs are kept. To talk about it, go back to ${project.name}.`), chat.busy ? h('button.text', { onclick: act('halt', {}, here) }, 'Stop') : state.open?.watch && h('button.text', { onclick: act('watch/run', { id: state.open.watch }) }, 'Run now')))
    else if (!connected) foot.replaceChildren()
    else {
      if (box.e.parentNode !== foot) foot.replaceChildren(h('.pick-place', {}), box.e, starters)
      foot.firstChild.replaceChildren(...fresh ? [sessionPick()] : [])
      box.update()
    }
    panel.update = drawMade()
    drawCode()
    if (follow && chat) down()
    // Seen, as it's on screen.
    if (chat?.kind === 'lead' && project?.unread && document.visibilityState === 'visible') send('read', { id: chat.project }).catch(() => {})
    if (chat?.kind === 'thread' && chat.standing === 'REVIEW' && document.visibilityState === 'visible') send('seen', { id: P.open }).catch(() => {})
  }
  return [[h('.chat-page', {}, column, panel, beside)], update]
}
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') draw() })
