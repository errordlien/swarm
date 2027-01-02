'use strict'

// Everything on screen comes from one object the server sends whenever it changes.
let state = null
let version = ''
const $ = id => document.getElementById(id)
const dialog = $('dialog')
const TABS = { chat: 'Chat', tasks: 'Tasks', connections: 'Connections', settings: 'Settings' }
let tab = 'chat'
/** The tab, or a page within it, like settings/memories. */
let page = 'chat'

/** Makes an element. Text is always put in as text. */
function h(tag, props, ...children) {
  const [name, ...classes] = tag.split('.')
  const e = document.createElement(name || 'div')
  if (classes.length) e.className = classes.join(' ')
  for (const [key, value] of Object.entries(props || {})) {
    if (value == null || value === false) continue
    if (key.startsWith('on')) e.addEventListener(key.slice(2), value)
    else if (key === 'html') e.innerHTML = value // Only ever from html() on the server, which escapes everything.
    else if (key in e && key !== 'list') e[key] = value
    else e.setAttribute(key, value)
  }
  e.append(...children.flat(9).filter(c => c != null && c !== false && c !== ''))
  return e
}

async function send(what, body = {}) {
  const answer = await fetch(`api/${what}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
    .catch(() => { throw new Error("Couldn't reach your server. Check your connection.") })
  const json = await answer.json().catch(() => ({}))
  if (answer.status === 401) signedOut()
  if (!answer.ok) throw Object.assign(new Error(json.problem || 'Something went wrong. Try again.'), json)
  return json
}

/** For buttons outside dialogs, where a problem has nowhere else to go. */
const act = (what, body) => async event => {
  const button = event?.currentTarget
  if (button) button.disabled = true
  try { await send(what, body) } catch (e) { tell(e.message) } finally { if (button) button.disabled = false }
}

// Dialogs

/** [work] gets the form's values. It returns true to keep the dialog open. */
function ask({ title, body = [], yes = 'Save', danger, work }) {
  const problem = h('p.bad', { role: 'alert' })
  const go = h(danger ? 'button.danger' : 'button.main', { type: 'submit' }, yes)
  const form = h('form', {
    async onsubmit(event) {
      event.preventDefault()
      go.disabled = true
      go.textContent = 'Working…'
      problem.textContent = ''
      try {
        if (!await work(new FormData(form), form)) dialog.close()
      } catch (e) {
        problem.textContent = e.message
        form.failed?.(e)
      } finally {
        go.disabled = false
        go.textContent = yes
      }
    },
  }, h('h2', {}, title), body, problem, h('.end', {}, h('button.text', { type: 'button', onclick: () => dialog.close() }, 'Cancel'), go))
  dialog.replaceChildren(form)
  if (!dialog.open) dialog.showModal()
  return form
}

const confirm = (title, text, yes, what, body) => () => ask({ title, body: h('p', {}, text), yes, danger: true, work: async () => { await send(what, body) } })
const tell = text => { dialog.replaceChildren(h('form', { method: 'dialog' }, h('p', {}, text), h('.end', {}, h('button.main', {}, 'OK')))); if (!dialog.open) dialog.showModal() }
const field = (label, name, props = {}, hint) => h('label', {}, label, h(props.rows ? 'textarea' : 'input', { name, autocomplete: 'off', ...props }), hint && h('span.quiet', {}, hint))
const count = (n, what) => `${n} ${what}${n === 1 ? '' : 's'}`
const toggle = (label, checked, onchange) => h('label.switch', {}, h('input', { type: 'checkbox', checked, onchange: e => onchange(e.target.checked).catch(problem => tell(problem.message)) }), label)

/** For things that may need a sign-in on someone else's page. */
async function connect(what, body) {
  const answer = await send(what, body)
  if (!answer.open) return
  dialog.replaceChildren(h('form', { method: 'dialog' }, h('h2', {}, 'Sign in to carry on'),
    h('p', {}, 'You need to sign in at ', h('b', {}, new URL(answer.open).host), '. It brings you back here when you\'re done.'),
    h('.end', {}, h('button.text', { type: 'button', onclick: () => { send('connect/cancel').catch(() => {}); dialog.close() } }, 'Cancel'), h('a.button.main', { href: answer.open }, 'Go there'))))
  return true
}

// Chat

function questionCard(q) {
  const say = answer => act('answer', { key: q.key, answer })
  return h('.card', {},
    h('p.quiet', {}, q.task ? `For your task "${q.task}", I'd like to use:` : "I'd like to use:"),
    h('h3', {}, q.title),
    q.arguments.length > 0 && h('dl.arguments', {}, q.arguments.map(([name, value]) => [h('dt', {}, name), h('dd', {}, value)])),
    h('.row', {}, h('button.main', { onclick: say('yes') }, q.once ? 'Yes' : 'Yes, once'), h('button', { onclick: say('no') }, 'No'), !q.once && h('button.text', { onclick: say('always') }, q.task ? 'Always for this task' : 'Always in our chat')))
}

const STEP = { WAITING: '…', RUNNING: '…', DONE: '✓', FAILED: 'failed', REFUSED: 'you said no', STOPPED: 'stopped' }

function messageView(m) {
  if (m.task) return h('p.quiet', {}, m.text.replace(/^\[|:?\]$/g, ''))
  if (m.mine) return h('.message.mine', {}, (m.files || []).map(f => `📎 ${f}\n`), m.text)
  return h('.message', {},
    (m.steps || []).map(s => [s.html && h('.said', { html: s.html }), s.calls.map(c => h('p.quiet', {}, `${c.title} ${STEP[c.state]}`))]),
    m.html && h('.said', { html: m.html }),
    (m.made || []).map(f => h('p', {}, h('a', { href: `api/file?id=${encodeURIComponent(f.id)}`, download: f.name }, `📎 ${f.name}`))),
    m.thinking && h('p.quiet', {}, 'Thinking…'),
    m.notice && h('p', { className: m.state === 'DONE' ? 'quiet' : 'bad' }, m.notice))
}

