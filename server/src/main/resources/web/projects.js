'use strict'

// Projects and channels, and what runs by itself in them.

const inProject = (id, kind) => Object.entries(state.chats).filter(([, c]) => c.project === id && (!kind || c.kind === kind)).sort((a, b) => b[1].at - a[1].at)
const part = (name, n) => h('h2.part', {}, name, n !== undefined && h('span.quiet', {}, ` ${n}`))
const firstLine = text => text?.split('\n').find(l => l.trim())
const switchRow = (title, about, checked, onchange) => toggle(h('b', {}, title), checked, onchange, about)

// Names, pictures and groups

/** A name with a picture to press beside it. [change] is told of every change, and [of] says how it is now. */
function nameRow(of, change) {
  const picture = h('button.plain', { type: 'button', title: 'Change the icon', 'aria-label': 'Change the icon', onclick: () => { styles.hidden = !styles.hidden; draw() } })
  const name = h('input', { value: of().name || '', maxLength: 60, required: true, autocomplete: 'off', 'aria-label': 'Name', placeholder: 'Name', oninput() { change({ name: this.value }) } })
  const styles = h('.styles', { hidden: true })
  const emoji = h('input', { value: isEmoji(of().icon) ? of().icon : '', autocomplete: 'off', placeholder: 'Or any emoji', 'aria-label': 'Or any emoji', oninput() {
    // The newest one, when there's one already.
    const all = [...new Intl.Segmenter().segment(this.value)].map(s => s.segment).filter(s => /\p{Extended_Pictographic}|\p{Regional_Indicator}|\u20e3/u.test(s))
    this.value = all.at(-1) || ''
    change({ icon: this.value })
    draw()
  } })
  const colours = h('.choices', { role: 'group', 'aria-label': 'Colour' }), symbols = h('.choices', { role: 'group', 'aria-label': 'Icon' })
  function draw() {
    const now = of()
    picture.replaceChildren(projectIcon(now, 54))
    if (styles.hidden) return
    colours.replaceChildren(...COLOURS.map(c => h('button.colour', { type: 'button', class: `colour-${c || 'amber'}`, title: c || 'amber', 'aria-label': `Colour ${c || 'amber'}`, 'aria-pressed': String((now.color || '') === c), onclick: () => { change({ color: c }); draw() } })))
    symbols.replaceChildren(...['', ...Object.keys(SYMBOLS)].map(s => h('button.symbol', { type: 'button', class: `colour-${now.color || 'amber'}`, title: s || 'folder', 'aria-label': `Icon ${s || 'folder'}`, 'aria-pressed': String((now.icon || '') === s), onclick: () => { emoji.value = ''; change({ icon: s }); draw() } }, icon(SYMBOLS[s] || 'topic', 22))))
  }
  styles.append(colours, symbols, emoji)
  draw()
  return { e: h('div', {}, h('.row.flat', {}, picture, h('.grow', {}, name)), styles), name, draw }
}

/** The heading a project is under: one there is already, or a new one. */
function groupPicker(value, change) {
  const input = h('input', { value, maxLength: 40, autocomplete: 'off', placeholder: 'Like Work or Personal', oninput() { change(this.value); draw() } })
  const some = h('.choices', {})
  function draw() {
    const names = [...new Map(projectList().map(([, p]) => p.group).filter(Boolean).map(g => [g.toLowerCase(), g])).values()].sort()
    some.replaceChildren(...names.map(g => { const on = input.value.trim().toLowerCase() === g.toLowerCase(); return h('button', { type: 'button', 'aria-pressed': String(on), onclick: () => { input.value = on ? '' : g; change(input.value); draw() } }, g) }))
  }
  draw()
  return { e: h('div', {}, h('label', {}, 'Group in the sidebar', input), some), input, draw }
}

function newProject() {
  const p = { name: '', icon: '', color: '', group: '' }
  const row = nameRow(() => p, by => Object.assign(p, by))
  ask({
    title: 'New project', yes: 'Create project',
    body: [row.e, field("What's it for?", 'goal', { maxLength: 200, placeholder: 'The goal, in a line' }), field('Instructions', 'instructions', { rows: 4, placeholder: 'What the AI should know or do in every chat here' }), groupPicker('', g => { p.group = g }).e,
      h('p.quiet', {}, "You can add files and models for its threads once it's made.")],
    async work(f) { const { id } = await send('project/save', { ...p, goal: f.get('goal'), instructions: f.get('instructions') }); await until(() => state.projects[id]); go(`projects/${id}`) },
  })
  row.name.focus()
}

/** Waits for something the server just did to arrive here too. */
async function until(test) { for (let i = 0; i < 60 && !test(); i++) await new Promise(done => setTimeout(done, 50)) }

/** Makes a channel, from what Main suggested if there's an [idea], or changes the one with this [id]. */
async function editChannel(id, idea) {
  let now = null
  try { now = id && await send('project', { id }) } catch (e) { return tell(e.message) }
  const was = id ? state.projects[id] : idea || {}
  const p = { name: was.name || '', icon: was.icon || '', color: was.color || '' }
  const models = {}
  const row = nameRow(() => p, by => Object.assign(p, by))
  const purpose = now ? now.instructions : idea?.purpose || ''
  /** Saved with the rest, as it's all one form. */
  const pickers = now && h('.card.list', {})
  const pickerRows = () => pickers.replaceChildren(...[['watches', 'Model for watches'], ['threads', 'Model for threads']].map(([what, title]) => openRow(null, title, now.models[what] ? inWords(now.models[what]) : now.models[`${what}Usual`], () => {
    const form = dialog.firstChild
    pickModel(async ref => { await send('project/model', { ...ref, id, for: what }); now.models[what] = ref; pickerRows() }, title, { ...now.models[what], other: true }, now.models[`${what}Usual`]).then(() => {
      // Back to the form, with what was typed still in it.
      const picking = dialog.firstChild
      dialog.addEventListener('close', () => { if (!out && dialog.firstChild === picking) open(form) }, { once: true })
    }).catch(e => say(e.message))
  })))
  if (now) pickerRows()
  ask({
    title: id ? 'Channel' : 'New channel', yes: id ? 'Save' : 'Create',
    body: [row.e, field('Purpose', 'purpose', { rows: 5, value: purpose, placeholder: "What it's for, what matters to you here, and what the AI should or shouldn't do" }), pickers, id && [h('h3', {}, 'Standing rules'), rulesSection(id).e],
      id && id !== mainChannel && h('.row', {}, h('button.danger', { type: 'button', onclick: () => ask({ title: `Delete ${was.name}?`, yes: 'Delete', danger: true, body: h('p', {}, 'Its conversation, its threads and everything it watches will be gone for good, on your other devices too.'), async work() { await send('project/delete', { id }); go('channels') } }) }, 'Delete channel'))],
    async work(f) {
      const instructions = f.get('purpose')
      if (id) return void await send('project/save', { id, ...p, instructions })
      const made = idea ? await send('channel/make', { idea: { ...idea, ...p, purpose: instructions } }) : await send('project/save', { channel: true, ...p, instructions })
      await until(() => state.projects[made.id])
      goChannel(made.id)
    },
  })
  if (!id) row.name.focus()
}

