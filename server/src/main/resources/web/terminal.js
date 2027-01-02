'use strict'

// The terminal beside a chat: what the person and the AI run, where its files are.

const RUN_BY = { AI: 'the AI', SETUP: 'setting up', PERSON: null }
const runState = r => r.running ? 'running' : r.exit === 0 ? 'done' : r.exit != null ? `error code ${r.exit}` : 'stopped'

function terminalView(id) {
  const t = bench(id).term ||= { said: new Map(), open: new Map(), at: {}, place: null, typed: '', last: null, runs: null }
  const list = h('.code-body.flush.term', {}), foot = h('.code-foot.term-foot', { hidden: true }), wrong = h('p.bad.paper', { role: 'alert', hidden: true })
  const ask_ = (what, body = {}) => send(`bench/${what}`, { id, ...body })
  const says = text => { wrong.textContent = text || ''; wrong.hidden = !text }
  const shown = r => t.open.get(r.id) ?? (r.running || r.id === t.runs.runs.at(-1)?.id)
  const place = () => t.runs?.places.find(p => p.key === t.place) || t.runs?.places[0]
  const prompt = p => { const at = t.at[p.key]; return !at || at === p.name ? p.name : p.repository ? at : `${p.name} ${at.split(/[\\/]/).pop()}` }
  let timer = null, turn = 0
  const act = async (what, body, then) => { try { const got = await ask_(what, body); says(); await then?.(got); load() } catch (e) { says(e.message) } }

  const box = h('input', { 'aria-label': 'Command', placeholder: 'Command', autocomplete: 'off', autocapitalize: 'none', spellcheck: false, enterKeyHint: 'send', value: t.typed, oninput() { t.typed = this.value }, onkeydown(e) {
    // The one before, as in any terminal.
    if (e.key === 'ArrowUp' && !this.value) { e.preventDefault(); this.value = t.typed = t.runs?.runs.findLast(r => r.by === 'PERSON')?.command || '' }
  } })
  const places = h('.choices', {})
  foot.append(places, h('form.term-line', { onsubmit(e) {
    e.preventDefault()
    const command = box.value.trim(), p = place()
    if (command && p) act('run', { key: p.key, command, at: t.at[p.key] }, got => { t.last = got.run.id; if (box.value.trim() === command) box.value = t.typed = '' })
  } }, box, h('button.press', { title: 'Run it', 'aria-label': 'Run it' }, icon('arrow_upward', 20))))

  function startApp(p) {
    ask({ title: 'Run the app', yes: 'Start', body: [h('p.quiet', {}, "It runs in this chat's workspace on your server, and sees changes to files at once. It's stopped when nobody has used it for an hour."),
      field('How it starts', 'command', { rows: 2, value: t.runs.app?.command || '', required: true, maxLength: 16000, placeholder: 'npm install && npm run dev' }), field('Port it answers on', 'port', { type: 'number', min: 1024, max: 65535, required: true, value: t.runs.app?.port || 3000 })],
    work: async f => { await ask_('start', { key: p.key, command: f.get('command'), port: +f.get('port') }); load() } })
  }
  const show = r => event => { const b = event.currentTarget; b.disabled = true; act('show', { run: r.id }, got => browserWindow(got.place, id)).finally(() => { b.disabled = false }) }
  function runView(r) {
    const on = shown(r), said = t.said.get(r.id)?.text, where = t.runs.places.length > 1 && t.runs.places.find(p => p.key === r.key)?.name
    return h('section.run', {}, h('.row.flat.run-head', {}, h('button.run-fold', { type: 'button', 'aria-expanded': String(on), onclick: () => { t.open.set(r.id, !on); draw(); load() } }, icon(on ? 'keyboard_arrow_down' : 'chevron_right', 18),
      h('span.grow', {}, h('code', {}, r.command), h('span.small', { class: !r.running && r.exit !== 0 ? 'bad' : 'dim' }, [where, r.by === 'APP' ? `app on port ${r.port}` : RUN_BY[r.by], runState(r)].filter(Boolean).join(' · ')))),
    r.running && r.by === 'APP' && t.runs.shows && h('button', { type: 'button', onclick: show(r) }, 'Open'), r.running && press('close', 'Stop it', () => act('stop', { run: r.id }))),
    on && h('pre.run-said', {}, said?.trimEnd() || (r.running ? '…' : 'It printed nothing.')), on && r.note && h('p.small.paper', {}, r.note))
  }
  let had = ''
  function draw() {
    if (!t.runs) return
    const now = JSON.stringify([t.runs, [...t.open], [...t.said].map(([k, v]) => [k, v.upTo]), t.at, t.place])
    if (now === had) return
    had = now
    const p = place(), atEnd = list.scrollHeight - list.scrollTop - list.clientHeight < 80, top = list.scrollTop, first = !list.children.length
    // Text they're marking to copy stays as it is for now.
    const marked = getSelection()
    if (!marked.isCollapsed && list.contains(marked.anchorNode)) { had = ''; return }
    list.replaceChildren(...tidy([t.runs.without && codeSays(t.runs.without, true), t.runs.trouble && codeSays(t.runs.trouble, true),
      !t.runs.runs.length && p && codeSays('Type a command below. What the AI runs in its copies of repositories shows here too.'),
      !p && !t.runs.without && codeSays("There's nowhere to run commands now. Folders need Swarm open on the PC that has them, and up to date."), t.runs.runs.map(runView)]))
    list.scrollTop = atEnd || first ? list.scrollHeight : top
    foot.hidden = !p
    if (p) places.replaceChildren(...tidy([t.runs.places.map(one => h('button', { type: 'button', 'aria-pressed': String(one === p), onclick: () => { t.place = one.key; draw(); box.focus() } }, prompt(one))),
      p.repository && !t.runs.runs.some(r => r.by === 'APP' && r.running) && h('button.text', { type: 'button', onclick: () => startApp(p) }, 'Run the app')]))
  }
  async function load() {
    const mine = ++turn
    clearTimeout(timer)
    try {
      const runs = await ask_('runs')
      if (mine !== turn) return
      t.runs = runs
      const ended = runs.runs.find(r => r.id === t.last && !r.running)
      if (ended) { t.last = null; if (ended.exit == null || !ended.at) delete t.at[ended.key]; else t.at[ended.key] = ended.at }
      for (const key of [...t.said.keys()]) if (!runs.runs.some(r => r.id === key)) t.said.delete(key)
      for (const r of runs.runs.filter(shown)) {
        const old = t.said.get(r.id), news = await ask_('output', { run: r.id, from: old?.upTo || 0 })
        if (mine !== turn) return
        t.said.set(r.id, { text: ((old && news.upTo >= old.upTo ? old.text : '') + news.text).slice(-40000), upTo: news.upTo })
      }
      draw()
    } catch (e) { if (mine !== turn) return; if (t.runs) says(e.message); else list.replaceChildren(codeSays(e.message, true)) }
    // Once it's off the page, nobody looks.
    if (list.isConnected || !t.runs) timer = setTimeout(() => list.isConnected && load(), t.runs?.runs.some(r => r.running) ? 800 : 3000)
  }
  list.append(codeSays('Looking…'))
  if (t.runs) { list.replaceChildren(); draw() }
  setTimeout(load)
  return [[list, wrong, foot], null]
}