function chatView() {
  const text = h('textarea', { rows: 1, placeholder: 'Message Swarm', 'aria-label': 'Message',
    oninput() { this.style.height = 'auto'; this.style.height = `${this.scrollHeight + 2}px` },
    onkeydown(e) { if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); go() } } })
  const go = async () => {
    const said = text.value.trim()
    if (!said) return
    text.value = ''
    text.oninput?.()
    try { await send('chat', { text: said }) } catch (e) { text.value = said; tell(e.message) }
  }
  const list = h('div', { id: 'chat', 'aria-live': 'polite' })
  const button = h('button.main', { onclick: () => state.chat.busy ? act('stop')() : go() }, 'Send')
  return [[list, h('div', { id: 'composer' }, text, button)], () => {
    const low = innerHeight + scrollY > document.body.scrollHeight - 80
    button.textContent = state.chat.busy ? 'Stop' : 'Send'
    const messages = state.chat.messages
    list.replaceChildren(...(messages.length ? messages.map(messageView) : [state.model
      ? h('.empty', {}, h('p', {}, `Ask me anything here, or message ${state.bot} in Nectar. It's the same chat.`))
      : h('.empty', {}, h('h2', {}, 'First, pick a model'), h('p', {}, 'I need an AI model to think with. Connect one you pay for, or one that runs on a computer at home.'), h('button.main', { onclick: () => provider() }, 'Add a model provider'))]),
    ...state.questions.filter(q => !q.task).map(questionCard))
    if (messages.length && !state.chat.busy) list.append(h('.row', {}, h('button.text', { onclick: act('fresh') }, 'Start a new chat')))
    if (low) scrollTo(0, document.body.scrollHeight)
  }]
}

// Tasks

const DAYS = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
const REPEAT = { ONCE: 'Once', DAILY: 'Every day', WEEKLY: 'Every week', MONTHLY: 'Every month', MINUTES: 'Every so many minutes' }
const EVERY = { DAILY: 'days', WEEKLY: 'weeks', MONTHLY: 'months', MINUTES: 'minutes' }
const IDEAS = [
  { title: 'Morning brief', at: '07:00', repeat: 'DAILY', instructions: "Give me a short brief for today. Look at the calendar, mail and other tools you have. Start with what I need to do or decide, then what's worth knowing. Leave out what can wait." },
  { title: 'Weekly review', at: '16:00', repeat: 'WEEKLY', days: ['FRI'], instructions: 'Look back over this week with the tools you have. Tell me what moved, what got stuck, and the three things that matter most next week.' },
  { title: 'Keep an eye on something', at: '09:00', repeat: 'DAILY', instructions: 'Check [what to check, and where]. Tell me only if [what you want to know about].' },
]

/** The next time the clock says [at], as the form wants it. */
function nextTime(at) {
  const day = new Date()
  const [hour, minute] = at.split(':').map(Number)
  if (day.getHours() * 60 + day.getMinutes() >= hour * 60 + minute) day.setDate(day.getDate() + 1)
  const two = n => String(n).padStart(2, '0')
  return `${day.getFullYear()}-${two(day.getMonth() + 1)}-${two(day.getDate())}T${at}`
}

function editTask(t = {}) {
  const every = h('span', {})
  const days = h('.days', {}, DAYS.map(d => h('label', {}, h('input', { type: 'checkbox', name: 'days', value: d, checked: (t.days || []).includes(d) }), d[0] + d.slice(1).toLowerCase())))
  const number = h('label', {}, every, h('input', { name: 'every', type: 'number', min: 1, value: t.every || 1 }))
  const repeat = h('select', { name: 'repeat', onchange: show }, Object.entries(REPEAT).map(([value, name]) => h('option', { value, selected: value === (t.repeat || 'ONCE') }, name)))
  function show(event) {
    const r = repeat.value
    if (event) number.lastChild.value = r === 'MINUTES' ? 60 : 1
    number.hidden = r === 'ONCE'
    number.style.display = days.style.display = ''
    if (r === 'ONCE') number.style.display = 'none'
    if (r !== 'WEEKLY') days.style.display = 'none'
    every.textContent = `Every how many ${EVERY[r]}?`
  }
  show()
  ask({
    title: t.id ? 'Change task' : 'New task', yes: t.id ? 'Save' : 'Add task',
    body: [field('Name', 'title', { value: t.title || '', required: true, maxLength: 100 }),
      field('What should I do, and what do you want to hear?', 'instructions', { rows: 5, value: t.instructions || '', required: true, maxLength: 8000 }),
      field(`First time (${state.zone})`, 'start', { type: 'datetime-local', value: t.start || nextTime('09:00'), required: true }),
      h('label', {}, 'How often', repeat), number, days],
    async work(f) { await send('task', { id: t.id, title: f.get('title'), instructions: f.get('instructions'), start: f.get('start'), repeat: f.get('repeat'), every: Number(f.get('every')) || 1, days: f.getAll('days') }) },
  })
}

function taskCard(t) {
  const open = opened.has(t.id)
  return h('.card', {},
    h('.row', {}, h('h3.grow', {}, t.title), h('span.quiet', {}, t.running ? 'Running now' : t.paused ? 'Paused' : t.over ? 'Finished' : `Next: ${t.next}`)),
    h('p.quiet', {}, t.when), h('p', {}, t.instructions.length > 240 ? `${t.instructions.slice(0, 240)}…` : t.instructions),
    state.questions.filter(q => q.task === t.title).map(questionCard),
    t.runs.length > 0 && h('details', { open, ontoggle() { this.open ? opened.add(t.id) : opened.delete(t.id) } }, h('summary', {}, 'What it did'),
      t.runs.map(r => h('.card', {}, h('p.quiet', {}, `${r.at}${r.outcome === 'NOTHING' ? ' · Nothing to tell you' : r.outcome === 'FAILED' ? " · Didn't finish" : ''} · ${r.tokens.toLocaleString()} tokens`), r.outcome !== 'NOTHING' && h('.said', { html: r.html })))),
    h('.row', {}, h('button', { onclick: act('task/run', { id: t.id }), disabled: t.running }, 'Run now'), h('button', { onclick: () => editTask(t) }, 'Change'),
      !t.over && h('button', { onclick: act('task/pause', { id: t.id, on: !t.paused }) }, t.paused ? 'Resume' : 'Pause'),
      h('button.danger', { onclick: confirm('Delete this task?', `"${t.title}" won't run again.`, 'Delete', 'task/delete', { id: t.id }) }, 'Delete')))
}
const opened = new Set()

