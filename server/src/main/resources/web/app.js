'use strict'

// The page around everything else: where things are, and what the server says.

/** Everything on screen comes from this, which the server keeps up to date. */
let state = null

/** For things that may need a sign-in on someone else's page. */
async function connect(what, body) {
  const answer = await send(what, body)
  if (!answer.open) return
  dialog.replaceChildren(h('form', { method: 'dialog' }, h('h2', {}, 'Sign in to carry on'),
    h('p', {}, 'You need to sign in at ', h('b', {}, new URL(answer.open).host), '. It brings you back here when you\'re done.'),
    h('.end', {}, h('button.text', { type: 'button', onclick: () => { send('connect/cancel').catch(() => {}); dialog.close() } }, 'Cancel'), h('a.button.main', { href: answer.open }, 'Go there'))))
  return true
}

// News, in a notification while the person looks at something else

/** Browsers on phones only let a page do this that's installed like an app. */
const CAN_TELL = 'Notification' in window && !/Android|iPhone|iPad/.test(navigator.userAgent)
const tells = () => { try { return CAN_TELL && Notification.permission === 'granted' && localStorage.getItem('swarm tell') === '1' } catch { return false } }

async function tellHere(on) {
  if (on && await Notification.requestPermission() !== 'granted') { drawnPage = null; draw(); throw new Error('This browser doesn\'t let this page notify you. Allow it beside the address, then try again.') }
  try { localStorage.setItem('swarm tell', on ? '1' : '0') } catch { throw new Error("This browser doesn't keep anything for this page. Is it a private window?") }
}

/** Up to where this tab knows the news. The first time, all of it is old. */
let toldTo = null

function tellNews() {
  const all = Object.keys(state.news || {}).map(Number).sort((a, b) => a - b)
  const from = toldTo
  toldTo = Math.max(toldTo || 0, ...all)
  if (from === null || !tells()) return
  for (const id of all.filter(id => id > from)) {
    const n = state.news[id]
    if (document.hasFocus() && (!n.chat || n.chat === state.place.open)) continue
    try {
      // The same one in another tab takes its place, rather than being shown twice.
      const shown = new Notification(n.title, { body: n.text, icon: 'swarm.png', tag: `swarm ${id}`, requireInteraction: true })
      shown.onclick = () => { window.focus(); n.chat ? goChat(n.chat) : go('activity'); shown.close() }
    } catch { /* Not in this browser after all. */ }
  }
}

// Questions

function questionCard(q) {
  const say = answer => act('answer', { key: q.key, answer })
  return h('.card', {},
    h('p.quiet', {}, q.task ? `For your task "${q.task}", I'd like to use:` : "I'd like to use:"),
    h('h3', {}, q.title),
    q.arguments.length > 0 && h('dl.arguments', {}, q.arguments.map(([name, value]) => [h('dt', {}, name), h('dd', {}, value)])),
    q.form ? formView(q.form, (answer, filled) => send('answer', { key: q.key, answer, filled })) : h('.row', {}, h('button.main', { onclick: say('yes') }, q.once ? 'Yes' : 'Yes, once'), h('button', { onclick: say('no') }, 'No'), !q.once && h('button.text', { onclick: say('always') }, q.task ? 'Always for this task' : 'Always in our chat')))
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
      h('label', {}, 'How often', repeat), number, days,
      field('Websites it may use the browser on', 'sites', { rows: 2, value: (t.sites || []).join('\n'), maxLength: 2000, placeholder: 'Like: example.com' }, 'It goes nowhere else with the browser. Buying, sending and deleting still ask you.')],
    async work(f) { await send('task', { id: t.id, title: f.get('title'), instructions: f.get('instructions'), start: f.get('start'), repeat: f.get('repeat'), every: Number(f.get('every')) || 1, days: f.getAll('days'), sites: f.get('sites') }) },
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

const sameModel = (a, b) => a && b && a.provider === b.provider && a.model === b.model && (a.device || null) === (b.device || null)

