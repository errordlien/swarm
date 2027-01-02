'use strict'

// What the AI puts in front of the person, and what they share with it: questions
// to tap an answer to, drafts to send, standing rules, suggested threads and the
// to-do list.

const dueNow = c => !!c.remindAt && c.remindAt <= Date.now() && !['WORKING', 'QUEUED'].includes(c.state)
/** Whether a chat waits for the person, and why. */
const waitsNow = c => !!c.waits || dueNow(c)
const needWords = c => c.asks || (dueNow(c) ? reminder(c) : { FAILED: "It didn't work", STOPPED: 'It stopped before it was done' }[c.state] || 'Waiting for your OK')
/** Where a thread stands for the person. */
const standsAt = c => dueNow(c) ? 'YOU' : c.standing || 'EARLIER'

/** Says something to the AI that looks after a project or channel. */
const sayTo = (project, text) => go(`lead/${project}`, async () => { await here(state.projects[project].channel ? 'open/channel' : 'open/lead', { id: project }); await here('say', { text }) })

/** The card for a call that has one, or false. */
function deskCard(c, chat) {
  if (c.draft && state.drafts[c.draft]) return letterCard(c.draft)
  if (c.rule) return ruleCard(c.rule, chat)
  if (c.ideas) return ideaCards(state.chats[chat]?.project, c.ideas)
  return false
}
/** What such a card shows that can change, so it's drawn again when it does. */
const deskNow = (c, threads = state.chats) => [c.draft && state.drafts[c.draft], c.rule && state.rules[c.rule.id], c.ideas?.map(i => threads[i.id] && [threads[i.id].title, threads[i.id].state])]

/** Choices to tap. What's picked goes out as the person's message, so they can also just type something else. */
function askCard(q, answer, titled) {
  const said = answer === undefined ? null : new Set(answer.split('\n').map(l => l.trim()))
  const picked = new Set()
  const go = q.several && h('button.main', { disabled: true, onclick: () => tell_(q.choices.filter(c => picked.has(c)).join('\n')) }, 'Send')
  const tell_ = text => quietly('say', { text }, here)
  const number = i => h('span.number-tile', {}, `${i + 1}`)
  return h('.card.list.ask', { role: 'group', 'aria-label': q.text }, titled && h('h3.pad', {}, q.text), q.choices.map((c, i) => said
    ? h('.choice', { class: said.has(c) ? '' : 'dim' }, said.has(c) ? h('span.link', {}, icon('check_circle', 20, 'Your answer')) : number(i), h('span.grow', {}, c))
    : q.several ? h('label.choice', {}, h('input', { type: 'checkbox', onchange() { this.checked ? picked.add(c) : picked.delete(c); go.disabled = !picked.size } }), h('span.grow', {}, c))
    : h('button.choice', { type: 'button', onclick: act('say', { text: c }, here) }, number(i), h('span.grow', {}, c))),
  !said && h('.row.flat.ask-foot', {}, h('span.quiet.grow', {}, 'Or answer in your own words below.'), go))
}

// Drafts

/** What was changed in one and not sent yet, and which are open, kept while they're drawn again. */
const letterEdits = new Map(), letterOpen = new Map()
const waitingLetters = project => Object.entries(state.drafts).filter(([, d]) => (d.waits || d.state === 'SEND' || d.state === 'SENDING') && (!project || d.project === project)).sort((a, b) => a[1].at - b[1].at).map(([id]) => id)