const sameModel = (a, b) => a && b && a.provider === b.provider && a.model === b.model && (a.device || null) === (b.device || null)

/** Picks a model for something, or none, which is [usual]. */
function modelSelect(label, now, usual, what, id) {
  const listed = state.models.some(m => sameModel(m, now))
  return h('label', {}, label, h('select', { onchange(e) { act(what, { id, ...(state.models[e.target.value] || {}) })() } },
    h('option', { value: '', selected: !now }, usual), now && !listed && h('option', { value: '-', selected: true, disabled: true }, `${now.model} (not available now)`),
    state.models.map((m, i) => h('option', { value: i, selected: sameModel(m, now) }, `${m.model} (${m.from})`))))
}

function watchCard(w) {
  return h('.card', {},
    h('.row', {}, h('h3.grow', {}, w.title), h('span.quiet', {}, w.running ? 'Running now' : w.paused ? 'Paused' : w.next ? `Next: ${w.next}` : 'Finished')),
    h('p.quiet', {}, `${w.channel} · ${w.when}`), w.problem && h('p', {}, `Last time it didn't work. ${w.problem}`),
    state.questions.filter(q => q.task === w.title).map(questionCard),
    modelSelect('Model', w.model, `Follow the channel${w.usual ? ` (${w.usual})` : ''}`, 'watch/model', w.id),
    h('.row', {}, h('button', { onclick: act('watch/run', { id: w.id }), disabled: w.running }, 'Run now'), h('button', { onclick: act('watch/pause', { id: w.id, on: !w.paused }) }, w.paused ? 'Resume' : 'Pause')))
}

const tasksView = () => [
  h('.row', {}, h('p.quiet.grow', {}, "Things I do by myself, then message you about. I ask before I use a tool, unless you've said always. You can also just tell me in our chat."), h('button.main', { onclick: () => editTask() }, 'New task')),
  !state.room && h('.card', {}, h('p', {}, "We don't have a Matrix chat, so I've nowhere to send results and tasks are waiting."), h('.row', {}, h('button.main', { onclick: act('room') }, 'Start a chat with me'))),
  state.tasks.map(taskCard),
  state.watches.length > 0 && [h('h2', {}, 'From your channels'), h('p.quiet', {}, 'Watches you gave me in the Swarm app. I report in their channel and in our chat. Change or delete them in the app.'),
    h('.card', {}, state.watchModels.map(c => modelSelect(`Model for watches in ${c.name}`, c.model, `Follow its chat${c.usual ? ` (${c.usual})` : ''}`, 'watch/default', c.id))), state.watches.map(watchCard)],
  state.tasks.length === 0 && [h('h2', {}, 'Ideas'), IDEAS.map(i => h('.card', {}, h('.row', {}, h('h3.grow', {}, i.title), h('button', { onclick: () => editTask({ ...i, start: nextTime(i.at) }) }, 'Set up')), h('p.quiet', {}, i.instructions)))],
  h('p.quiet', {}, `Tasks have used ${state.spent.toLocaleString()} of today's ${state.limit.toLocaleString()} tokens. `, h('button.text', { onclick: limit }, 'Change limit')),
]

const limit = () => ask({ title: 'Daily limit for tasks and watches', body: field('Tokens a day', 'limit', { type: 'number', min: 0, value: state.limit }, 'When tasks reach this, they wait until tomorrow. Chatting isn\'t counted. Some providers don\'t say how much was used, and then this is an estimate.'), async work(f) { await send('settings', { limit: Number(f.get('limit')) }) } })

// Connections

function provider(p) {
  const presets = state.presets.providers
  const url = h('input', { name: 'url', value: p?.url || '', required: true, autocomplete: 'off', inputMode: 'url' })
  const name = h('input', { name: 'name', value: p?.name || '', required: true, autocomplete: 'off', maxLength: 60 })
  const hint = h('p.quiet', {})
  const pick = !p && h('label', {}, 'Which one', h('select', { onchange() { const x = presets[this.value]; url.value = x?.url || ''; name.value = x?.name || ''; hint.textContent = x?.hint || '' } }, h('option', { value: '' }, 'Custom: any OpenAI-compatible address'), presets.map((x, i) => !state.providers.some(p => p.url === x.url) && h('option', { value: i }, x.name))))
  let unlisted = false
  const form = ask({
    title: p ? 'Change provider' : 'Add a model provider', yes: 'Check and save',
    body: [pick, hint, h('label', {}, 'Name', name), h('label', {}, 'Address', url),
      field('API key', 'key', { type: 'password', autocomplete: 'new-password', placeholder: p?.key ? 'Saved. Leave empty to keep it.' : 'If it needs one' }),
      !state.homeNetwork && h('p.quiet', {}, 'Whoever runs this server hasn\'t allowed assistants to reach the home network. To use a model on your own computer, link it below instead.')],
    async work(f) { await send('provider', { id: p?.id, name: f.get('name'), url: f.get('url'), key: f.get('key') || (p ? undefined : ''), unlisted }) },
  })
  form.failed = e => { unlisted = !!e.unlisted }
}

function server(s, preset) {
  const id = preset?.id || s?.preset
  const x = state.presets.servers.find(p => p.id === id)
  const form = ask({
    title: s ? `Change ${s.name}` : x ? `Connect ${x.name}` : 'Add a tool server', yes: 'Connect',
    body: [x && h('p.quiet', {}, x.setup || x.about, x.help && [' ', h('a', { href: x.help, target: '_blank', rel: 'noreferrer' }, 'How to')]),
      field('Name', 'name', { value: s?.name || x?.name || '', required: true, maxLength: 60 }),
      field('Address', 'url', { value: s?.url || x?.url || '', required: true, placeholder: x?.example || 'https://example.com/mcp', inputMode: 'url' }),
      x?.access !== 'OPEN' && x?.access !== 'SIGN_IN' && field('Key or token', 'key', { type: 'password', autocomplete: 'new-password', placeholder: s?.key ? 'Saved. Leave empty to keep it.' : x ? '' : 'If it needs one' }),
      !s && h('p.quiet', {}, 'I ask before each use of its tools. Once it\'s connected, press Tools to change that for each one.')],
    work: f => connect('server', { id: s?.id, preset: preset?.id, name: f.get('name'), url: f.get('url'), key: f.get('key') || undefined }),
  })
  return form
}