const ACTIVITY = { '': "What's on", todo: 'To-do', rules: 'Rules' }
/** What's going on, the list shared with the AI, and what was said once to hold from then on. */
function activityPage(tab = '') {
  const body = h('.parts', {})
  const nav = h('nav.project-tabs', { 'aria-label': 'Activity' }, Object.entries(ACTIVITY).map(([to, name]) => h('button', { 'aria-current': to === tab ? 'page' : null, onclick: () => go(`activity${to && `/${to}`}`) }, name)))
  let draw
  if (tab === 'todo') { const list = todoSection(); body.append(list.e); draw = () => list.update() }
  else if (tab === 'rules') {
    const main = rulesSection(mainChannel), others = h('.parts', {})
    let had = null
    body.append(h('p.quiet', {}, 'Say something once, and it holds from then on, also for what runs by itself. These apply everywhere.'), main.e, others)
    draw = () => {
      main.update()
      if (had === state.rules) return
      had = state.rules
      others.replaceChildren(...tidy([...channelList(), ...projectList()].filter(([id]) => id !== mainChannel && rulesOf(id).length).map(([id, p]) => [part(`Only in ${p.name}`), rulesSection(id, false).e])))
    }
  } else {
    const letters = h('.parts', {})
    let had = {}, hadLetters = null
    draw = () => {
      if (hadLetters !== state.drafts) { hadLetters = state.drafts; drawLetters(letters) }
      // Most of what changes is in the chat that's open, which isn't here.
      if (body.firstChild && Object.keys({ ...had, ...state }).every(name => name === 'open' || name === 'place' || had[name] === state[name])) return
      // Drawing over an open list would close it, and what's typed has to stay.
      if (body.contains(document.activeElement) && ['SELECT', 'TEXTAREA', 'INPUT'].includes(document.activeElement.tagName)) return
      had = state
      const at = $('main').scrollTop
      body.replaceChildren(...tidy(tasksView(letters)))
      $('main').scrollTop = at
    }
  }
  draw()
  return [[pageHead('Activity'), nav, body], draw]
}

const tasksView = letters => [
  h('.card', {}, switchRow('Pause all background work', "Watches, tasks, threads and reading for memory wait until you turn this off. What you ask me yourself still gets an answer.", state.resting, on => send('resting', { on }))),
  activityParts(letters),
  h('h2.part', {}, 'Tasks'),
  h('.row', {}, h('p.quiet.grow', {}, "Things I do by myself, then message you about. I ask before I use a tool, unless you've said always. You can also just tell me in our chat."), h('button.main', { onclick: () => editTask() }, 'New task')),
  !state.room && h('.card', {}, h('p', {}, "We don't have a Matrix chat, so I've nowhere to send results and tasks are waiting."), h('.row', {}, h('button.main', { onclick: act('room') }, 'Start a chat with me'))),
  state.tasks.map(taskCard),
  state.tasks.length === 0 && [h('h2', {}, 'Ideas'), IDEAS.map(i => h('.card', {}, h('.row', {}, h('h3.grow', {}, i.title), h('button', { onclick: () => editTask({ ...i, start: nextTime(i.at) }) }, 'Set up')), h('p.quiet', {}, i.instructions)))],
  CAN_TELL && [h('h2.part', {}, 'Notifications'), h('.card', {}, switchRow('Tell me in this browser', 'While this page is open in a tab. Your phone and PC tell you by themselves in the Swarm app.', tells(), tellHere))],
  h('h2.part', {}, 'Limits'), quietCard(),
  h('p.quiet', {}, `Tasks and watches have used ${state.spent.toLocaleString()} of today's ${state.limit.toLocaleString()} tokens. `, h('button.text', { onclick: limit }, 'Change limit')),
]

const limit = () => ask({ title: 'Daily limit for tasks and watches', body: field('Tokens a day', 'limit', { type: 'number', min: 0, value: state.limit }, 'When tasks reach this, they wait until tomorrow. Chatting isn\'t counted. Some providers don\'t say how much was used, and then this is an estimate.'), async work(f) { await send('settings', { limit: Number(f.get('limit')) }) } })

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

// Where things are

const PLACES = { chat: ['Chat', 'chat_bubble_outline'], channels: ['Channels', 'tag'], activity: ['Activity', 'bolt'], projects: ['Projects', 'topic'], settings: ['Settings', 'settings'] }
/** What's on screen, as in the address after the #, like chat/<id> or settings/memories. */
let page = 'chat'
const section = () => page.split('/')[0].replace('lead', 'chat')

