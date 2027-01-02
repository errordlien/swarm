'use strict'

// What's remembered about the person, in Settings: the same page as in the apps.

const memories = n => n === 1 ? '1 memory' : `${n.toLocaleString()} memories`
const thousands = n => n >= 1e6 ? `${n / 1e6} million` : n.toLocaleString()

/** Memory's place in Settings: whether it's used, and the way to what's in it. */
function memoryCard() {
  const limits = [25_000, 50_000, 100_000, 250_000, 500_000, 1_000_000]
  return h('.card', {}, h('h3', {}, 'Memory'),
    h('p.quiet', {}, 'What Swarm remembers about you goes to every model you chat with, cloud ones included. Models that can use tools add to it as you talk.'),
    h('button.open', { onclick: () => show('settings/memories') }, h('span.grow', {}, h('b', {}, 'Manage memories'),
      h('span.quiet', {}, state.memories ? `${memories(state.memories)}. Search, change or delete them.` : 'Nothing remembered yet. Add something, or import it from another AI.')), h('span', { 'aria-hidden': 'true' }, '›')),
    toggle('Use memory here', state.memory, memory => send('settings', { memory })),
    state.memory && [
      toggle('Pick up what was missed', state.learn, learn => send('settings', { learn })),
      h('p.quiet', {}, 'Once a chat has been quiet for half an hour, the model you used in it reads what you typed and notes anything lasting. It uses tokens.'),
      state.learn && h('.row', {}, h('.grow', {}, 'Tokens for this, each day', h('p.quiet', {}, `${state.learnSpent.toLocaleString()} used today. Chats that don't fit wait until tomorrow.`)),
        h('select.short', { 'aria-label': 'Tokens for this, each day', onchange: e => { send('settings', { learnLimit: Number(e.target.value) }).catch(problem => tell(problem.message)); e.target.blur() } },
          [...new Set([...limits, state.learnLimit])].sort((a, b) => a - b).map(n => h('option', { value: n, selected: n === state.learnLimit }, thousands(n))))),
    ])
}

const KINDS = ['All', 'In every chat', 'Picked up later']
const ORDERS = { newest: 'Newest', oldest: 'Oldest', words: 'A to Z' }
const words = text => text.split(/\s+/).filter(Boolean)

const dayOf = at => new Date(at).toLocaleDateString('en-AU', { day: 'numeric', month: 'short', year: 'numeric' })

/** Roughly when, to group them by. */
function period(at) {
  const midnight = new Date(new Date().setHours(0, 0, 0, 0))
  const before = days => new Date(midnight).setDate(midnight.getDate() - days)
  return at >= midnight.getTime() ? 'Today' : at >= before(6) ? 'Last 7 days' : at >= before(29) ? 'Last 30 days' : new Date(at).toLocaleDateString('en-AU', { month: 'long', year: 'numeric' })
}

/** [text] with what was searched for marked in it. */
function marked(text, looking) {
  const wanted = words(looking).sort((a, b) => b.length - a.length)
  if (!wanted.length) return text
  const any = new RegExp(`(${wanted.map(w => w.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|')})`, 'giu')
  return text.split(any).map((part, at) => at % 2 ? h('mark', {}, part) : part)
}