const MAY = { ALLOW: 'Allow', AUTO: 'Auto', ASK: 'Ask me', OFF: 'Off' }

/** What a server offers, and what each tool may do, some of them, or all. Every change is saved at once. */
async function tools(id) {
  const s = { ...state.servers.find(x => x.id === id), ...await send('server/tools', { id }) }
  const problem = h('p.bad', { role: 'alert' }, s.problem && `I couldn't check for new tools. ${s.problem}`)
  const picks = []
  const select = (label, value, names, change) => h('select', { 'aria-label': label, async onchange() {
    problem.textContent = ''
    const may = this.value
    try { await send('server/permit', { id, may, tools: names }); change(may) } catch (e) { problem.textContent = e.message }
    show()
  } }, h('option', { value: '', hidden: true }, 'Mixed'), Object.entries(MAY).filter(([v]) => v !== 'AUTO' || s.known).map(([v, text]) => h('option', { value: v, selected: v === value }, text)))
  const now = Object.fromEntries(s.tools.map(t => [t.name, t.may]))
  const show = () => picks.forEach(([e, names]) => { const all = new Set(names.map(n => now[n])); e.value = all.size === 1 ? [...all][0] : '' })
  const row = (title, about, names, sent = names) => {
    const e = select(title, '', sent, may => names.forEach(n => { now[n] = may }))
    picks.push([e, names])
    return h('.row.tool', {}, h('.grow', {}, title, about && h('p.quiet', {}, about)), e)
  }
  const each = list => list.map(t => row(t.title, t.about, [t.name]))
  const names = list => list.map(t => t.name)
  const looks = s.tools.filter(t => t.reads), others = s.tools.filter(t => !t.reads)
  const SAYS = "That's what the service says about them. I can't check."
  dialog.replaceChildren(h('form', { method: 'dialog' }, h('h2', {}, s.name), problem,
    row(h('b', {}, `All ${s.tools.length} tools`), 'And those it adds later.', names(s.tools), null),
    h('p.quiet', {}, (s.known ? '"Auto" goes ahead with routine work and asks you about the rest. ' : '') + '"Allow" runs a tool without asking. "Off" hides it from me. Scheduled tasks and watches always ask, unless you\'ve said always for that one. A web page or file I read could trick me into misusing what\'s allowed.'),
    looks.length && others.length
      ? [row(h('b', {}, 'Only look things up'), SAYS, names(looks)), each(looks), row(h('b', {}, 'May change things'), 'Also those the service says nothing about.', names(others)), each(others)]
      : [others.length === 0 && h('p.quiet', {}, SAYS), each(s.tools)],
    h('.end', {}, h('button.main', {}, 'Done'))))
  show()
  if (!dialog.open) dialog.showModal()
}

const mayLine = s => [count(s.tools, 'tool'), s.may.ALLOW && `${s.may.ALLOW} allowed`, s.may.AUTO && `${s.may.AUTO} on auto`, s.may.ASK && `${s.may.ASK} ask first`, s.may.OFF && `${s.may.OFF} off`].filter(Boolean).join(', ')

const matrixIntro = () => ask({
  title: 'Use your Swarm settings and devices here?', yes: 'Sign in with Matrix',
  body: [h('p', {}, 'If you use the Swarm app with your Matrix account, your model providers, their keys and your tool servers can come from there.'),
    h('p', {}, h('b', {}, 'This lets your server open them. '), 'They\'re normally encrypted so that it can\'t. After you sign in and compare emoji on another device, this server holds the key to your synced Swarm settings, and whoever runs it could get at them. It isn\'t given your Matrix messages.'),
    h('p', {}, h('b', {}, 'It also links with your other devices by itself. '), 'Your Swarm chats, projects and memory then come here too, and this assistant can use the models and connections on those devices, but not their folders. You can hide a device, or turn this off, under Swarm app.'),
    h('p.quiet', {}, 'If you\'d rather not, add only what the assistant needs by hand.')],
  work: () => connect('matrix', {}),
})

const LOCK = {
  UNKNOWN: 'Connecting…', OPEN: 'Your settings are open here and stay in sync.',
  LOCKED: 'Your settings are still locked. Compare emoji with Nectar, Element or a Swarm app to open them.',
  REPLACED: 'Your account has a new recovery key. Enter it in a Swarm app, so new devices can open your settings.',
  NO_RECOVERY: 'Your account has no recovery key yet. Set one up in Nectar or Element first.',
}

function matrixCard() {
  if (!state.matrix) return h('.card', {}, h('h3', {}, 'Your settings from the Swarm app'), h('p.quiet', {}, 'Optional. Brings your providers, keys and tool servers from your Matrix account, so you don\'t set them up twice.'), h('.row', {}, h('button', { onclick: matrixIntro }, 'Sign in with Matrix')))
  const { check, verified, available, problem } = state.trust
  const button = (label, what, body, kind = 'button') => h(kind, { onclick: act(what, body) }, label)
  return h('.card', {}, h('h3', {}, state.matrix), h('p.quiet', {}, state.syncProblem || LOCK[state.lock]), problem && h('p.bad', {}, problem),
    verified && h('p.quiet', {}, '✓ Verified'),
    check && [
      check.step === 'WAITING' && h('p', {}, 'Open Nectar, Element or another Swarm where you\'re signed in, and accept the check there.'),
      check.step === 'ASKED' && [h('p', {}, `${check.device || 'Another device'} wants to check this one.`), h('.row', {}, button('Start', 'check/accept', {}, 'button.main'))],
      check.step === 'CONNECTING' && h('p.quiet', {}, 'Connecting to the other device…'),
      check.step === 'COMPARE' && [h('p', {}, `Does ${check.device || 'the other device'} show the same emoji, in the same order?`), h('.emoji', {}, check.emoji.map(e => h('span', {}, h('b', {}, e.symbol), e.name))),
        h('.row', {}, button('They match', 'check/confirm', {}, 'button.main'), button("They don't", 'check/leave', { different: true }, 'button.danger'))],
      check.step === 'CONFIRMING' && h('p.quiet', {}, 'Now confirm on the other device.'),
      check.step === 'FAILED' && h('p.bad', {}, check.problem || 'The check didn\'t work.'),
      check.step !== 'DONE' && h('.row', {}, button(check.step === 'FAILED' ? 'Close' : 'Cancel', 'check/leave', {}, 'button.text')),
    ],
    h('.row', {}, available && !verified && (!check || check.step === 'FAILED') && button('Compare emoji', 'check', {}, 'button.main'),
      h('button.danger', { onclick: confirm('Stop using your Matrix settings here?', 'What\'s set up here now stays. Changes you make in the Swarm app won\'t arrive any more.', 'Sign out', 'matrix/leave') }, 'Sign out')))
}