const narrow = matchMedia('(max-width: 52.5rem)')
const menuButton = () => press('menu', 'Chats', () => $('app').classList.contains('folded') && !narrow.matches ? fold(false) : drawer(true), { class: 'to-menu', size: 22 })
const drawer = on => $('app').classList.toggle('drawer', on)
const fold = on => { $('app').classList.toggle('folded', on); try { localStorage.setItem('swarm folded', on ? '1' : '') } catch { /* A private window. */ } }
$('scrim').addEventListener('click', () => drawer(false))
/** The top of a page of its own. */
const pageHead = (title, back, end) => h('header.page-head', {}, menuButton(), back && press('arrow_back', 'Back', () => go(back), { size: 20 }), h('h1.grow', {}, title), end)

/** The newest place they asked for. An answer about an older one comes too late. */
let going = 0
function go(to, work) {
  drawer(false)
  if (to !== page) history.pushState(null, '', `#${to}`)
  show(to, work)
}
/** What the server has to know about a place, if it wasn't got to by pressing something. */
const workFor = (kind, id) => kind === 'lead' ? () => here(state.projects[id]?.channel || id === mainChannel ? 'open/channel' : 'open/lead', { id }) : kind === 'chat' ? () => here(id ? 'open' : 'open/project', id ? { id } : {}) : kind === 'projects' && id ? () => here('open/project', { id }) : null

const byName = ([a, p], [b, q]) => (b === mainChannel) - (a === mainChannel) || (p.name.toLowerCase() < q.name.toLowerCase() ? -1 : 1)
const projectList = () => Object.entries(state.projects).filter(([, p]) => !p.channel).sort(byName)
const channelList = () => Object.entries(state.projects).filter(([, p]) => p.channel).sort(byName)

// The sidebar

const STAGES = { ACTIVE: 'Active', IDLE: 'Idle', ARCHIVE: 'Archive' }
const FEW = 8
/** Stages with every thread showing rather than the newest few. */
const full = new Set()
const isFolded = name => state.folded.includes(name.toLowerCase())

function byAge(chats) {
  const midnight = new Date().setHours(0, 0, 0, 0), day = 86400000
  const groups = { Today: [], Yesterday: [], 'Last 7 days': [], 'Last 30 days': [], Older: [] }
  chats.forEach(one => { const at = one[1].at; groups[at >= midnight ? 'Today' : at >= midnight - day ? 'Yesterday' : at >= midnight - 7 * day ? 'Last 7 days' : at >= midnight - 30 * day ? 'Last 30 days' : 'Older'].push(one) })
  return Object.entries(groups).filter(([, all]) => all.length)
}

function renameChat(id) {
  ask({ title: 'Rename chat', body: field('Name', 'title', { value: state.chats[id].title, required: true, maxLength: 200 }), async work(f) { await send('chat/rename', { id, title: f.get('title') }) } })
}
function moveChat(id) {
  const now = state.chats[id].project
  ask({ title: 'Move to a project', yes: 'Move', body: h('.choose', {}, [['', { name: 'No project' }], ...projectList()].map(([to, p]) => h('label.switch', {}, h('input', { type: 'radio', name: 'project', value: to, checked: to === (now || '') }), p.icon !== undefined && projectIcon(p, 24), h('span.grow', {}, p.name)))),
    async work(f) { await send('chat/move', { id, project: f.get('project') || undefined }) } })
}
/** When they want to come back to a thread, if that's still to come or it's time now. */
const reminder = c => !c.remindAt ? null : c.remindAt > Date.now() ? `Reminder ${new Date(c.remindAt).toLocaleDateString(undefined, { weekday: 'short', day: 'numeric', month: 'short' })}` : 'Time to come back to this'
function remindMe(id) {
  const morning = days => { const at = new Date(); at.setDate(at.getDate() + days); return at.setHours(9, 0, 0, 0) }
  ask({ title: 'Remind me about this', yes: null, body: [h('p', {}, "You're told at 9 in the morning, in your Matrix chat and on your devices with Swarm. Nothing in the thread changes until then."),
    h('.card.list', {}, [['Tomorrow', 1], ['In 3 days', 3], ['In a week', 7], ['In 2 weeks', 14], ['In 30 days', 30]].map(([name, days]) => openRow(null, name, null, () => { dialog.close(); quietly('chat/remind', { id, at: morning(days) }) })))] })
}
function chatMenu(button, id) {
  const c = state.chats[id], team = c.kind === 'thread' || c.kind === 'lead'
  menu(button, [
    ['edit', 'Rename', () => renameChat(id)],
    c.kind === 'thread' && c.stage !== 'ACTIVE' && ['save_alt', c.stage === 'ARCHIVE' ? 'Move to Idle' : 'Archive', () => quietly('chat/archive', { id, on: c.stage === 'IDLE' })],
    c.kind === 'thread' && ['alarm', 'Remind me', () => remindMe(id)],
    c.remindAt && ['close', 'Clear the reminder', () => quietly('chat/remind', { id })],
    !team && projectList().length > 0 && ['topic', 'Move to a project', () => moveChat(id)],
    ['delete', 'Delete', confirm('Delete this chat?', `"${c.title}" will be gone for good, here and on your other devices.`, 'Delete', 'chat/delete', { id })],
  ], { right: true })
}