/** What a project's workspaces start with. */
function buildSection(id) {
  const e = h('.parts', {}), wrong = h('p.bad', { role: 'alert' })
  const save = async by => { try { await send('project/build', { id, ...by }); wrong.textContent = '' } catch (problem) { wrong.textContent = problem.message } }
  const keep = saver(save), tools = h('.choices', {}), secrets = h('.parts', {})
  const script = h('textarea.mono', { rows: 3, spellcheck: false, autocapitalize: 'none', maxLength: 16000, placeholder: 'npm ci', oninput() { keep.change({ script: this.value }) } })
  const sites = h('textarea', { rows: 2, spellcheck: false, autocapitalize: 'none', maxLength: 5000, placeholder: 'registry.npmjs.org', oninput() { keep.change({ sites: this.value }) } })
  const secret = name => ask({ title: name ? `Replace ${name}` : 'Add a secret', yes: 'Save', body: [!name && field('Name', 'name', { required: true, maxLength: 100, autocapitalize: 'characters', spellcheck: false, placeholder: 'API_KEY' }), field('What it is', 'value', { type: 'password', required: true, maxLength: 8000, autocomplete: 'new-password' })],
    async work(f) { await send('project/secret', { id, name: name || f.get('name').trim(), value: f.get('value') }) } })
  e.append(part('Workspace'), h('p.quiet', {}, 'Each chat that runs its copies of repositories gets a workspace on your server, with Python, Node, PowerShell and Terraform. This is what else goes in when one starts.'), tools,
    h('label', {}, 'Setup script', script, h('span.quiet', {}, 'Runs once in the first repository, before anything else does.')),
    h('label', {}, 'Sites it may use without asking', sites, h('span.quiet', {}, 'One on each line. npm, python, terraform, powershell and github stand for their usual ones.')), wrong,
    h('b', {}, 'Secrets'), h('p.quiet', {}, "Commands there get these as environment variables. They're kept on your server only. The AI sees their names, and not what they are, but code it runs can use them."), secrets)
  return { e, keep, update(now) {
    e.hidden = !now.repos.some(r => r.copied)
    if (!keep.busy) { if (document.activeElement !== script) script.value = now.build.script; if (document.activeElement !== sites) sites.value = now.build.sites.join('\n') }
    tools.replaceChildren(...now.build.chains.map(c => h('button', { type: 'button', 'aria-pressed': String(!!c.on), onclick: () => save({ tool: c.id, on: !c.on }) }, c.name)))
    secrets.replaceChildren(...tidy([now.secrets.length > 0 && h('.card.list', {}, now.secrets.map(name => h('.item', {}, h('code.grow', {}, name), h('button.text', { type: 'button', onclick: () => secret(name) }, 'Replace'), press('close', `Remove ${name}`, act('project/secret', { id, name }))))),
      h('.row', {}, h('button', { type: 'button', onclick: () => secret() }, 'Add a secret'))]))
  } }
}