function qr(rows) {
  const ns = 'http://www.w3.org/2000/svg'
  const svg = document.createElementNS(ns, 'svg')
  svg.setAttribute('viewBox', `0 0 ${rows.length} ${rows.length}`)
  svg.setAttribute('class', 'qr')
  svg.setAttribute('role', 'img')
  svg.setAttribute('aria-label', 'Code to scan in the Swarm app')
  const path = document.createElementNS(ns, 'path')
  path.setAttribute('d', rows.flatMap((row, y) => [...row].map((c, x) => c === '1' ? `M${x} ${y}h1v1h-1z` : '')).join(''))
  svg.append(path)
  return svg
}

/** Their password manager, which hands out keys without the AI model seeing them. */
function vaultCard() {
  const v = state.vault
  if (!v) return []
  const help = h('a', { href: 'https://proton.me/support/pass-access-tokens', target: '_blank', rel: 'noreferrer' }, 'How to make one')
  return [
    h('h2', {}, 'Passwords'),
    h('.card', {}, h('h3', {}, v.name),
      h('p.quiet', {}, `Services can use a key that stays in ${v.name}: write where it is there instead of the key, like pass://Vault/Item/password. The AI model never sees it.`),
      v.count !== null && h('p', {}, `Connected. I can see ${v.count} ${v.count === 1 ? 'entry' : 'entries'}.`), v.note && h('p.quiet', {}, v.note),
      h('.row', {}, v.count !== null
        ? h('button.danger', { onclick: confirm(`Disconnect ${v.name}?`, 'Its access token is deleted from this server. Delete it in Proton Pass too, and it stops working everywhere.', 'Disconnect', 'vault/remove', {}) }, 'Disconnect')
        : h('button', { disabled: v.busy, onclick: () => ask({
          title: `Connect ${v.name}`, yes: 'Connect',
          body: [h('p', {}, 'You need a paid Proton plan. In Proton Pass on the web, make an access token for an AI agent. Give it a vault with only what I need, not your whole account. ', help),
            h('p', {}, h('b', {}, 'Use a token only for this server. '), 'It\'s encrypted on the disk, but while I\'m running, whoever has full control of the server could get at it, and at the vaults you give it.'),
            field('Access token', 'token', { type: 'password', autocomplete: 'off', required: true })],
          work: f => send('vault', { token: f.get('token') }).then(() => {}),
        }) }, v.busy ? 'Connecting…' : 'Connect'))),
  ]
}

function connectionsView() {
  const model = state.model
  const other = h('button.text', { onclick: () => ask({ title: 'Type a model\'s name', body: [h('label', {}, 'Provider', h('select', { name: 'provider' }, state.providers.map(p => h('option', { value: p.id }, p.name)))), field('Model', 'model', { required: true })], yes: 'Use it', async work(f) { await send('model', { provider: f.get('provider'), model: f.get('model') }) } }) }, 'Type a name instead')
  const listed = state.models.some(m => sameModel(m, model))
  return [
    h('h2', {}, 'Model'),
    state.providers.length || state.devices.length ? h('.card', {}, h('label', {}, 'I think with', h('select', { onchange(e) { const m = state.models[e.target.value]; if (m) act('model', m)() } },
      !listed && h('option', { value: '', selected: true }, model ? model.model : 'Pick a model'), state.models.map((m, i) => h('option', { value: i, selected: sameModel(m, model) }, `${m.model} (${m.from})`)))), h('.row', {}, other)) : h('p.quiet', {}, 'Add a provider and I can start.'),
    state.providers.map(p => h('.card', {}, h('.row', {}, h('h3.grow', {}, p.name), h('span.quiet', {}, count(p.models.length, 'model'))), h('p.quiet', {}, p.url + (p.on ? `, on ${p.on}` : '')),
      p.models.length > 0 && h('details', { open: opened.has(p.id), ontoggle() { this.open ? opened.add(p.id) : opened.delete(p.id) } }, h('summary', {}, p.hidden.length ? `Hide models (${p.hidden.length} hidden)` : 'Hide models'),
        h('.row', {}, h('button', { onclick: act('provider/hide', { id: p.id, on: false }) }, 'Show all'), h('button', { onclick: act('provider/hide', { id: p.id, on: true }) }, 'Hide all')),
        p.models.map(m => h('.row', {}, h('.grow', {}, m), toggle('Shown', !p.hidden.includes(m), on => send('provider/hide', { id: p.id, model: m, on: !on }))))),
      h('.row', {}, h('button', { onclick: () => provider(p) }, 'Change'), h('button', { onclick: act('provider/refresh', { id: p.id }) }, 'Refresh models'), h('button.danger', { onclick: confirm(`Remove ${p.name}?`, state.matrix ? 'It goes from all the devices that share your settings.' : 'Its key is deleted from this server.', 'Remove', 'provider/remove', { id: p.id }) }, 'Remove')))),
    h('.row', {}, h('button', { onclick: () => provider() }, 'Add a model provider')),

    h('h2', {}, 'Tools'),
    h('p.quiet', {}, 'Services I can look things up in or do things with, through MCP.'),
    state.servers.map(s => h('.card', {}, h('.row', {}, h('h3.grow', {}, s.name), toggle('On', s.on, on => send('server/switch', { id: s.id, on }))), h('p.quiet', {}, `${s.url} · ${mayLine(s)}`),
      h('.row', {}, s.tools > 0 && h('button', { onclick: async e => { const b = e.currentTarget; b.disabled = true; try { await tools(s.id) } catch (e) { tell(e.message) } finally { b.disabled = false } } }, 'Tools'), h('button', { onclick: () => server(s) }, 'Change'), s.signedIn && h('button', { onclick: async () => { try { await connect('server', { ...s, key: undefined, again: true }) && dialog.showModal() } catch (e) { tell(e.message) } } }, 'Sign in again'),
        h('button.danger', { onclick: confirm(`Disconnect ${s.name}?`, 'Its key or sign-in is deleted from this server.', 'Disconnect', 'server/remove', { id: s.id }) }, 'Disconnect')))),
    h('details', { open: state.servers.length === 0 || opened.has('presets'), ontoggle() { this.open ? opened.add('presets') : opened.delete('presets') } }, h('summary', {}, 'Connect a service'),
      state.presets.servers.filter(x => !state.servers.some(s => s.preset === x.id)).map(x => h('.row', { style: 'padding:.5rem 0' }, h('.grow', {}, h('h3', {}, x.name), h('p.quiet', {}, x.about)), h('button', { onclick: () => server(null, x) }, 'Connect'))),
      h('.row', {}, h('button', { onclick: () => server() }, 'Add another MCP server'))),

    vaultCard(),

    h('h2', {}, 'Swarm app'),
    h('p.quiet', {}, 'Link the Swarm app on your phone or PC. Our chat then shows up there too, your chats there can use what\'s connected here, and I can use models on your PC while it\'s on.'),
    state.matrix && h('.card', {}, toggle('Link my devices automatically', state.autoLink, on => send('device/auto', { on })), h('p.quiet', {}, 'Every Swarm that\'s verified in your Matrix account links here, with no code to scan.')),
    state.devices.map(d => h('.card', {}, h('.row', {}, h('h3.grow', {}, d.name), h('span.quiet', {}, d.reached === true ? 'Online' : d.reached === false ? "Can't reach it" : '')), toggle('Keep the same chats on both', d.chats, on => send('device/chats', { id: d.id, on })),
      h('.row', {}, d.listed ? h('button', { onclick: confirm(`Hide ${d.name}?`, 'It can\'t use this assistant any more, and I can\'t use its models. Your other devices stay linked with both, so chats can still reach it through them. You can show it again here.', 'Hide', 'device/remove', { id: d.id }) }, 'Hide')
        : h('button.danger', { onclick: confirm(`Unlink ${d.name}?`, 'It can\'t use this assistant any more, and I can\'t use its models.', 'Unlink', 'device/remove', { id: d.id }) }, 'Unlink')))),
    state.hidden.length > 0 && h('.card', {}, h('h3', {}, 'Hidden devices'), state.hidden.map(d => h('.row', {}, h('span.grow', {}, d.name), h('button', { onclick: act('device/show', { id: d.id }) }, 'Show')))),
    state.code ? h('.card', {}, h('p', {}, 'In the Swarm app, go to Settings, Link a device, and scan this or paste the code. It works once, for ten minutes. Only link devices that are yours: a linked device can do everything you can here.'), qr(state.qr), h('input', { value: state.code, readOnly: true, 'aria-label': 'Code', onfocus() { this.select() } }), h('.row', {}, h('button', { onclick: act('link/end') }, 'Cancel')))
      : h('.row', {}, h('button', { onclick: act('link') }, state.matrix ? 'Link with a code' : 'Link a device')),
    matrixCard(),
  ]
}