function chatRow(id, { snippet, message, mark, icon: within } = {}) {
  const c = state.chats[id], on = section() === 'chat' && state.place.open === id
  return h('.side-row', { class: on ? 'on' : '' }, h('button.side-open', { type: 'button', 'aria-current': on ? 'page' : null, title: c.title, onclick: () => goChat(id, message) }, mark, h('span.grow', {}, h('span.one', {}, c.title), snippet && h('span.quiet.two', {}, snippet)), within && state.projects[c.project] && projectIcon(state.projects[c.project], 18), !mark && c.busy && spinner()),
    press('more_horiz', `Options for ${c.title}`, e => chatMenu(e.currentTarget, id), { class: 'dots' }))
}

const sideRow = (picture, title, on, onclick, { end, class: kind = '' } = {}) => h('.side-row', { class: `${kind} ${on ? 'on' : ''}` }, h('button.side-open', { type: 'button', 'aria-current': on ? 'page' : null, onclick }, h('span.side-icon', {}, picture), h('span.one.grow', {}, title)), end)
const folder = (shut, label, onclick) => press(shut ? 'chevron_right' : 'keyboard_arrow_down', label, onclick)

/** What's going on in some chats, if anything: whether one needs the person, or only that they're busy. */
const stir = chats => { const busy = chats.filter(c => c.busy); return chats.some(c => c.state === 'NEEDS_YOU') ? threadMark('NEEDS_YOU') : busy.length ? threadMark('WORKING') : null }
function channelMark(id) {
  const all = Object.values(state.chats).filter(c => c.project === id)
  return all.some(c => c.state === 'NEEDS_YOU') ? threadMark('NEEDS_YOU') : state.projects[id].unread ? badge(state.projects[id].unread) : stir(all)
}