/** Something the AI prepared, to check, change and send. */
function letterCard(id, folded) {
  const d = state.drafts[id], waits = !!d.waits
  const how = { OPEN: d.service ? `Ready to send with ${d.service}` : "For a service that isn't connected any more", SEND: 'Sending…', SENDING: 'Sending…', SENT: 'Sent', SKIPPED: 'Not sent', FAILED: "It didn't go out" }[d.state]
  const inside = h('.letter-in', {})
  const isOpen = () => letterOpen.get(id) ?? (waits && !folded)
  const head = h('button.letter-head', { type: 'button', onclick: () => { letterOpen.set(id, !isOpen()); show() } }, tile('drafts', 34), h('span.grow', {}, h('b', {}, d.title), h('span.quiet', { class: d.state === 'FAILED' ? 'bad' : '' }, how)))
  const edits = () => { if (!letterEdits.has(id)) letterEdits.set(id, {}); return letterEdits.get(id) }
  async function send_() {
    const given = Object.fromEntries(d.waits.fields.map(([name, , value]) => [name, value]))
    await send('draft/send', { id: d.project, draft: id, fields: Object.fromEntries(Object.entries(edits()).filter(([name, value]) => name in given && given[name] !== value)) })
    letterEdits.delete(id)
  }
  function fill(t) {
    inside.replaceChildren(...tidy([t.why && h('p.quiet', {}, t.why), t.reach && h('p.quiet.lines-kept', {}, `When it was written: ${t.reach}`), d.note && h('p.bad', {}, d.note),
      t.fields.map(([name, label, value]) => {
        const now = waits ? edits()[name] ?? value : value
        return h('label', {}, label, h('textarea.letter', { rows: value.length > 80 || value.includes('\n') ? Math.min(14, Math.max(5, value.split('\n').length + 1)) : 1, value: now, readOnly: !waits, oninput() { edits()[name] = this.value } }))
      }),
      t.fixed.map(([name, value]) => h('div', {}, h('span.quiet', {}, name), h('p.small.lines-kept', {}, value))),
      waits && h('.row', {}, h('button.main', { disabled: !d.service, onclick: e => act('draft/send', null, send_)(e) }, d.state === 'FAILED' ? 'Send again' : 'Send'), h('button.text', { onclick: act('draft/skip', { id: d.project, draft: id }) }, "Don't send"))]))
  }
  function show() {
    const on = isOpen()
    head.setAttribute('aria-expanded', String(on))
    inside.hidden = !on
    if (!on || inside.firstChild) return
    if (waits) return fill(d.waits)
    inside.append(spinner('Loading'))
    send('draft', { id: d.project, draft: id }).then(fill, e => inside.replaceChildren(h('p.bad', {}, e.message)))
  }
  show()
  return h('.card.letter-card', {}, head, inside)
}

// Threads worth starting

const ideaCards = (project, ideas) => h('.card.list', {}, ideas.map(i => {
  const thread = state.chats[i.id]
  if (thread) return openRow(threadMark(thread.state), thread.title, STATES[thread.state][1], () => goChat(i.id))
  const task = h('span.quiet.short', {}, i.task)
  return h('.item', {}, h('button.plain.grow.idea', { type: 'button', title: 'Show all of it', onclick: () => task.classList.toggle('short') }, h('b', {}, i.title), task), h('button', { onclick: act('idea/start', { id: project, idea: i.id }) }, 'Start'))
}))

// The to-do list

const inDays = add => { const d = new Date(); d.setDate(d.getDate() + add); return clock(d).slice(0, 10) }
function dueWords(due) {
  const words = new Date(`${due}T12:00`).toLocaleDateString('en-AU', { weekday: 'short', day: 'numeric', month: 'short' })
  return due === inDays(0) ? 'today' : due === inDays(1) ? 'tomorrow' : due === inDays(-1) ? 'was due yesterday' : due < inDays(0) ? `was due ${words}` : words
}

function editTodo(t) {
  const due = h('input', { name: 'due', type: 'date', value: t.due || '' })
  ask({ title: 'To-do', body: [field('What to do', 'text', { value: t.text, required: true, maxLength: 300 }), field('Notes', 'notes', { rows: 4, value: t.notes || '', maxLength: 4000, placeholder: 'What you or the AI should know to do it' }), h('label', {}, 'Due', due),
    h('.choices', {}, [['No date', ''], ['Today', inDays(0)], ['Tomorrow', inDays(1)], ['In a week', inDays(7)]].map(([name, day]) => h('button', { type: 'button', onclick: () => { due.value = day } }, name))), t.ai && h('p.quiet', {}, 'The AI added this.')],
  async work(f) { await send('todo/save', { id: t.project, todo: t.id, text: f.get('text'), notes: f.get('notes'), due: f.get('due') }) } })
}