// Settings

const settingsView = () => [
  h('.card', {}, h('h3', {}, 'About you'), h('p', {}, state.instructions || h('span.quiet', {}, 'Nothing yet. Tell me what to know or how to answer, like "Answer in Australian English".')),
    h('.row', {}, h('button', { onclick: () => ask({ title: 'About you', body: field('What should I know, and how should I answer?', 'instructions', { rows: 8, value: state.instructions }), async work(f) { await send('settings', { instructions: f.get('instructions') }) } }) }, 'Change'))),
  h('.card', {}, h('h3', {}, 'Time zone'), h('p', {}, state.zone), h('.row', {}, h('button', { onclick: () => ask({ title: 'Time zone', body: h('label', {}, 'Where you are', h('select', { name: 'zone' }, Intl.supportedValuesOf('timeZone').map(z => h('option', { selected: z === state.zone }, z)))), async work(f) { await send('settings', { zone: f.get('zone') }) } }) }, 'Change'))),
  h('.card', {}, toggle('Let me do routine work without asking, like reading public websites and working on a branch of your repositories', state.routine, routine => send('settings', { routine })), toggle('Let me read web pages you or a task point me to', state.webPages, webPages => send('settings', { webPages }))),
  memoryCard(),
  h('.card', {}, h('h3', {}, 'What I may do without asking'), state.grants.length ? state.grants.map(g => h('.row', {}, h('p.grow', {}, g.title, h('br'), h('span.quiet', {}, [g.where, g.what].filter(Boolean).join(' · '))), h('button.danger', { onclick: act('grant/remove', { grant: g.grant }) }, 'Ask again'))) : h('p.quiet', {}, 'Nothing. When I ask to use a tool and you say always, it\'s listed here.')),
  lockCard(),
  h('.card', {}, h('h3', {}, 'Who can see this'), h('p.quiet', {}, `Your chat with ${state.bot} is end-to-end encrypted, so the Matrix server only has scrambled messages. I run on this server and have to open them, though. They, your keys and your tasks are encrypted on its disk, but while I'm running and unlocked, whoever has full control of the server could get at them. The AI provider you pick sees what I send it.`)),
  h('.row', {}, h('button', { onclick: async () => { await send('leave').catch(() => {}); signedOut() } }, 'Sign out of this page')),
]

// Who can open it

const encode = bytes => btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=/g, '')
const random = n => crypto.getRandomValues(new Uint8Array(n))
const LETTERS = '0123456789ABCDEFGHJKMNPQRSTVWXYZ'
const newCode = () => [...random(32)].map(b => LETTERS[b % 32]).join('')
const inFours = code => code.match(/.{4}/g).join('-')
/** However it was typed. */
const plainCode = text => text.toUpperCase().replace(/O/g, '0').replace(/[IL]/g, '1').replace(/[^0-9A-Z]/g, '')

/** What this browser has to unlock the assistant with. It never leaves here except to do that. */
const mine = {
  get place() { return `swarm key ${state.user}` },
  get() { try { return JSON.parse(localStorage.getItem(this.place)) } catch { return null } },
  /** Null if this browser isn't one of those that can. */
  get known() { const it = this.get(); return it && state.openers.some(o => o.id === it.id) ? it : null },
  check() {
    try { localStorage.setItem('swarm try', '1'); localStorage.removeItem('swarm try') } catch { throw new Error("This browser doesn't keep anything for this page, so it can't hold a key. Is it a private window?") }
  },
  set(id, secret) {
    localStorage.setItem(this.place, JSON.stringify({ id, secret }))
    navigator.storage?.persist?.().catch(() => {})
    draw()
  },
}