function sideList() {
  const all = Object.entries(state.chats).sort((a, b) => b[1].at - a[1].at)
  const open = section() === 'chat' ? state.place.open : null, P = state.place
  const threads = new Map(), inside = new Map()
  all.forEach(([id, c]) => { if (!c.project) return; inside.set(c.project, [...inside.get(c.project) || [], c]); if (c.kind === 'thread') threads.set(c.project, [...threads.get(c.project) || [], [id, c]]) })
  const fold = (name, on) => quietly('fold', { name, on })
  // All of them: one that's done with its work is still somewhere.
  const threadsOf = (project, kind) => Object.entries(STAGES).map(([stage, words]) => {
    const some = (threads.get(project) || []).filter(([, c]) => c.stage === stage).sort((a, b) => (b[1].state === 'NEEDS_YOU') - (a[1].state === 'NEEDS_YOU'))
    if (!some.length) return false
    const key = ` ${stage.toLowerCase()} ${project}`, shown = isFolded(key) === (stage === 'ARCHIVE')
    const few = stage === 'ACTIVE' || full.has(key) ? some : some.filter(([id], i) => i < FEW || id === open)
    return h('.stage', { class: kind }, h('button.stage-head', { type: 'button', 'aria-expanded': String(shown), onclick: () => fold(key, stage === 'ARCHIVE' ? !shown : shown) }, icon(shown ? 'keyboard_arrow_down' : 'chevron_right', 18), h('span.grow', {}, words), h('span', {}, `${some.length}`)),
      shown && few.map(([id, c]) => chatRow(id, { mark: threadMark(c.state), snippet: reminder(c) })), shown && few.length < some.length && h('button.text', { onclick: () => { full.add(key); drawSide(true) } }, `Show all ${some.length}`))
  })
  const now = section(), shownProject = now === 'projects' ? page.split('/')[1] : null
  const within = now === 'chat' ? state.chats[open]?.project || (!open && P.project) : shownProject
  const channels = channelList(), shutMain = isFolded(mainChannel)
  const groups = new Map()
  projectList().forEach(one => { const name = one[1].group || ''; const key = name.toLowerCase(); groups.set(key, { name: groups.get(key)?.name ?? name, all: [...groups.get(key)?.all || [], one] }) })
  const projectRow = ([id, p]) => {
    const has = threads.has(id), shut = isFolded(` project ${id}`), lead = Object.entries(state.chats).find(([, c]) => c.kind === 'lead' && c.project === id)
    return [sideRow(projectIcon(p, 26), p.name, shownProject === id, () => go(`projects/${id}`), { class: 'project', end: [stir(inside.get(id) || []), has && folder(shut, `${shut ? 'Show' : 'Hide'} what's in ${p.name}`, () => fold(` project ${id}`, !shut))] }),
      // With nothing under it yet, the coordinator only shows while they're there.
      (has ? !shut : id === within) && [sideRow(lead?.[1].busy ? threadMark(lead[1].state) : icon('hub', 18), COORDINATOR, now === 'chat' && (lead ? open === lead[0] : P.meeting && P.project === id), () => goLead(id), { class: 'inside' }), threadsOf(id, '')]]
  }
  return tidy([
    sideRow(h('span.new', {}, icon('add', 16)), 'New session', now === 'chat' && !open && !P.meeting && !P.project, () => goNew()),
    sideRow(icon('bolt'), 'Activity', now === 'activity', () => go('activity'), { end: (all.some(([, c]) => waitsNow(c)) || waitingLetters().length > 0 || state.questions.some(q => q.task)) && threadMark('NEEDS_YOU') }),
    sideRow(icon('tag'), 'Channels', now === 'channels', () => go('channels'), { end: press('add', 'New channel', () => editChannel()) }),
    // The others sit under Main. Closed, only those with something going on show.
    channels.filter(([id]) => id === mainChannel || !shutMain || id === state.chats[open]?.project || channelMark(id)).map(([id, c]) => {
      const main = id === mainChannel
      return [sideRow(projectIcon(c, 22), c.name, state.chats[open]?.project === id && state.chats[open].kind === 'lead', () => goChannel(id), { class: main ? 'inside' : 'under', end: [channelMark(id), main && channels.length > 1 && folder(shutMain, `${shutMain ? 'Show' : 'Hide'} the channels under Main`, () => fold(mainChannel, !shutMain))] }), threadsOf(id, main ? 'deep' : 'deeper')]
    }),
    sideRow(icon('topic'), 'Projects', now === 'projects' && !shownProject, () => go('projects'), { end: press('add', 'New project', () => newProject()) }),
    [...groups].sort(([a], [b]) => a < b ? -1 : 1).map(([key, { name, all }]) => {
      if (!key) return all.map(projectRow)
      const shut = isFolded(key)
      return [h('.side-row.group', {}, h('button.side-open', { type: 'button', 'aria-expanded': String(!shut), onclick: () => fold(name, !shut) }, icon(shut ? 'chevron_right' : 'keyboard_arrow_down', 18), h('span.one.grow', {}, name), shut && [stir(all.flatMap(([id]) => inside.get(id) || [])), h('span', {}, `${all.length}`)]),
        press('more_horiz', `Options for ${name}`, e => menu(e.currentTarget, [['edit', 'Rename', () => ask({ title: 'Rename group', body: field('Name', 'to', { value: name, required: true, maxLength: 40 }), async work(f) { await send('group/rename', { name, to: f.get('to') }) } })], ['topic', 'Ungroup', () => quietly('group/rename', { name })]], { right: true }), { class: 'dots' })),
        !shut && all.map(projectRow)]
    }),
    byAge(all.filter(([, c]) => !['thread', 'lead', 'watch'].includes(c.kind))).map(([age, some]) => [h('h2.side-head', {}, age), some.map(([id]) => chatRow(id, { icon: true }))]),
  ])
}