function todoRow(t, placed) {
  const done = t.state === 'DONE', late = t.state === 'OPEN' && t.due && t.due < inDays(0)
  const to = s => () => quietly('todo/state', { id: t.project, todo: t.id, state: s })
  const remove = () => quietly('todo/remove', { id: t.project, todo: t.id })
  const about = [placed && state.projects[t.project]?.name, !done && t.due && dueWords(t.due), firstLine(t.notes)].filter(Boolean).join(' · ')
  return h('.item.todo', {}, t.state === 'SUGGESTED' ? h('span.link.todo-mark', {}, icon('lightbulb', 20)) : press(done ? 'check_circle' : 'radio_button_unchecked', done ? 'Not done after all' : 'Done', to(done ? 'OPEN' : 'DONE'), { size: 22 }),
    h('button.plain.grow', { type: 'button', title: 'Change it', onclick: () => editTodo(t) }, h('span.short', { class: done ? 'struck quiet' : '' }, t.text), about && h('span.quiet.one', { class: late ? 'bad' : '' }, about)),
    t.state === 'SUGGESTED' ? [h('button.text', { onclick: to('OPEN') }, 'Add'), press('close', 'No, take it off', remove)]
      : press('more_horiz', `Options for ${t.text}`, e => menu(e.currentTarget, [
        !done && ['auto_awesome', 'Have the AI do it', () => sayTo(t.project, `Do this from our to-do list, and mark it done when it is: ${t.text}${t.notes ? `\n\n${t.notes}` : ''}`)],
        t.state === 'OPEN' && ['schedule', 'Save for later', to('LATER')], t.state === 'LATER' && ['refresh', 'Put it back on the list', to('OPEN')],
        ['edit', 'Change', () => editTodo(t)], ['delete', 'Remove', remove]], { right: true })))
}

/** The list the person shares with the AI: of one project or channel, or without one, all of them. It keeps what's being typed. */
function todoSection(only) {
  let showDone = false, had = null
  const list = h('.parts', {})
  const box = h('input', { maxLength: 300, autocomplete: 'off', placeholder: 'Add something to do', 'aria-label': 'Add something to do' })
  const e = h('.parts', {}, h('form.row.flat', { async onsubmit(event) { event.preventDefault(); const text = box.value.trim(); if (!text) return; box.value = ''; try { await send('todo/save', { id: only || mainChannel, text }) } catch (p) { box.value = text; say(p.message) } } }, h('.grow', {}, box), press('add', 'Add it', null, { type: 'submit', size: 22 })), list)
  function update(force) {
    const now = [state.todos, state.projects]
    if (!force && had && now.every((x, i) => x === had[i])) return
    had = now
    const all = state.todos.filter(t => !only || t.project === only), by = s => all.filter(t => t.state === s)
    const some = (name, rows) => rows.length > 0 && [name && h('h3.quiet', {}, name), h('.card.list', {}, rows.map(t => todoRow(t, !only)))]
    const done = by('DONE').sort((a, b) => b.at - a.at), kinds = new Set(all.map(t => t.state)).size
    list.replaceChildren(...tidy([some('Suggested by the AI', by('SUGGESTED')), some(kinds > 1 && 'To do', by('OPEN')), some('Saved for later', by('LATER')),
      done.length > 0 && [h('.row', {}, h('button.text', { type: 'button', onclick: () => { showDone = !showDone; update(true) } }, showDone ? "Hide what's done" : `Show what's done (${done.length})`)), showDone && some('', done.slice(0, 50))],
      !all.length && h('p.quiet', {}, 'You and the AI share this list. Add things yourself, or say them in any chat. What the AI thinks is worth doing shows here as a suggestion first.')]))
  }
  update()
  return { e, update }
}