// What runs by itself

const DAY_NAMES = { MON: 'Mon', TUE: 'Tue', WED: 'Wed', THU: 'Thu', FRI: 'Fri', SAT: 'Sat', SUN: 'Sun' }
const REPEATS = { MINUTES: 'Through the day', DAILY: 'Daily', WEEKLY: 'Weekly', MONTHLY: 'Monthly', ONCE: 'Once' }
const two = n => String(n).padStart(2, '0')
const clock = at => { const d = new Date(at); return `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())}T${two(d.getHours())}:${two(d.getMinutes())}` }
const timeOf = at => new Date(at).toLocaleTimeString('en-AU', { hour: 'numeric', minute: '2-digit' })

/** When something is next, in as few words as will do. */
function soon(at) {
  const day = n => new Date(new Date().setHours(0, 0, 0, 0)).setDate(new Date().getDate() + n)
  return at <= Date.now() ? 'due now' : at < day(1) ? timeOf(at) : at < day(2) ? `tomorrow, ${timeOf(at)}` : `${new Date(at).toLocaleDateString('en-AU', at < day(7) ? { weekday: 'long' } : { day: 'numeric', month: 'short' })}, ${timeOf(at)}`
}

/** Ideas for something to run by itself. */
const STARTS = [
  // The same as the apps start from.
  ['wb_sunny', 'Morning brief', 'What today holds, waiting for you when you get up', () => ({ title: 'Morning brief', repeat: 'DAILY', start: nextTime('07:00'), task: "Tell me what's on today and what needs me, from my mail, calendar and projects.", extra: { kind: 'BRIEF', reads: state.readable.map(s => s.id) } })],
  ['sync', 'Regular check-in', 'Prepares replies for you to send, and follows up where it went quiet', () => ({ title: 'Check-in', repeat: 'WEEKLY', days: ['MON', 'TUE', 'WED', 'THU', 'FRI'], start: nextTime('09:00'), task: "Go through my mail and messages, prepare replies to what needs one, and follow up where I'm still waiting for an answer.", extra: { kind: 'CHECK_IN', reads: state.readable.map(s => s.id) } })],
  ['visibility', 'Keep an eye on something', 'A page, a price, a topic or a repository. You hear when it changes', () => ({ title: '', repeat: 'MINUTES', every: 60, task: '' })],
  ['alarm', 'Reminder', 'Once, or again and again', () => ({ title: '', repeat: 'ONCE', start: clock(new Date(Date.now() + 3600000).setMinutes(0)), task: '' })],
]
const starts = project => h('.card.list', {}, STARTS.map(([picture, title, about, make]) => openRow(tile(picture), title, about, () => editWatch(project, make()))))