function browserName() {
  const ua = navigator.userAgent
  const find = all => all.find(([, test]) => test.test(ua))?.[0]
  const app = find([['Edge', /Edg/], ['Firefox', /Firefox|FxiOS/], ['Samsung Internet', /SamsungBrowser/], ['Opera', /OPR/], ['Chrome', /Chrome|CriOS/], ['Safari', /Safari/]]) || 'Browser'
  const on = find([['Android', /Android/], ['iPhone', /iPhone/], ['iPad', /iPad/], ['Windows', /Windows/], ['Mac', /Mac OS/], ['Linux', /Linux/]])
  return on ? `${app} on ${on}` : app
}

async function addThis(name = browserName()) {
  mine.check()
  const secret = encode(random(32))
  mine.set((await send('lock/add', { name, secret })).id, secret)
}

const codeBody = code => [
  h('p', {}, 'This is your recovery code. It opens your assistant if you lose your devices or clear your browser. Keep it in a password manager or on paper. It\'s only shown now.'),
  // All of it has to show, for those who write it down.
  h('textarea', { value: inFours(code), rows: 2, readOnly: true, 'aria-label': 'Recovery code', onfocus() { this.select() } }),
  h('label.switch', {}, h('input', { type: 'checkbox', required: true }), 'I\'ve saved it somewhere safe'),
]

function keepWithMe() {
  const code = newCode()
  ask({
    title: 'Lock it to this browser', yes: 'Lock it',
    body: [codeBody(code), field('What to call this browser', 'name', { value: browserName(), required: true, maxLength: 80 }),
      h('p.quiet', {}, 'If you lose every device and this code, nobody can get back what your assistant keeps. Backups of the server from before now still open with the old key. A phone or PC with Swarm can be added later, just by signing in there.')],
    async work(f) {
      mine.check()
      const secret = encode(random(32))
      mine.set((await send('lock/mine', { name: f.get('name'), secret, code })).id, secret)
    },
  })
}

const newRecovery = () => { const code = newCode(); ask({ title: 'New recovery code', yes: 'Use this one', body: [codeBody(code), h('p.quiet', {}, 'An old one stops working.')], work: async () => { await send('lock/code', { code }) } }) }

function lockedView() {
  if (state.changing) return [h('.empty', {}, h('h2', {}, 'One moment'), h('p', {}, 'Everything I keep for you is getting its new key.'))]
  const opener = mine.known
  const others = state.openers.filter(o => !['recovery', 'account', 'keeper'].includes(o.id)).map(o => o.name)
  const apps = state.openers.some(o => o.id === 'account')
  const written = state.openers.some(o => o.id === 'recovery')
  const problem = h('p.bad', { role: 'alert' })
  const go = async (event, id, secret, after) => {
    event.preventDefault()
    problem.textContent = ''
    const button = event.submitter || event.currentTarget
    button.disabled = true
    try {
      await send('lock/open', { id, secret })
      await after?.()
    } catch (e) { problem.textContent = e.message; tellLater = after && !problem.isConnected ? e.message : null } finally { button.disabled = false }
  }
  const code = h('form', { onsubmit(event) { const f = new FormData(this); go(event, 'recovery', plainCode(f.get('code')), f.get('stay') && (() => addThis())) } },
    field('Recovery code', 'code', { required: true, spellcheck: false, autocapitalize: 'characters' }),
    !opener && h('label.switch', {}, h('input', { type: 'checkbox', name: 'stay', checked: true }), 'Let this browser unlock it from now on'),
    h('.row', {}, h('button', { className: opener ? '' : 'main', type: 'submit' }, 'Unlock with the code')))
  return [h('.empty', {}, h('h2', {}, 'Your assistant is locked'),
    h('p', {}, 'The server restarted, and what I keep for you only opens with something of yours. Your tasks and my answers wait until then.'),
    apps && h('p', {}, 'Open Swarm on your phone or PC. It unlocks me by itself.'),
    opener ? h('button.main', { onclick: event => go(event, opener.id, opener.secret) }, 'Unlock')
      : others.length > 0 && h('p', {}, `This browser can't do that. These can: ${others.join(', ')}.`)),
  problem, written && (opener || apps ? h('details', {}, h('summary', {}, 'Use the recovery code instead'), code) : code)]
}
let tellLater = null

function lockCard() {
  if (state.keptHere) return h('.card', {}, h('h3', {}, 'What opens this'), h('p', {}, 'Nothing of yours yet. Someone with a copy of this server\'s disk could open what I keep for you.'),
    h('p.quiet', {}, 'Open Swarm on your phone or PC, signed in to this account, and it locks everything to your Matrix account by itself. Without the app, you can lock it to this browser.'),
    h('.row', {}, h('button', { onclick: keepWithMe }, 'Lock it to this browser')))
  const here = mine.known
  const own = state.openers.filter(o => o.id !== 'keeper')
  const note = { account: 'Your apps do it by themselves. Your Matrix recovery key gets you back in.' }
  return h('.card', {}, h('h3', {}, 'What opens this'), h('p.quiet', {}, 'What I keep for you is encrypted with a key that isn\'t on the server\'s disk. These open it:'),
    own.map(o => h('.row', {}, h('p.grow', {}, o.name, o.id === here?.id && ' (this one)', h('br'), h('span.quiet', {}, note[o.id] || `Since ${new Date(o.added).toLocaleDateString()}`)),
      o.id === 'recovery' ? h('button', { onclick: newRecovery }, 'Get a new one')
        : o.id !== 'account' && h('button.danger', { onclick: confirm(`Remove ${o.name}?`, 'It can\'t unlock your assistant after the next restart.', 'Remove', 'lock/remove', { id: o.id }) }, 'Remove'))),
    state.canBeAlone && toggle('Open by itself after a restart', state.alone, on => send('lock/alone', { on })),
    state.canBeAlone && h('p.quiet', {}, !state.alone ? 'After each restart I wait for one of the above.' : state.tpm ? 'Honeycomb holds the key in memory, and behind this machine\'s security chip (TPM) for when it was off. A disk in another machine stays closed. If the chip ever refuses, I wait for one of the above.' : 'Honeycomb holds the key in memory, so updates go by without you. This machine has no security chip (TPM) that Honeycomb can use, so after it was off I wait for one of the above.'),
    h('.row', {}, !here && h('button', { onclick: () => ask({ title: 'Let this browser unlock it', yes: 'Add', body: field('What to call it', 'name', { value: browserName(), required: true, maxLength: 80 }), work: async f => { await addThis(f.get('name')) } }) }, 'Add this browser'),
      !own.some(o => o.id === 'recovery') && h('button', { onclick: newRecovery }, 'Get a recovery code')))
}