/** Everything remembered, to search, change and clear out. */
function memoriesPage() {
  let kind = 0, order = 'newest', had = null, problem = null, asking = false
  let now = { all: [], most: 2000, longest: 500 }
  /** Ticked, while several are being picked. */
  let picked = null
  const search = h('input', { type: 'search', 'aria-label': 'Search memories', oninput: list })
  const tools = h('div', {})
  const kinds = h('.row.choices', { role: 'group', 'aria-label': 'Which ones' })
  const rows = h('.memories', {})

  const found = () => {
    const looking = words(search.value.toLowerCase())
    const some = now.all.filter(n => (kind === 0 || (kind === 1 ? n.core : n.later)) && looking.every(w => n.text.toLowerCase().includes(w)))
    return some.sort(order === 'words' ? (a, b) => a.text.localeCompare(b.text, undefined, { sensitivity: 'base' }) : (a, b) => order === 'newest' ? b.at - a.at : a.at - b.at)
  }
  const remove = (ids, after) => ask({
    title: ids.length === 1 ? 'Delete this memory?' : `Delete ${memories(ids.length)}?`, yes: 'Delete', danger: true,
    body: h('p', {}, `${ids.length === 1 ? 'It goes' : 'They go'} from your other devices that share chats too. Your chats stay.`),
    async work() { await send('memories/remove', { ids }); after?.() },
  })

  function change(note) {
    const last = h('p.quiet', {})
    const text = h('textarea', { name: 'text', rows: 4, required: true, maxLength: now.longest, value: note?.text || '', placeholder: 'I run Unraid at home and prefer short answers.', 'aria-label': 'What to remember' })
    ask({
      title: note ? 'Change memory' : 'Add a memory',
      body: [text, h('label.switch', {}, h('input', { type: 'checkbox', name: 'core', checked: !!note?.core }), 'Use in every chat'),
        h('p.quiet', {}, 'Otherwise, once you have a lot of memories, it only goes with chats it has something to do with.'),
        note && h('p.quiet', {}, `Last changed ${dayOf(note.at)}${note.chat ? ` · Picked up from "${note.chat}"` : ''}`),
        note && h('.row', {}, h('button.danger', { type: 'button', onclick: () => { dialog.close(); remove([note.id]) } }, 'Delete this memory'))],
      async work(f) { await send('memory', { id: note?.id, text: f.get('text'), core: f.get('core') === 'on' }) },
    })
  }

  function bar() {
    const some = found()
    // Only what can be seen is changed or deleted, never something a search has hidden since.
    const chosen = picked && some.filter(n => picked.has(n.id))
    if (!picked) {
      return h('.row', {}, h('button', { onclick: () => change() }, 'Add'), h('button', { disabled: had === null, onclick: () => importMemories(now) }, 'Import'),
        some.length > 0 && h('button.text', { onclick: () => { picked = new Set(); list() } }, 'Select'),
        now.all.length > 0 && h('select.short', { 'aria-label': 'Order', onchange() { order = this.value; list() } }, Object.entries(ORDERS).map(([value, name]) => h('option', { value, selected: value === order }, name))))
    }
    const every = some.length > 0 && chosen.length === some.length
    const always = chosen.length > 0 && chosen.every(n => n.core)
    const ids = chosen.map(n => n.id)
    const none = !chosen.length
    const done = () => { picked = null; list() }
    return h('div', {},
      h('.row', {}, h('b.grow', {}, `${chosen.length} selected`), h('button.text', { disabled: !some.length, onclick: () => { picked = new Set(every ? [] : some.map(n => n.id)); list() } }, every ? 'Select none' : 'Select all'), h('button.text', { onclick: done }, 'Done')),
      h('.row', {}, h('button', { disabled: none, async onclick() { try { await send('memories/always', { ids, on: !always }); done() } catch (e) { tell(e.message) } } }, always ? 'Not in every chat' : 'Use in every chat'),
        h('button.danger', { disabled: none, onclick: () => remove(ids, done) }, 'Delete')))
  }

  function row(n) {
    const about = [n.core && 'In every chat', dayOf(n.at), n.chat && `Picked up from "${n.chat}"`].filter(Boolean).join(' · ')
    const inside = h('span.grow', {}, h('span', {}, marked(n.text, search.value)), h('span.quiet', {}, about))
    if (picked) return h('label.memory', {}, h('input', { type: 'checkbox', checked: picked.has(n.id), onchange(e) { e.target.checked ? picked.add(n.id) : picked.delete(n.id); tools.replaceChildren(bar()) } }), inside)
    return h('button.memory', { onclick: () => change(n) }, inside)
  }

  function list() {
    const some = found()
    search.hidden = !now.all.length
    search.placeholder = `Search ${memories(now.all.length)}`
    kinds.hidden = !now.all.length
    kinds.replaceChildren(...KINDS.map((name, at) => h('button', { 'aria-pressed': String(at === kind), onclick: () => { kind = at; list() } }, name)))
    tools.replaceChildren(bar())
    const looking = search.value.trim()
    const groups = new Map()
    some.forEach(n => { const title = order === 'words' ? '' : period(n.at); groups.set(title, [...groups.get(title) || [], n]) })
    rows.replaceChildren(...[
      problem && h('p.bad', {}, problem),
      !state.memory && h('p.quiet', {}, "Memory is off here, so chats don't use these."),
      now.all.length >= now.most && h('p.bad', {}, 'Memory is full. Delete some to make room.'),
      had !== null && some.length === 0 && h('p.quiet', {}, !now.all.length ? 'Nothing remembered yet. Tell a model to remember something, add it yourself, or bring over what another AI knows about you.'
        : looking ? `No memories with "${looking}"${kind ? ` under ${KINDS[kind]}` : ''}.`
        : kind === 1 ? 'Nothing goes with every chat yet. Open a memory and turn on "Use in every chat".'
        : 'Nothing here yet. This is for what Swarm picks up by reading finished chats.'),
      ...[...groups].flatMap(([title, all]) => [title && h('h3.quiet', {}, title), ...all.map(row)]),
    ].filter(Boolean))
  }

  async function load() {
    if (asking || had === state.memoriesAre) return
    asking = true
    const as = state.memoriesAre
    try { now = await send('memories'); had = as; problem = null } catch (e) { problem = e.message } finally { asking = false }
    list()
    if (!problem) load()
  }
  const on = {}
  return [[h('.row', {}, h('button.text', { onclick: () => show('settings'), 'aria-label': 'Back to Settings' }, '‹ Settings'), h('h2.grow.flat', {}, 'Memories')), search, tools, kinds, rows], () => {
    if (on.memory !== state.memory) { on.memory = state.memory; list() }
    load()
  }]
}