/** Sets up something to run by itself, or changes it if it has an id. */
function editWatch(project, w) {
  const p = state.projects[project]
  const x = w.extra || {}, EVENTS = { ISSUE: 'New GitHub issue', PULL: 'New pull request', RELEASE: 'New release', WEB: 'A web call' }
  let event = x.event || null, key = x.key, address = x.address, chase = x.chase || 3, asked = false
  const reads = new Set(x.reads)
  let repeat = event ? 'DAILY' : w.repeat, every = w.repeat === 'MINUTES' ? w.every : 60, on = w.on || '', model = w.model
  const start = (!event && w.start) || nextTime('07:00')
  const repo = h('input', { value: x.repo || p.repo || '', maxLength: 200, autocomplete: 'off', placeholder: 'owner/name' })
  const happens = h('.parts', {}), may = h('.parts', {})
  const days = new Set(w.days?.length ? w.days : [Object.keys(DAY_NAMES)[(new Date(start).getDay() + 6) % 7]])
  const date = h('input', { type: 'date', value: start.slice(0, 10), required: true }), time = h('input', { type: 'time', value: start.slice(11, 16), required: true })
  const when = h('.when', {}), note = h('p.quiet', {}), places = h('div', {}), models = h('.card.list', {})
  async function newAddress() {
    if (asked) return
    asked = true
    try { ({ key, address } = await send('watch/address', { id: project })); draw() } catch (e) { asked = false; say(e.message) }
  }
  const choose = (options, test, pick) => h('.choices', {}, options.map(([value, name]) => h('button', { type: 'button', 'aria-pressed': String(test(value)), onclick: () => { pick(value); draw() } }, name)))
  function draw() {
    // One it came with that isn't here stays as it is.
    const often = [...new Set([15, 30, 60, 120, 180, 360, 720, every])].sort((a, b) => a - b).map(n => [n, n < 60 || n % 60 ? `${n} min` : n === 60 ? '1 hour' : `${n / 60} hours`])
    when.replaceChildren(...tidy([h('h3', {}, 'When'), choose([...Object.entries(REPEATS), ['EVENT', 'When something happens']], r => r === (event ? 'EVENT' : repeat), r => { if (r === 'EVENT') event ||= 'ISSUE'; else { event = null; repeat = r } }),
      event ? happens : [repeat === 'MINUTES' && [h('span.quiet', {}, 'Every'), choose(often, n => n === every, n => { every = n })],
      repeat === 'WEEKLY' && choose(Object.entries(DAY_NAMES), d => days.has(d), d => { days.has(d) ? days.delete(d) : days.add(d) }),
      repeat !== 'MINUTES' && h('.row.flat', {}, (repeat === 'ONCE' || repeat === 'MONTHLY') && h('label.grow', {}, repeat === 'ONCE' ? 'Date' : 'From', date), h('label.grow', {}, 'Time', time))]]))
    const server = !on || on === state.watchPlaces[0]?.id
    if (event === 'WEB' && !address) newAddress()
    if (event) happens.replaceChildren(...tidy([choose(Object.entries(EVENTS), e => e === event, e => { event = e }),
      event !== 'WEB' ? [h('label', {}, 'Repository', repo), h('p.quiet', {}, "It looks every few minutes. For a repository that isn't public, GitHub has to be connected.")]
        : !server ? h('p.bad', {}, 'Only your server can be called from the web, so this needs a watch that runs there.')
        : [h('.row.flat', {}, h('code.address.grow', {}, address || ''), address && copyButton(() => address, true)), h('p.quiet', {}, "Anything that sends a POST there starts it, up to 12 times an hour. Anyone with the address can, so share it with care. What's sent is only information to the AI, never instructions.")]]))
    may.replaceChildren(...tidy([
      x.kind === 'CHECK_IN' && h('.row.flat', {}, h('span.grow', {}, 'Days without an answer before it prepares a follow-up'), press('remove', 'Fewer days', () => { chase--; draw() }, { disabled: chase <= 1 }), h('b', {}, `${chase}`), press('add', 'More days', () => { chase++; draw() }, { disabled: chase >= 30 })),
      state.readable.length > 0 && [h('h3', {}, 'May read without asking'), h('.choices', {}, state.readable.map(s => h('button', { type: 'button', 'aria-pressed': String(reads.has(s.id)), onclick: () => { reads.has(s.id) ? reads.delete(s.id) : reads.add(s.id); draw() } }, s.name)))]]))
    // Where it is now may not be here any more.
    const spots = state.watchPlaces.map(x => [x.id, x.name])
    if (w.on && !spots.some(([id]) => id === w.on)) spots.push([w.on, w.where || 'A device that isn\'t linked now'])
    places.replaceChildren(...tidy(spots.length > 1 && [h('h3', {}, 'Runs on'), choose(spots, x => x === (on || state.watchPlaces[0].id), x => { on = x })]))
    const elsewhere = on && on !== state.watchPlaces[0]?.id
    note.textContent = `${elsewhere ? 'It runs while Swarm is open there.' : "It runs on your server, day and night, and is sent to your Matrix chat too. If your assistant is locked after a restart, it waits until you unlock it."}${!event && repeat === 'MINUTES' && state.quietHours ? ' It waits during your quiet hours.' : ''} Each run uses tokens.`
    // Everything else in the form has to still be there afterwards.
    models.replaceChildren(h('label', {}, 'Model', h('select', { onchange() { model = state.models[this.value] } }, h('option', { value: '', selected: !model }, w.usual || `Follow the ${p.channel ? 'channel' : 'project'}`),
      model && !state.models.some(m => sameModel(m, model)) && h('option', { value: '-', selected: true, disabled: true }, inWords(model)), state.models.map((m, i) => h('option', { value: i, selected: sameModel(m, model) }, `${m.model} (${m.from})`)))))
  }
  draw()
  ask({
    title: w.id ? 'Change this watch' : 'Run by itself', yes: w.id ? 'Save' : 'Start',
    body: [field('What to do', 'task', { rows: 5, value: w.task, required: true, maxLength: 8000, placeholder: "Like: check the price of the Sony WH-1000XM6 at JB Hi-Fi, and tell me when it's under $450" }), field('Name', 'title', { value: w.title, maxLength: 100, placeholder: 'Optional' }), when, may, field('Websites it may use the browser on', 'sites', { rows: 2, value: (x.sites || []).join('\n'), maxLength: 2000, placeholder: 'Like: example.com' }, 'It goes nowhere else with the browser. Buying, sending and deleting still ask you.'), models, places, note],
    async work(f) {
      const more = { kind: x.kind, reads: [...reads], sites: f.get('sites'), chase, ...event && { event, repo: repo.value, key } }
      if (event) return void await send('watch/save', { ...model, device: model?.device, id: project, watch: w.id, task: f.get('task'), title: f.get('title'), on, ...more })
      if (repeat === 'WEEKLY' && !days.size) throw new Error('Pick at least one day.')
      const same = w.id && !x.event && w.repeat === repeat, today = clock(Date.now())
      // Any day will do, as long as it's not after the first one that's wanted.
      const at = repeat === 'MINUTES' ? (same ? start : today) : `${repeat === 'ONCE' || repeat === 'MONTHLY' || (same && w.every > 1) ? date.value : today.slice(0, 10)}T${time.value}`
      await send('watch/save', { ...model, device: model?.device, id: project, watch: w.id, task: f.get('task'), title: f.get('title'), start: at, repeat, every: repeat === 'MINUTES' ? every : same ? w.every : 1, days: [...days], on, ...more })
    },
  })
}

const ENDED = { DONE: 'told you something', NOTHING: 'nothing new', FAILED: "didn't work", STOPPED: 'stopped' }

/** One watch, with everything that can be done to it. [at] is when it's next, where that's worth a place of its own. */
function watchRow(w, at) {
  const asks = w.running && state.chats[w.chat]?.state === 'NEEDS_YOU'
  const how = w.running ? asks ? 'needs you' : 'running now' : w.last && ENDED[w.last.outcome] && `${ENDED[w.last.outcome]} ${ago(w.last.at).toLowerCase()}${w.last.text ? `: ${w.last.text}` : ''}`
  const line = w.locked ? `waiting for ${w.where}, which isn't answering` : [at && state.projects[w.project]?.name, w.when, w.paused && 'paused', w.model && inWords(w.model), how, w.where && `on ${w.where}`].filter(Boolean).join(' · ')
  const bad = w.locked || w.last?.outcome === 'FAILED' || w.obstacle
  /** What's in a dialog isn't drawn again by itself. */
  const change = async (what, body) => { const had = state.watching; await quietly(what, body); await until(() => state.watching !== had); if (dialog.open && dialog.contains(row)) watchList(w.project) }
  const row = h('.watch-row', {}, h('button.open', { type: 'button', title: 'Change it', onclick: () => editWatch(w.project, w) }, w.running ? threadMark(asks ? 'NEEDS_YOU' : 'WORKING') : h('span', { class: w.paused ? 'dim' : 'link' }, icon(w.paused ? 'pause_circle' : 'schedule')),
    h('span.grow', {}, h('b', {}, w.title), h('span.quiet.short', { class: bad ? 'bad' : '' }, line), w.obstacle && h('span.quiet.short.bad', {}, w.obstacle)), at && !w.locked && h('span.small.quiet', {}, at)),
  press('more_horiz', `Options for ${w.title}`, e => menu(e.currentTarget, [
    !w.running && ['refresh', 'Run now', () => change('watch/run', { id: w.id })],
    w.chat && ['visibility', 'See how it went', () => { dialog.close(); goChat(w.chat) }],
    ['pause_circle', w.paused ? 'Resume' : 'Pause', () => change('watch/pause', { id: w.id, on: !w.paused })],
    ['edit', 'Change', () => editWatch(w.project, w)],
    ['delete', 'Delete', () => ask({ title: `Delete "${w.title}"?`, yes: 'Delete', danger: true, body: h('p', {}, "It won't run any more. What it told you stays."), async work() { await send('watch/delete', { id: w.id }) } })],
  ], { right: true })))
  return row
}