const side = (() => {
  let found = null, asked = 0, later = null, had = []
  const search = h('input', { type: 'search', placeholder: 'Search chats', 'aria-label': 'Search chats', oninput() { clearTimeout(later); later = setTimeout(look, 200); if (!this.value.trim()) { found = null; draw(true) } } })
  const list = h('.side-list', {}), foot = h('div', {})
  async function look() {
    const text = search.value.trim(), mine = ++asked
    if (!text) return
    try { const answer = await send('search', { text }); if (mine === asked && search.value.trim()) { found = answer.found; draw(true) } } catch (e) { say(e.message) }
  }
  function draw(force) {
    const now = [state.chats, state.projects, state.folded, state.place, state.questions, state.devices, page]
    if (!force && now.every((x, i) => x === had[i])) return
    had = now
    const at = list.scrollTop
    list.replaceChildren(...found ? found.filter(f => state.chats[f.id]).map(f => chatRow(f.id, { snippet: f.snippet, message: f.message, icon: true })) : sideList())
    if (found && !list.firstChild) list.append(h('p.quiet.nothing', {}, 'Nothing found'))
    list.scrollTop = at
    const there = state.devices.filter(d => d.reached).length
    foot.replaceChildren(sideRow(icon('settings'), 'Settings', section() === 'settings', () => go('settings'), { end: state.devices.length > 0 && h('span.linked', { class: there ? 'online' : '' }, there ? count(there, 'device') : 'None online') }))
  }
  $('side').append(h('.side-top', {}, mark(28), h('b.grow', {}, 'Swarm'), press('menu_open', 'Hide the sidebar', () => narrow.matches ? drawer(false) : fold(true), { size: 20 })), search, list, foot)
  return draw
})()
const drawSide = force => side(force)

// Pages

function channelsPage() {
  const last = id => state.projects[id].said || state.projects[id].about
  return [pageHead('Channels', null, h('button.main', { onclick: () => editChannel() }, 'New')),
    h('p.quiet', {}, 'A channel is one conversation that carries on, about one part of your life or work. The AI can keep an eye on things for it and write to you there first. Every channel sits under Main, which can read them all, so ask there when something spans a few.'),
    h('.card.list', {}, channelList().map(([id, c]) => h('div', { class: id === mainChannel ? '' : 'branch' }, openRow(projectIcon(c, id === mainChannel ? 38 : 32), c.name, last(id), () => goChannel(id), channelMark(id)))))]
}
const VIEWS = { channels: channelsPage, projects: projectsPage }
/** Those that keep what's typed in them while they're redrawn. Each gives its parts, and what draws them again. */
const PAGES = { chat: chatPage, activity: () => activityPage(), 'activity/todo': () => activityPage('todo'), 'activity/rules': () => activityPage('rules') }
let update = null
/** What's shown instead of everything, if anything. */
let gate = null
/** Which of them is on screen now. */
let drawnPage = null

function show(name, work) {
  const [kind, id] = name.split('/')
  const chatting = kind === 'chat' || kind === 'lead'
  page = chatting || name in PAGES || name in VIEWS || (kind === 'projects' && id) || (kind === 'settings' && (!id || id in SETTINGS || id === 'memories')) ? name : 'chat'
  if (!state || state.locked) return draw()
  const mine = ++going
  const act = work || workFor(kind, id)
  if (act) {
    act().catch(e => { if (mine === going) say(e.message) }).finally(() => { if (mine === going) { going = 0; draw() } })
  } else going = 0
  put()
  draw()
}