// Drawing

const VIEWS = { tasks: tasksView, connections: connectionsView, settings: settingsView }
/** Those that keep what's typed in them while they're redrawn. Each gives its parts, and what draws them again. */
const PAGES = { chat: chatView, 'settings/memories': memoriesPage }
let update = null
/** What's shown instead of the tabs, if anything. */
let gate = null

function show(name) {
  page = name in PAGES || name in VIEWS ? name : 'chat'
  tab = page.split('/')[0]
  history.replaceState(null, '', `#${page}`)
  if (state.locked) return draw()
  const main = $('main')
  if (page in PAGES) {
    const [parts, draw] = PAGES[page]()
    main.replaceChildren(...parts)
    update = draw
  } else {
    update = () => {
      // Drawing over an open list would close it.
      if (main.contains(document.activeElement) && document.activeElement.tagName === 'SELECT') return
      const at = scrollY
      main.replaceChildren(...VIEWS[page]().flat(9).filter(Boolean))
      scrollTo(0, at)
    }
  }
  draw()
  if (page === 'chat') scrollTo(0, document.body.scrollHeight); else scrollTo(0, 0)
}

function draw() {
  if (!state) return
  $('who').textContent = state.user
  const [closed, view] = state.locked ? [`locked ${state.changing} ${JSON.stringify(state.openers)}`, lockedView] : [null]
  if (closed) {
    // Only when it's another one, or what's being typed would be gone.
    if (gate !== closed) $('main').replaceChildren(...view().flat(9).filter(Boolean))
    gate = closed
    $('tabs').replaceChildren()
    $('notices').replaceChildren()
    return
  }
  if (gate) {
    gate = null
    show(page)
    if (tellLater) tell(tellLater)
    tellLater = null
    return
  }
  $('tabs').replaceChildren(...Object.entries(TABS).map(([id, name]) => h('button', { 'aria-current': id === tab ? 'page' : null, onclick: () => show(id) }, name)))
  const waiting = state.questions.filter(q => q.task)
  $('notices').replaceChildren(...[
    state.problem && h('.notice', {}, h('p', {}, state.problem), h('button.text', { onclick: act('dismiss') }, 'OK')),
    state.signingIn && h('.notice', {}, h('p', {}, 'Waiting for you to finish signing in.'), h('button.text', { onclick: act('connect/cancel') }, 'Cancel')),
    waiting.length > 0 && tab !== 'tasks' && h('.notice', {}, h('p', {}, `${waiting.length === 1 ? 'A task is' : `${waiting.length} tasks are`} waiting for your answer.`), h('button.text', { onclick: () => show('tasks') }, 'See')),
  ].filter(Boolean))
  update?.()
}

let out = false
function signedOut(why) {
  out = true
  dialog.close()
  $('tabs').replaceChildren()
  $('notices').replaceChildren()
  $('who').textContent = ''
  const problem = h('p.bad', { role: 'alert' }, why)
  const ways = h('div', {}, h('p.quiet', {}, 'One moment.'))
  $('main').replaceChildren(h('.empty', {}, h('h2', {}, 'Sign in to Swarm'), h('p', {}, 'Use your Matrix account on this server.'), problem, ways))
  send('ways').then(way => ways.replaceChildren(...[
    way.sso && h('.row.middle', {}, h('button.main', { onclick: () => { location.href = way.sso } }, 'Sign in with Matrix')),
    way.password && h('form.card', {
      async onsubmit(event) {
        event.preventDefault()
        problem.textContent = ''
        event.submitter.disabled = true
        const f = new FormData(this)
        try { await send('signin', { user: f.get('user'), password: f.get('password') }); location.reload() } catch (e) { problem.textContent = e.message; event.target.querySelector('button').disabled = false }
      },
    }, field(`Name on ${way.server}`, 'user', { required: true, autocomplete: 'username', autocapitalize: 'none', spellcheck: false }), field('Password', 'password', { type: 'password', required: true, autocomplete: 'current-password' }),
    h('.row', {}, h('button', { className: way.sso ? '' : 'main', type: 'submit' }, 'Sign in'))),
    h('p.quiet', {}, 'Or write "settings" to your assistant in Matrix, and open the link it answers with.'),
  ].filter(Boolean))).catch(e => { ways.replaceChildren(); problem.textContent = e.message })
}

async function follow() {
  let wait = 1000
  while (!out) {
    try {
      const answer = await fetch(`api/state?since=${version}`)
      if (answer.status === 401) return signedOut()
      if (answer.status === 200) {
        state = await answer.json()
        version = state.version
        if (state.zoneGuessed && !state.locked) send('settings', { zone: Intl.DateTimeFormat().resolvedOptions().timeZone, guess: true }).catch(() => {})
        update ? draw() : show(page)
      } else if (answer.status !== 204) throw new Error()
      wait = 1000
    } catch {
      await new Promise(done => setTimeout(done, wait))
      wait = Math.min(wait * 2, 30000)
    }
  }
}

async function start() {
  const at = location.hash.slice(1)
  if (at.startsWith('t=')) {
    // Gone from the address bar and history before anything else can see it.
    history.replaceState(null, '', location.pathname)
    try { await send('enter', { ticket: at.slice(2) }) } catch (e) {
      const known = await fetch('api/state?since=').catch(() => null)
      if (!known?.ok) return signedOut(e.message)
    }
  } else if (at) page = at
  follow()
}
addEventListener('hashchange', () => { if (location.hash.startsWith('#t=')) location.reload(); else if (state) show(location.hash.slice(1)) })
start()