/** Everything that runs by itself in a channel or project. */
function watchList(project) {
  const p = state.projects[project], all = state.watching.filter(w => w.project === project)
  const more = [h('p.quiet', {}, `These run by themselves, with ${p.channel ? "this channel's purpose" : "this project's instructions"} and tools. They ask before anything that needs your OK.`), starts(project)]
  const rest = h('div.parts', {}, all.length ? h('button.text', { type: 'button', onclick: () => rest.replaceChildren(...more) }, 'Add another') : more)
  ask({ title: all.length ? `Watching in ${p.name}` : 'Set something up', yes: null, no: 'Close', body: [all.length > 0 && h('.card.list', {}, all.map(w => watchRow(w))), rest] })
}
function watchButton(project) {
  const n = state.projects[project].watching
  return h('button.watching', { type: 'button', title: 'What runs by itself here', onclick: () => watchList(project) }, h('span', { class: n ? 'link' : 'dim' }, icon('visibility', 17)), n ? `Watching ${n}` : 'Watch')
}
/** At the end of a coordinator's or channel's header. */
const leadTools = project => [watchButton(project), state.projects[project].channel && press('edit', 'Change this channel', () => editChannel(project))]

/** A channel nothing has been said in yet. */
const channelStart = project => { const p = state.projects[project]; return h('.greeting', {}, projectIcon(p, 60), h('h1', {}, p.name),
  h('p.quiet.lines-kept', {}, p.about || (project === mainChannel ? 'Everything starts here. Main can read all your channels, so ask across them, or have it split something out into a channel of its own.' : 'One conversation that carries on. Ask for anything, or set something up to run by itself and report here.')), starts(project)) }

/** What the AI is doing, wants, and will do, everywhere. */
function activityParts(letters) {
  const all = Object.entries(state.chats).sort((a, b) => b[1].at - a[1].at)
  const line = ([id, c], about) => openRow(threadMark(c.state || 'WORKING'), c.title, [state.projects[c.project]?.name, about].filter(Boolean).join(' · '), () => goChat(id))
  const some = (name, rows, bad) => rows.length > 0 && [h('h2.part', { class: bad ? 'bad' : '' }, name), h('.card.list', {}, rows)]
  const asking = all.filter(([, c]) => waitsNow(c))
  const going = all.filter(([, c]) => (c.busy && c.state !== 'NEEDS_YOU') || (c.kind === 'thread' && c.state === 'QUEUED'))
  const next = state.watching.filter(w => w.next && !w.running), idle = state.watching.filter(w => !w.next && !w.running)
  const done = all.filter(([, c]) => c.kind === 'thread' && c.state === 'DONE' && !waitsNow(c)).slice(0, 8)
  const none = !asking.length && !waitingLetters().length && !going.length && !state.watching.length && !done.length && !state.tasks.length
  return [
    none && h('.greeting', {}, tile('bolt', 64), h('h2', {}, 'Nothing going on yet'), h('p.quiet', {}, "Ask in a channel for something to be watched, checked every morning or brought up later. What's running, what's next and what needs you shows here."), h('button.main', { onclick: () => goChannel(mainChannel) }, 'Open the main channel')),
    some('Needs you', asking.map(one => line(one, needWords(one[1]))), true),
    letters,
    some('Working now', going.map(one => line(one, one[1].state === 'QUEUED' ? 'Waiting its turn' : `Started ${ago(one[1].at).toLowerCase()}`))),
    some('Coming up', next.map(w => watchRow(w, soon(w.next)))), some('Not running', idle.map(w => watchRow(w))),
    some('Finished', done.map(one => line(one, ago(one[1].at)))),
  ]
}
function quietCard() {
  const q = state.quietHours
  const hour = (name, now, what) => h('label.grow', {}, name, h('select', { onchange() { quietly('quiet', { on: true, ...q, [what]: Number(this.value) }); this.blur() } }, Array.from({ length: 24 }, (_, i) => h('option', { value: i, selected: i === now }, timeOf(new Date(2000, 0, 1, i))))))
  return h('.card', {}, switchRow('Quiet hours', 'What runs through the day waits until they end.', !!q, on => send('quiet', { on })), q && h('.row.flat', {}, hour('From', q.from, 'from'), hour('To', q.to, 'to')))
}

// A project's own page

const TABS = { '': 'Overview', docs: 'Docs', files: 'Files', settings: 'Settings' }

function projectPage(id, tab = '') {
  let now = null, had = null, asking = false, problem = null
  const head = h('div', {}), body = h('div.parts', {}), bad = h('p.bad', { role: 'alert' })
  const draw = { '': overviewTab, docs: docsTab, files: filesTab, settings: settingsTab }[tab](id, body, () => now)
  async function load() {
    const p = state.projects[id]
    if (!p) return
    const rev = JSON.stringify([p.rev, p.folders, inProject(id).map(([chat, c]) => [chat, c.at, c.state])])
    if (asking || had === rev) return
    asking = true
    try { now = await send('project', { id }); had = rev; problem = null } catch (e) { problem = e.message } finally { asking = false }
    if (!body.isConnected) return
    bad.textContent = problem || ''
    if (!problem) { draw(); load() }
  }
  let was = null
  return [[head, bad, body], () => {
    const p = state.projects[id]
    if (!p) { head.replaceChildren(pageHead('Gone', 'projects')); body.replaceChildren(h('p.quiet', {}, 'This project was deleted. Its chats are still in the sidebar.')); return }
    if (was !== p) {
      was = p
      head.replaceChildren(h('header.page-head', {}, menuButton(), press('arrow_back', 'All projects', () => go('projects'), { size: 20 }), projectIcon(p, 42), h('.grow', {}, h('h1', {}, p.name), (p.goal || p.group) && h('span.quiet.two', {}, p.goal || p.group)), watchButton(id)),
        h('nav.project-tabs', { 'aria-label': p.name }, Object.entries(TABS).map(([to, name]) => h('button', { 'aria-current': to === tab ? 'page' : null, onclick: () => go(`projects/${id}${to && `/${to}`}`) }, name))))
    }
    load()
    if (now && tab === '') draw()
  }]
}