/** Puts the page itself on screen, if it isn't there already. */
function put() {
  const key = section() === 'chat' ? 'chat' : page
  if (drawnPage === key) return
  drawnPage = key
  const main = $('main')
  main.replaceChildren()
  main.className = key === 'chat' ? 'chatting' : 'page'
  const [kind, id, tab] = key.split('/'), project = kind === 'projects' && id
  if (key in PAGES || project || kind === 'settings') {
    const [parts, draw] = project ? projectPage(id, tab in TABS ? tab : '') : kind === 'settings' ? settingsPage(id) : PAGES[key]()
    if ((project && !tab) || kind === 'settings') main.classList.add('wide')
    main.replaceChildren(...parts)
    update = draw
  } else {
    const view = VIEWS[key]
    let had = {}
    update = () => {
      // Most of what changes is in the chat that's open, which isn't on these.
      const names = Object.keys({ ...had, ...state }).filter(name => name !== 'open' && name !== 'place')
      if (main.firstChild && names.every(name => had[name] === state[name])) return
      // Drawing over an open list would close it.
      if (main.contains(document.activeElement) && document.activeElement.tagName === 'SELECT') return
      had = state
      const at = main.scrollTop
      main.replaceChildren(...tidy([view()]))
      main.scrollTop = at
    }
  }
  main.scrollTop = 0
}

/** Nothing but what's in the middle, for who isn't in yet. */
function bare() {
  $('app').classList.add('bare')
  $('tabs').replaceChildren()
  $('notices').replaceChildren()
  $('main').className = 'page'
  drawnPage = null
}

function draw() {
  if (!state) return
  if (state.locked) {
    const closed = `locked ${state.changing} ${JSON.stringify(state.openers)}`
    // Only when it's another one, or what's being typed would be gone.
    if (gate !== closed) { bare(); $('main').replaceChildren(...tidy(lockedView())) }
    gate = closed
    return
  }
  if (gate || !drawnPage) {
    gate = null
    $('app').classList.remove('bare')
    if (!drawnPage) put()
    if (tellLater) tell(tellLater)
    tellLater = null
  }
  // A chat can also be opened by what's said in the new one, or be gone.
  if (section() === 'chat' && !going) {
    const now = state.place.open ? `chat/${state.place.open}` : state.place.meeting ? `lead/${state.place.project}` : 'chat'
    if (now !== page) { page = now; history.replaceState(null, '', `#${page}`) }
  }
  wear(state.theme)
  document.title = section() === 'chat' && state.place.open ? `${state.chats[state.place.open]?.title} - Swarm` : `${PLACES[section()][0]} - Swarm`
  drawSide()
  tellNews()
  const tab = section(), chatting = tab === 'chat' && (state.place.open || state.place.meeting)
  // Out of the way of a chat.
  $('tabs').hidden = !!chatting
  $('tabs').replaceChildren(...Object.entries(PLACES).map(([id, [name, picture]]) => h('button', { 'aria-current': id === tab ? 'page' : null, onclick: () => id === 'chat' ? goNew() : go(id) }, h('span', {}, icon(picture, 21)), name)))
  const waiting = state.questions.filter(q => q.task)
  $('notices').replaceChildren(...tidy([
    state.problem && h('.notice', {}, h('p', {}, state.problem), h('button.text', { onclick: act('dismiss') }, 'OK')),
    state.resting && h('.notice', {}, h('p', {}, 'Background work is paused.'), h('button.text', { onclick: act('resting', { on: false }) }, 'Carry on')),
    state.signingIn && h('.notice', {}, h('p', {}, 'Waiting for you to finish signing in.'), h('button.text', { onclick: act('connect/cancel') }, 'Cancel')),
    waiting.length > 0 && tab !== 'activity' && h('.notice', {}, h('p', {}, `${waiting.length === 1 ? 'A task is' : `${waiting.length} tasks are`} waiting for your answer.`), h('button.text', { onclick: () => go('activity') }, 'See')),
  ]))
  update?.()
  browserShown?.()
}
narrow.addEventListener('change', () => { if (state && !state.locked && section() === 'settings') { drawnPage = null; draw() } })