// Standing rules

/** A standing rule the AI wrote down from what the person said, to turn on. What it lets through is in Swarm's own words. */
function ruleCard(r, chat) {
  const now = state.rules[r.id], place = now?.project || state.chats[chat]?.project || mainChannel
  const where = place === mainChannel ? 'everywhere' : `in ${state.projects[place]?.name}`
  return h('.card.rule', {}, h('.row.start', {}, tile('gavel', 34), h('.grow', {}, h('span.quiet', {}, 'Standing rule'), h('p.lines-kept', {}, r.text), h('p.quiet', {}, r.limits),
    !now ? h('.row', {}, h('button.main', { onclick: act('rule/accept', { chat, rule: r.id }) }, `Turn on ${where}`)) : now.gone ? h('p.quiet', {}, 'You removed this rule.') : h('b', { class: now.on ? 'link' : 'quiet' }, now.on ? `On ${where}` : 'Turned off'))))
}

const rulesOf = project => Object.entries(state.rules).filter(([, r]) => r.project === project && !r.gone).sort((a, b) => a[1].at - b[1].at || (a[0] < b[0] ? -1 : 1))

/** The rules of one project or channel and, if it [adds], a place to say another. It keeps what's being typed. */
function rulesSection(project, adds = true) {
  let had = null
  const list = h('div', {})
  const box = h('textarea', { rows: 2, maxLength: 1000, placeholder: 'Like: archive newsletters without asking me', oninput() { buttons.hidden = !this.value.trim() } })
  /** What's in a dialog isn't drawn again by itself. */
  const change = async (what, body) => { const was = state.rules; await quietly(what, { id: project, ...body }); await until(() => state.rules !== was); update() }
  const clear = () => { const text = box.value.trim(); box.value = ''; buttons.hidden = true; return text }
  const buttons = h('.row', { hidden: true }, h('button.main', { type: 'button', onclick: () => { const text = clear(); if (dialog.open) dialog.close(); sayTo(project, `Make this a standing rule: ${text}`) } }, 'Set it up with the AI'),
    h('button.text', { type: 'button', onclick: () => change('rule/save', { text: clear() }) }, 'Only keep it in mind'))
  const e = h('.parts', {}, list, adds && [h('label', {}, 'Add a rule', box), buttons, h('p.quiet', {}, 'Set up with the AI, a rule can let watches use certain tools without asking. It shows you which, and you turn it on. Kept in mind, it only guides what the AI does.')])
  function update() {
    if (had === state.rules) return
    had = state.rules
    const all = rulesOf(project)
    list.replaceChildren(...tidy(all.length > 0 && h('.card.list', {}, all.map(([id, r]) => h('.item', {}, h('.grow', {}, h('p.lines-kept', {}, r.text), h('p.quiet', {}, r.limits)),
      h('input', { type: 'checkbox', role: 'switch', checked: r.on, 'aria-label': `Use this rule: ${r.text}`, onchange() { change('rule/switch', { rule: id, on: this.checked }) } }), press('close', 'Remove this rule', () => change('rule/remove', { rule: id })))))))
  }
  update()
  return { e, update }
}

/** What would make a project work better, until it's done or waved away. */
function tipRows(project, tips) {
  const to = tip => () => tip === 'WATCH' ? watchList(project) : go(`projects/${project}/${tip === 'FILES' ? 'files' : 'settings'}`)
  return tips.length > 0 && h('.card.list', {}, tips.slice(0, 2).map(t => h('.item', {}, h('button.plain.grow.tip', { type: 'button', onclick: to(t.tip) }, tile('lightbulb', 34), h('span.grow', {}, h('b', {}, t.title), h('span.quiet', {}, t.text))), press('close', 'Hide this tip', act('tip/hide', { id: project, tip: t.tip })))))
}