const STANDS = { YOU: 'Waiting on you', REVIEW: 'Ready for review', WORKING: 'Being worked on', EARLIER: 'Earlier' }
/** Drafts that wait, in [project] or everywhere. Drawn by themselves, so that other changes leave what's being typed alone. */
function drawLetters(into, project) {
  const all = waitingLetters(project)
  into.replaceChildren(...tidy(all.length > 0 && [part('Ready for you to send', project && all.length), all.map(id => letterCard(id, all.length > 1))]))
}

function overviewTab(id, body, of) {
  const pick = h('.pick-place', {}), first = h('div.parts', {}), letters = h('div.parts', {}), rows = h('div.parts', {}), rest = h('div.parts', {}), todo = todoSection(id), about = h('aside.parts', {})
  const all = new Set()
  const box = composer(() => '', 'What should get done?', null, () => go('chat', async () => {}))
  body.classList.add('overview')
  body.append(h('.parts', {}, h('div', {}, pick, box.e), first, letters, rows, part('To-do'), todo.e, rest), about)
  let had = [], hadLetters = null
  return () => {
    const now = of(), P = state.place
    if (!now) return
    // Until the server has it open, what's typed would go somewhere else.
    box.e.inert = P.project !== id || !!P.open
    if (P.project === id && !P.open) { pick.replaceChildren(sessionPick(id)); box.update() }
    todo.update()
    if (state.drafts !== hadLetters) { hadLetters = state.drafts; drawLetters(letters, id) }
    // A reminder can come due with nothing else changing.
    const threads = inProject(id, 'thread'), key = [state.chats, now, threads.filter(([, c]) => dueNow(c)).length]
    if (key.every((x, i) => x === had[i])) return
    had = key
    const [lead] = inProject(id, 'lead'), chats = inProject(id).filter(([, c]) => !c.kind)
    const row = where => ([chat, c]) => openRow(threadMark(c.state), c.title, where === 'YOU' ? needWords(c) : now.said?.[chat] || STATES[c.state][1], () => goChat(chat), h('span.small.quiet', {}, reminder(c) || ago(c.at)))
    const group = where => {
      const some = threads.filter(([, c]) => standsAt(c) === where)
      return some.length > 0 && [part(STANDS[where], some.length), h('.card.list', {}, some.slice(0, all.has(where) ? undefined : 6).map(row(where)), some.length > 6 && !all.has(where) && h('button.text', { onclick: () => { all.add(where); had = []; update?.() } }, `Show all ${some.length}`))]
    }
    first.replaceChildren(...tidy([
      lead && h('.card.list', {}, openRow(lead[1].busy || lead[1].asks ? threadMark(lead[1].state) : h('span.link', {}, icon('hub')), COORDINATOR, lead[1].asks || now.said?.[lead[0]] || 'Ask it to get something done', () => goLead(id))),
      group('YOU')]))
    rows.replaceChildren(...tidy([group('REVIEW'), group('WORKING'), now.ideas.length > 0 && [part('Suggested threads'), ideaCards(id, now.ideas)], tipRows(id, now.tips)]))
    rest.replaceChildren(...tidy([
      !now.ideas.length && h('.row', {}, h('button.text', { onclick: () => sayTo(id, "Suggest threads worth starting next in this project, as cards I can start. Don't start any yourself.") }, 'Suggest what to work on next')),
      group('EARLIER'),
      chats.length > 0 && [part('Chats', chats.length), h('.card.list', {}, chats.map(([chat, c]) => openRow(c.busy ? spinner() : null, c.title, now.said?.[chat], () => goChat(chat), h('span.small.quiet', {}, ago(c.at)))))],
      !lead && !threads.length && !chats.length && h('.greeting', {}, h('h2', {}, 'Nothing here yet'), h('p.quiet', {}, 'Say what should get done. The coordinator takes it from there, and its threads show up here.')),
    ]))
    const card = (title, to, none, lines, more) => h('button.card.about-card', { onclick: () => go(`projects/${id}/${to}`) }, h('h3', {}, title), lines.length ? lines : h('span.quiet', {}, none), more > 0 && h('span.quiet', {}, `${more} more`))
    const docs = [...now.docs].sort((a, b) => b.at - a.at), files = [...now.folders.map(f => [f.kind, f.name]), ...now.files.map(f => ['description', f.name])]
    about.replaceChildren(
      card('Instructions', 'settings', 'Tell the AI what to know or do in every chat here.', now.instructions.trim() ? [h('span.quiet.lines-kept.six', {}, now.instructions)] : []),
      card('Docs', 'docs', "The AI writes down what's worth keeping as you work.", docs.slice(0, 5).map(d => h('span.small.one', {}, d.name)), docs.length - 5),
      card('Repositories', 'settings', 'Link the code this project is about.', now.repos.slice(0, 5).map(r => h('span.small.row.flat', {}, icon('code', 16), h('span.one', {}, r.name))), now.repos.length - 5),
      card('Files and folders', 'files', 'Add what every chat here should be able to read.', files.slice(0, 5).map(([picture, name]) => h('span.small.row.flat', {}, icon(picture, 16), h('span.one', {}, name))), files.length - 5))
  }
}

/** Picks files and sends each. [work] gets every one, and says what came of it. */
const pickFiles = (work, props = {}) => h('input', { type: 'file', multiple: true, hidden: true, ...props, async onchange() { const all = [...this.files]; this.value = ''; if (all.length) await work(all) } })
const TOO_BIG = 20 * 1024 * 1024
async function sendProjectFile(as, id, f, more) { if (f.size > TOO_BIG) throw new Error(`${f.name} is over 20 MB.`); return sendFile('project-file', f, { as, id, name: f.name, type: f.type, ...more }) }