/** Takes what another assistant remembers: ask it, paste what it says, then pick what to keep. */
function importMemories(now) {
  let pasted = ''
  async function find(body, name) {
    const answer = await fetch(`api/memories/find${name ? `?name=${encodeURIComponent(name)}` : ''}`, { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body })
      .catch(() => { throw new Error("Couldn't reach your server. Check your connection.") })
    const json = await answer.json().catch(() => ({}))
    if (!answer.ok) throw new Error(json.problem || 'Something went wrong. Try again.')
    choose(json)
  }
  function first() {
    const copied = h('p.quiet', { role: 'status' })
    const prompt = h('p.prompt', {}, now.prompt)
    const copy = () => copyText(now.prompt).then(done => { copied.textContent = done ? 'Copied.' : "That didn't copy. Select the prompt and copy it yourself."; return done })
    const text = h('textarea', { rows: 5, value: pasted, 'aria-label': 'Its whole answer', placeholder: '- I live in Brisbane.\n- I like short answers.', oninput() { pasted = this.value } })
    const problem = h('p.bad', { role: 'alert' })
    const file = h('input', { type: 'file', hidden: true, async onchange() { const f = this.files[0]; this.value = ''; if (!f) return; problem.textContent = ''; try { if (f.size > 20 * 1024 * 1024) throw new Error("That's over 20 MB. If it's a zip file, unzip it and choose memories.json."); await find(f, f.name) } catch (e) { problem.textContent = e.message } } })
    ask({
      title: 'Import memories', yes: 'Next',
      body: [h('h3', {}, '1. Copy this prompt'), h('.card', {}, prompt, h('.row', {}, h('button', { type: 'button', onclick: copy }, 'Copy prompt'), copied)),
        h('h3', {}, '2. Paste it into your other AI and send it'), h('p.quiet', {}, 'These open a new chat, with the prompt copied for you.'),
        h('.row', {}, now.sources.map(s => h('a.button', { href: s.url, target: '_blank', rel: 'noreferrer', onclick: copy }, s.name))),
        h('h3', {}, '3. Paste its whole answer here'), text,
        h('p.quiet', {}, 'Or use a file: Claude also puts memories in the export from its privacy settings. If it\'s over 20 MB, unzip it and choose memories.json.'),
        file, problem, h('.row', {}, h('button.text', { type: 'button', onclick: () => file.click() }, 'Choose a file'))],
      async work() { if (!pasted.trim()) throw new Error('Paste its answer first, or choose a file.'); await find(pasted); return true },
    })
  }
  function choose({ found, cut, room }) {
    const boxes = found.map((f, at) => h('input', { type: 'checkbox', checked: !f.twice && at < room + found.filter(x => x.twice).length, onchange: tally }))
    const some = h('b', { role: 'status' })
    function tally() { const n = boxes.filter(b => b.checked).length; some.textContent = n > room ? `${n} picked. There's only room for ${room.toLocaleString()} more.` : `${n} picked` }
    const all = on => () => { boxes.forEach(b => { b.checked = on }); tally() }
    const row = at => h('label.memory', {}, boxes[at], h('span.grow', {}, found[at].text))
    const split = found.filter(f => f.twice).length
    ask({
      title: 'Choose what to keep', yes: 'Keep these',
      body: [h('p.quiet', {}, 'Every model you chat with will see what you keep.'), cut && h('p.quiet', {}, `That was a lot, so only the first ${cut.toLocaleString()} are here.`),
        h('.row', {}, h('.grow', {}, some), h('button.text', { type: 'button', onclick: all(true) }, 'All'), h('button.text', { type: 'button', onclick: all(false) }, 'None'), h('button.text', { type: 'button', onclick: first }, 'Back')),
        h('.memories', {}, split > 0 && [h('h3', {}, 'Check these first. They have an address in them, or may have a password or key.'), found.slice(0, split).map((_, at) => row(at))],
          split < found.length && [split > 0 && h('h3', {}, 'Everything else'), found.slice(split).map((_, at) => row(split + at))])],
      async work() {
        const texts = found.filter((_, at) => boxes[at].checked).map(f => f.text)
        if (!texts.length) throw new Error('Pick at least one, or cancel.')
        await send('memories/add', { texts })
      },
    })
    tally()
  }
  first()
}

/** Whether it's on the clipboard now. Without https the browser doesn't let a page do this. */
const copyText = text => navigator.clipboard ? navigator.clipboard.writeText(text).then(() => true, () => false) : Promise.resolve(false)