function signedOut(why) {
  out = true
  // Nothing of theirs may come back on screen.
  state = null
  listening?.abort()
  document.querySelectorAll('dialog[open]').forEach(d => d.close())
  dialog.replaceChildren()
  document.querySelectorAll('dialog:not(#dialog)').forEach(d => d.remove())
  browserShown = null
  screens.clear()
  ;[$('side'), $('tabs'), $('notices'), $('said'), menuBox].forEach(e => e.replaceChildren())
  document.title = 'Swarm'
  bare()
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

// What the server says

/** How much of what it sends this tab has. */
let times = 0
/** Something on the way holds answers back until they're complete, so each has to be asked for. */
let held = false
let build = null
/** Ends the connection that's open now. */
let listening = null

function take(news) {
  if (out) return
  // Something got lost on the way. Asking with a number that's wrong gets everything again.
  if (!news.first && news.n !== times + 1) { times = 0; throw new Error() }
  times = news.n
  state = patched(news.first ? null : state, news.is)
  build ||= news.build
  if (state.zoneGuessed && !state.locked) send('settings', { zone: Intl.DateTimeFormat().resolvedOptions().timeZone, guess: true }).catch(() => {})
  // Whatever goes wrong here, asking the server again won't help.
  try { draw() } catch (e) { console.error(e) }
  // The server has a newer page than this one. Not while they're in the middle of something.
  if (news.build !== build && !dialog.open && !unsavedCode() && ![...drafts.values()].some(d => d.text || d.files.length)) location.reload()
}

async function listen() {
  const [kind, id] = page.split('/')
  const at = state?.place ? { chat: state.place.open, project: state.place.project } : { chat: kind === 'chat' ? id : null }
  const asked = new URLSearchParams(Object.entries({ id: live, n: times, ...at }).filter(([, v]) => v != null))
  if (held) asked.set('once', '1')
  const stop = listening = new AbortController()
  let patience
  const wait = ms => { clearTimeout(patience); patience = setTimeout(() => stop.abort(), ms) }
  wait(held ? 40000 : 8000)
  let heard = false
  try {
    const answer = await fetch(`api/live?${asked}`, { signal: stop.signal })
    if (answer.status === 401) return signedOut()
    if (!answer.ok) throw new Error()
    if (held) { if (answer.status === 200) take(await answer.json()); return }
    const reader = answer.body.pipeThrough(new TextDecoderStream()).getReader()
    let text = ''
    while (true) {
      const { value, done } = await reader.read()
      if (done) return
      heard = true
      // It says something at least every ten seconds.
      wait(25000)
      text += value
      const parts = text.split('\n\n')
      text = parts.pop()
      parts.filter(p => p.startsWith('data: ')).forEach(p => take(JSON.parse(p.slice(6))))
    }
  } catch (e) {
    if (stop.signal.aborted && !heard && !held) held = true
    throw e
  } finally {
    clearTimeout(patience)
    stop.abort()
  }
}

async function follow() {
  let wait = 500, failed = 0
  while (!out) {
    try { await listen(); wait = 500; failed = 0 } catch {
      // The old connection may still be held on to.
      if (++failed > 2) { newLive(); times = 0 }
      await new Promise(done => setTimeout(done, wait))
      wait = Math.min(wait * 2, 30000)
    }
  }
}

async function start() {
  try { if (localStorage.getItem('swarm folded')) fold(true) } catch { /* A private window. */ }
  const at = location.hash.slice(1)
  if (at.startsWith('t=')) {
    // Gone from the address bar and history before anything else can see it.
    history.replaceState(null, '', location.pathname)
    try { await send('enter', { ticket: at.slice(2) }) } catch (e) {
      const known = await fetch('api/state?since=').catch(() => null)
      if (!known?.ok) return signedOut(e.message)
    }
  } else if (at) page = { connections: 'settings/tools', 'settings/connections': 'settings/tools', tasks: 'activity' }[at] || at
  const first = page
  if (!(section() in PLACES)) page = 'chat'
  follow()
  // The server has to be told which project this tab looks at.
  if (/^(lead|projects)\//.test(first)) { while (!state?.place) await new Promise(done => setTimeout(done, 50)); show(first) }
}
addEventListener('popstate', () => { if (location.hash.startsWith('#t=')) location.reload(); else if (state) show(location.hash.slice(1) || 'chat') })
start()