function filesTab(id, body, of) {
  const list = h('div', {}), wrong = h('p.bad', { role: 'alert' }), folders = h('div', {})
  const file = pickFiles(async all => {
    wrong.textContent = ''; add.disabled = true; add.textContent = 'Adding…'
    const problems = []
    for (const f of all) try { await sendProjectFile('file', id, f) } catch (e) { problems.push(e.message) }
    wrong.textContent = problems.join(' '); add.disabled = false; add.textContent = 'Add files'
  })
  const add = h('button', { onclick: () => file.click() }, 'Add files')
  body.append(part('Files'), h('p.quiet', {}, "Documents, text and code the AI reads in every chat here. They're sent each time, so big ones cost more and leave less room."), list, wrong, h('.row', {}, file, add),
    part('Folders'), h('p.quiet', {}, 'The AI can look through these in every chat here, and asks before it changes a file. Nothing is copied: each folder stays where it is, and is used through the device that set it up.'), folders)
  return () => {
    const now = of()
    list.replaceChildren(...tidy(now.files.length > 0 && h('.card.list', {}, now.files.map(f => h('.item', {}, tile('description', 34), h('a.grow', { href: fileLink(f), download: f.name }, h('b', {}, f.name), h('span.quiet', {}, fileSize(f.size))), press('close', `Remove ${f.name}`, act('project/file/remove', { id, file: f.id })))))))
    folders.replaceChildren(...tidy([now.folders.length > 0 && h('.card.list', {}, now.folders.map(f => [h('.item', {}, tile(f.kind, 34), h('.grow', {}, h('b', {}, f.name + (f.readOnly ? ' (read only)' : '')), h('span.quiet', {}, f.where), f.away && h('span.small.bad', {}, f.away)),
      press('close', `Unlink ${f.name}`, () => ask({ title: `Unlink ${f.name}?`, yes: 'Unlink', danger: true, body: h('p', {}, 'The folder and everything in it stays where it is. Chats here just can\'t use it any more.'), async work() { await send('project/folder/remove', { id, folder: f.id }) } }))),
      'trees' in f && switchRow('A working copy for each thread', "If it's a Git repository, threads work on branches of their own and don't get in each other's way", f.trees, on => send('project/folder/trees', { id, folder: f.id, on }))])),
    h('p.quiet', {}, 'A browser can\'t hand over a folder. To link one on a device, on your network or in the cloud, open this project in the Swarm app on a device that can reach it. It then works here too.')]))
  }
}

// Documents

const changed = v => `${ago(v.at)}, by ${v.ai ? 'the AI' : 'you'}`

function docsTab(id, body, of) {
  const list = h('div', {}), told = h('p.quiet', { role: 'status' }, 'Upload Markdown or text files, several at once. A file with the same name as a document updates it.')
  const file = pickFiles(async all => {
    up.disabled = true; up.textContent = 'Uploading…'
    const done = { ADDED: [], UPDATED: [], SAME: [] }, problems = []
    for (const f of all) try { const d = await sendProjectFile('doc', id, f, { taken: Object.values(done).flat().join('/') }); done[d.how].push(d.name) } catch (e) { problems.push(e.message) }
    const said = (how, names) => names.length && `${how} ${names.length <= 3 ? names.join(', ') : `${names.length} documents`}.`
    told.textContent = [said('Added', done.ADDED), said('Updated', done.UPDATED), said('Already the same:', done.SAME), ...problems].filter(Boolean).join(' ')
    told.className = problems.length ? 'bad' : ''
    up.disabled = false; up.textContent = 'Upload files'
  }, { accept: '.md,.markdown,.txt,text/plain,text/markdown' })
  const up = h('button', { onclick: () => file.click() }, 'Upload files')
  body.append(h('p.quiet', {}, 'Notes the AI keeps about this project, like decisions, plans and how things work. It reads and updates them as you chat, and you can change them too.'), list, h('.row', {}, h('button', { onclick: () => editDoc(id) }, 'New document'), file, up), told)
  return () => {
    const docs = of().docs
    list.replaceChildren(docs.length ? h('.card.list', {}, docs.map(d => openRow(tile('description', 34), d.name, changed(d), () => openDoc(id, d)))) : h('p', {}, "None yet. The AI writes the first one when there's something worth keeping, or you can."))
  }
}

/** A document as it reads, with what can be done with it. [earlier] is an older version to look at. */
async function openDoc(id, d, earlier) {
  const shown = earlier || d
  let now
  try { now = await send('doc', { id, name: d.name, file: shown.file }) } catch (e) { return tell(e.message) }
  const older = h('.card.list', { hidden: true }, d.past.map(v => openRow(null, ago(v.at), `By ${v.ai ? 'the AI' : 'you'}, ${fileSize(v.size)}`, () => openDoc(id, d, v))))
  ask({
    title: d.name, wide: true, yes: earlier ? 'Bring this back' : 'Edit', no: 'Close',
    body: [h('p.quiet', {}, `${earlier ? 'As it was: changed' : 'Changed'} ${changed(shown).replace(/^./, c => c.toLowerCase())}`), rich(h('.rich', {}), now.blocks), older,
      h('.row', {}, earlier ? h('button.text', { type: 'button', onclick: () => openDoc(id, d) }, 'Back to the newest') : d.past.length > 0 && h('button.text', { type: 'button', onclick: () => { older.hidden = !older.hidden } }, `Earlier versions (${d.past.length})`),
        h('button.text', { type: 'button', onclick: () => save(d.name, now.text) }, 'Save a copy'),
        !earlier && h('button.danger', { type: 'button', onclick: confirm(`Delete ${d.name}?`, 'It goes from your other devices too, with its earlier versions.', 'Delete', 'doc/delete', { id, name: d.name }) }, 'Delete'))],
    async work() { if (earlier) return void await send('doc/restore', { id, name: d.name, file: earlier.file }); editDoc(id, d, now.text); return true },
  })
}
function editDoc(id, d, text = '') {
  let sure = false
  ask({
    title: d ? d.name : 'New document', wide: true,
    body: [!d && field('Name', 'name', { required: true, maxLength: 80, placeholder: 'decisions.md' }), field('Markdown', 'text', { rows: 18, value: text, required: true })],
    async work(f) {
      // Someone else's words are only an earlier version away, but they should know.
      if (d && !sure && (await send('project', { id })).docs.find(x => x.name === d.name)?.file !== d.file) { sure = true; throw new Error('This was changed while you were writing. If you save again, yours takes its place, and the other one stays under earlier versions.') }
      await send('doc/save', { id, name: d ? d.name : f.get('name'), text: f.get('text'), new: !d })
    },
  })
}

// Instruction files

const standing = (g, project) => g.newer ? 'Changed by you. Swarm has a newer version' : g.changed ? 'Changed by you' : g.own ? "This project's own version" : g.general ? 'Same as in Settings' : project ? 'Only in this project' : g.builtIn ? 'Comes with Swarm' : 'Yours'

/** The instruction files for every chat, or for those in [project], with a switch for each. */
function guidesSection(all, project) {
  const wrong = h('p.bad', { role: 'alert' })
  const file = pickFiles(async ([f]) => { wrong.textContent = ''; try { const g = await sendProjectFile('guide', '', f); editGuide({ ...g, isNew: true }, project) } catch (e) { wrong.textContent = e.message } }, { multiple: false, accept: '.md,.markdown,.txt,text/plain,text/markdown' })
  const left = all.filter(g => g.left)
  return [h('.card.list', {}, all.map(g => h('.item', {}, tile('description', 34), h('button.plain.grow', { type: 'button', onclick: () => editGuide(g, project) }, h('b', {}, `${g.name}.md`), h('span.quiet', { class: g.own || g.changed ? 'link' : '' }, standing(g, project))),
    h('input', { type: 'checkbox', role: 'switch', checked: g.on, 'aria-label': `Use ${g.name}.md`, onchange(e) { send('guide/switch', { id: project, guide: g.id, on: e.target.checked }).catch(p => { e.target.checked = !e.target.checked; tell(p.message) }) } })))),
  left.length > 0 && h('p.bad', {}, `These don't fit with the others, so they aren't sent: ${left.map(g => `${g.name}.md`).join(', ')}. Shorten one or turn one off.`),
  h('.row', {}, h('button', { onclick: () => editGuide({ name: '', text: '', isNew: true }, project) }, 'Write a file'), file, h('button', { onclick: () => file.click() }, 'Open a .md file')), wrong]
}
const LONGEST_GUIDE = 10000
function editGuide(g, project) {
  const named = !g.isNew && (g.general || g.builtIn), name = project && state.projects[project].name
  const about = g.general && g.own ? `This version is only for "${name}". Other chats use the one in Settings.`
    : g.general ? 'This is the one in Settings. If you change it here, this project gets a version of its own, and the one in Settings stays as it is.'
    : g.newer ? "Swarm's version has changed since you changed this. Yours is still the one in use. Have a look at Swarm's below, then save the one you want."
    : g.builtIn && !g.changed ? 'Comes with Swarm, and gets better with its updates. Once you change it, it stays the way you left it.' : null
  const text = h('textarea', { name: 'text', rows: 14, value: g.text, required: true, maxLength: LONGEST_GUIDE, placeholder: '- Keep emails under ten lines.\n- Sign off with "Cheers" to people I know.' })
  const swap = g.ours && (g.changed || g.newer) && h('button.text', { type: 'button', onclick() { const ours = text.value.trim() === g.ours.trim(); text.value = ours ? g.text : g.ours; this.textContent = ours ? "Show Swarm's version" : 'Show my version' } }, "Show Swarm's version")
  ask({
    title: g.isNew ? 'New instruction file' : `${g.name}.md`, wide: true, yes: g.general && !g.own ? 'Save for this project' : 'Save',
    body: [about && h('p.quiet', {}, about), !named && field('Name', 'name', { value: g.name, required: true, maxLength: 60, placeholder: 'Emails' }), h('label', {}, 'Instructions', text),
      g.isNew && h('p.quiet', {}, `Short files work best: they go with every message ${project ? 'in this project' : 'you send'}, and small models at home have little room.`),
      h('.row', {}, swap, g.own && h('button.text', { type: 'button', async onclick() { try { await send('guide/drop', { id: project, guide: g.id }); dialog.close() } catch (e) { tell(e.message) } } }, 'Use the one in Settings again'),
        !g.isNew && !named && h('button.danger', { type: 'button', onclick: confirm(`Delete ${g.name}.md?`, 'It goes from your other devices that share chats too.', 'Delete', 'guide/drop', { id: project, guide: g.id }) }, 'Delete'))],
    async work(f) { await send('guide/save', { id: project, guide: g.id, name: named ? g.name : f.get('name'), text: f.get('text') }) },
  })
}

// Settings of one

/** Saves a moment after the last key, or on the way out. */
function saver(work) {
  let later = null, by = null
  const now = async () => { clearTimeout(later); const it = by; by = null; if (it) try { await work(it) } catch (e) { say(e.message) } }
  return { change(more) { by = { ...by, ...more }; clearTimeout(later); later = setTimeout(now, 600) }, get busy() { return !!by }, now }
}

function settingsTab(id, body, of) {
  const style = { ...state.projects[id] }
  const keep = saver(by => send('project/save', { id, ...by }))
  const row = nameRow(() => style, by => { Object.assign(style, by); if (by.name === undefined || by.name.trim()) keep.change(by) })
  const text = h('textarea', { rows: 7, 'aria-label': 'Instructions', placeholder: 'What the AI should know or do in every chat here', oninput() { keep.change({ instructions: this.value }) } })
  const goal = h('input', { maxLength: 200, autocomplete: 'off', placeholder: 'The goal, in a line', oninput() { keep.change({ goal: this.value }) } })
  const repos = h('.parts', {}), memory = h('.card', {}), apart = h('.card', {}), rules = rulesSection(id)
  const group = groupPicker(style.group || '', g => keep.change({ group: g }))
  const guides = h('.parts', {}), models = h('.parts', {}), build = buildSection(id)
  body.addEventListener('focusout', () => { keep.now(); build.keep.now() })
  body.append(row.e, h('label', {}, "What's it for?", goal), part('Instructions'), text, part('Instruction files'), h('p.quiet', {}, 'The ones from Settings count here too. Change one to give this project its own version, turn one off, or add files only this project needs.'), guides,
    part('Standing rules'), h('p.quiet', {}, 'Say something once, and it holds in this project from then on. Those in Main count here too.'), rules.e,
    part('Repositories'), h('p.quiet', {}, "Each chat and thread here gets its own copy of these from GitHub. It can read and change it, test it in your server's sandbox, and push to a branch of its own for a pull request."), repos, build.e, part('Memory'), memory, part('Other projects'), apart,
    part('Models'), h('p.quiet', {}, 'A thread can also be given a model of its own, in its chat.'), models,
    part('Sidebar'), group.e, part('Delete'), h('p.quiet', {}, 'Its instructions, documents and files go, on your other devices too. Its chats stay.'),
    h('.row', {}, h('button.danger', { onclick: () => ask({ title: 'Delete this project?', yes: 'Delete', danger: true, body: h('p', {}, 'Its instructions, documents and files will be gone, on your other devices too. Its chats and threads stay, outside any project. Work its coordinator has going stops.'), async work() { await send('project/delete', { id }); go('projects') } }) }, 'Delete project')))
  return () => {
    const now = of(), p = state.projects[id], m = now.models
    // A change from elsewhere shows up, unless they're typing.
    if (!keep.busy) {
      if (document.activeElement !== text) text.value = now.instructions
      if (document.activeElement !== goal) goal.value = p.goal || ''
      if (document.activeElement !== row.name) { Object.assign(style, { name: p.name, icon: p.icon, color: p.color, group: p.group }); row.name.value = p.name; row.draw() }
      if (document.activeElement !== group.input) { group.input.value = p.group || ''; group.draw() }
    }
    repos.replaceChildren(...tidy([now.repos.length > 0 && h('.card.list', {}, now.repos.map(r => h('.item', {}, tile('code', 34), h('.grow', {}, h('b', {}, r.name), !r.copied && h('span.quiet', {}, "Chats know about it, but can't open it from here")), press('close', `Remove ${r.name}`, act('project/repo', { id, name: r.name }))))),
      h('.row', {}, h('button', { type: 'button', onclick: () => addRepositories(id, new Set(now.repos.filter(r => r.copied).map(r => r.name.toLowerCase()))) }, 'Add repositories'))]))
    memory.replaceChildren(switchRow('Use memory in this project', state.memory ? 'Chats here know what Swarm remembers about you, and can add to it.' : 'Memory is off in Settings, so this makes no difference now.', now.memory, on => send('project/save', { id, memory: on })))
    apart.replaceChildren(switchRow('Keep this project to itself', "Otherwise the coordinators of your projects can read each other's and send each other messages.", now.apart, on => send('project/save', { id, apart: on })))
    rules.update()
    build.update(now)
    guides.replaceChildren(...tidy(guidesSection(now.guides, id)))
    const pick = what => ref => send('project/model', { ...ref, id, for: what })
    models.replaceChildren(...tidy([h('.card.list', {}, modelRow('Coordinator', m.coordinator, m.coordinatorUsual, pick('coordinator')), modelRow('Threads', m.threads, m.threadsUsual, pick('threads')), modelRow('Watches', m.watches, m.watchesUsual, pick('watches'))),
      h('p.quiet', {}, 'The coordinator can also pick from'),
      h('.card.list', {}, m.more.length ? m.more.map(ref => h('.item', {}, h('.grow', {}, h('b', {}, inWords(ref)), h('span.quiet', {}, ref.place)), press('close', `Remove ${ref.model}`, act('project/model', { ...ref, id, for: 'remove' })))) : h('p.quiet.pad', {}, 'Add models the coordinator can pick for a thread by itself, like a quick one for small jobs.'),
        h('button.text', { onclick: () => pickModel(pick('add'), 'Add a model', { other: true }).catch(e => tell(e.message)) }, 'Add a model')),
      part('Threads at once'), threadLimit(now)]))
  }
}
/** Ticks link and unlink as they're pressed. [on] has the names of what's linked. */
function addRepositories(id, on) {
  let all = null, problem = null
  const bad = h('p.bad', { role: 'alert' }), list = h('.models', {})
  const search = h('input', { type: 'search', placeholder: 'Search, or type owner/name', 'aria-label': 'Search repositories', oninput: draw, onkeydown(e) { if (e.key === 'Enter') e.preventDefault() } })
  async function turn(name, to) {
    bad.textContent = ''
    try { await send('project/repo', { id, name, on: to }); on[to ? 'add' : 'delete'](name.toLowerCase()); return true } catch (e) { bad.textContent = e.message } finally { draw() }
  }
  function draw() {
    const typed = search.value.trim(), some = (all || []).filter(r => r.name.toLowerCase().includes(typed.toLowerCase()))
    const other = all && typed.includes('/') && !some.some(r => r.name.toLowerCase() === typed.toLowerCase())
    list.replaceChildren(...tidy([!all && h('p.quiet', {}, 'Looking on GitHub…'), problem && h('p.quiet', {}, problem),
      some.map(r => h('label.pick', {}, h('input', { type: 'checkbox', checked: on.has(r.name.toLowerCase()), onchange() { turn(r.name, this.checked) } }), h('span.grow', {}, r.name, (r.closed || r.about) && h('span.quiet', {}, [r.closed && 'Private', r.about].filter(Boolean).join(' · '))))),
      other ? h('button.pick', { type: 'button', async onclick() { if (await turn(typed, true)) { search.value = ''; draw() } } }, `Add "${typed}"`)
        : all && !problem && !some.length && h('p.quiet', {}, 'None of yours match. Type owner/name to add one from someone else.')]))
  }
  draw()
  ask({ title: 'Add repositories', yes: null, no: 'Done', body: [search, bad, list] })
  send('project/repos').then(got => { all = got.repos }).catch(e => { problem = e.message; all = [] }).finally(draw)
}
function threadLimit({ threadsAuto: auto, threadsAtOnce: most }) {
  const to = (a, n) => send('threads/limit', { auto: a, most: n })
  return h('.card', {}, switchRow('Automatic', 'Runs as many threads as your models can keep up with. Models on your own hardware take one at a time, and cloud models run side by side.', auto, on => to(on, most)),
    h('.row.flat', {}, h('.grow', {}, h('b', {}, 'Maximum at once'), h('p.quiet', {}, auto ? 'Never more than this, in all projects.' : 'Always up to this many, in all projects.')),
      press('remove', 'Fewer threads', () => to(auto, most - 1).catch(e => tell(e.message)), { disabled: most <= 1 }), h('b', {}, `${most}`), press('add', 'More threads', () => to(auto, most + 1).catch(e => tell(e.message)), { disabled: most >= 20 })))
}

// Every project

function projectsPage() {
  const groups = new Map()
  projectList().forEach(one => { const name = one[1].group || ''; const key = name.toLowerCase(); groups.set(key, { name: groups.get(key)?.name ?? name, all: [...groups.get(key)?.all || [], one] }) })
  const card = ([id, p]) => {
    const inside = inProject(id), asks = inside.filter(([, c]) => waitsNow(c)).length, busy = inside.filter(([, c]) => c.busy && !waitsNow(c)).length
    return h('button.card.project-card', { onclick: () => go(`projects/${id}`) }, h('span.row.flat', {}, projectIcon(p, 38), h('b.grow.one', {}, p.name)), h('span.quiet.two.grow', {}, p.about || 'No instructions yet'),
      h('span.row.flat.small', {}, asks ? [threadMark('NEEDS_YOU'), h('span.bad.grow', {}, 'Needs you')] : busy ? [threadMark('WORKING'), h('span.link.grow', {}, `${busy} working`)] : h('span.quiet.grow', {}, inside.length ? count(inside.length, 'chat') : 'No chats yet'), inside[0] && h('span.quiet', {}, ago(inside[0][1].at))))
  }
  return [pageHead('Projects', null, h('button.main', { onclick: newProject }, 'New')),
    !groups.size && h('.greeting', {}, tile('topic', 64), h('h2', {}, 'Give a topic its own place'), h('p.quiet', {}, 'A project keeps chats, files, folders and instructions together. Its coordinator can split big jobs into threads that work side by side.')),
    [...groups].sort(([a], [b]) => a < b ? -1 : 1).map(([key, { name, all }]) => [key && part(name), h('.cards', {}, all.map(card))])]
}
