'use strict'

// Settings, in the same parts as in the apps, and what's only about the server.

// Their picture, what they say at the top, and how they stand. What they're called and the
// order they come in are from the server, which has the same list as the apps.
const SETTINGS = {
  models: ['auto_awesome', 'Where your models run. API keys are encrypted on your server and only sent to their own provider.', () => state.providers.map(p => p.name).join(', ') || 'None connected yet'],
  tools: ['build', 'What models can do besides talk, if they support it.', () => state.servers.filter(s => s.on).map(s => s.name).join(', ') || 'Web pages, pictures, code and services'],
  personal: ['psychology', 'What every chat knows from the start.', () => !state.memory ? 'Memory is off' : state.memories ? memories(state.memories) : 'Nothing remembered yet'],
  skills: ['school', "Instructions for a kind of job. A model picks one up when a job calls for it, so you don't have to explain it each time.", () => state.skills.filter(s => s.on).map(s => s.name).join(', ') || 'All off'],
  devices: ['devices', "Linked devices can use each other's models, and your chats show up on all of them. Swarm has to be open on a device for its models to be used.", () => state.devices.map(d => d.name).join(', ') || 'None linked yet'],
  account: ['sync', 'Keep your settings the same everywhere you use Swarm, through your Matrix account.', () => state.matrix || state.user],
  look: ['palette', "Light or dark follows you to the other Hive apps if you're signed in with Matrix.", () => THEMES.find(([t]) => t === (state.theme || null))[1]],
  server: ['dns', 'What it may do by itself, and who can open what it keeps.', () => state.keptHere ? 'Not locked to you yet' : 'Locked to you'],
}
const THEMES = [['light', 'Light'], ['dark', 'Dark'], [null, 'Like this device']]

// Models, tools and the account
function provider(p, cloud) {
  const url = h('input', { name: 'url', value: p?.url || cloud?.url || '', required: true, autocomplete: 'off', inputMode: 'url' })
  const name = h('input', { name: 'name', value: p?.name || cloud?.name || '', required: true, autocomplete: 'off', maxLength: 60 })
  let unlisted = false
  const form = ask({
    title: p?.name || cloud?.name || 'Custom', yes: 'Check and save',
    body: [cloud?.hint && h('p.quiet', {}, cloud.hint), h('label', {}, 'Name', name), h('label', {}, 'Address', url),
      field('API key', 'key', { type: 'password', autocomplete: 'new-password', placeholder: p?.key ? 'Saved. Leave empty to keep it.' : 'If it needs one' }),
      !state.homeNetwork && h('p.quiet', {}, 'Whoever runs this server hasn\'t allowed assistants to reach the home network. To use a model on your own computer, link it under Devices instead.')],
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
    part('Passwords'),
    h('.card', {}, h('h3', {}, v.name),
      h('p.quiet', {}, `Services can use a key that stays in ${v.name}: write where it is there instead of the key, like pass://Vault/Item/password. The AI model never sees it.`),
      v.count !== null && h('p', {}, `Connected. I can see ${v.count} ${v.count === 1 ? 'entry' : 'entries'}.`), v.note && h('p.quiet', {}, v.note),
      h('.row', {}, v.count !== null
        ? h('button.danger', { onclick: confirm(`Disconnect ${v.name}?`, 'Its access token is deleted from this server. Delete it in Proton Pass too, and it stops working everywhere.', 'Disconnect', 'vault/remove', {}) }, 'Disconnect')
        : h('button', { disabled: v.busy, onclick: () => ask({
          title: `Connect ${v.name}`, yes: 'Connect',
          body: [h('p', {}, 'You need a paid Proton plan. In Proton Pass on the web, make an access token for an AI agent. Give it a vault with only what I need, not your whole account. Paste the token here, or the whole note Proton gives you with it. Don\'t paste that note in a chat, as the AI model would read the token. ', help),
            h('p', {}, h('b', {}, 'Use a token only for this server. '), 'It\'s encrypted on the disk, but while I\'m running, whoever has full control of the server could get at it, and at the vaults you give it.'),
            field('Access token', 'token', { type: 'password', autocomplete: 'off', required: true })],
          work: f => send('vault', { token: f.get('token') }).then(() => {}),
        }) }, v.busy ? 'Connecting…' : 'Connect'))),
  ]
}

// The pages

/** What's being typed here would be lost if it was drawn again. */
const typingIn = e => e.contains(document.activeElement) && (document.activeElement.tagName === 'SELECT' || document.activeElement.matches('textarea, input:not([type=checkbox], [type=radio])'))

/** The parts under their headings, in order. */
const groups = () => [...new Set(state.parts.map(p => p.group))].map(group => [group, state.parts.filter(p => p.group === group && p.id in SETTINGS)])

/** The list of them beside one that's open. On a phone it's one or the other. */
function settingsPage(asked) {
  const small = narrow.matches
  if (small && !asked) {
    const list = h('.parts', {})
    const row = ({ id, title }) => { const [picture,, now] = SETTINGS[id]; return openRow(tile(picture), title, h('span.one', {}, now()), () => go(`settings/${id}`)) }
    return [[pageHead('Settings'), list], () => list.replaceChildren(...groups().flatMap(([group, parts]) => [h('h2.group', {}, group), h('.card.list', {}, parts.map(row))]))]
  }
  const inMemories = asked === 'memories', id = inMemories ? 'personal' : asked || 'models'
  const nav = h('nav.settings-nav', { 'aria-label': 'Settings' }, groups().map(([group, parts]) => [h('h2.group', {}, group), parts.map(part => h('button', { type: 'button', 'aria-current': part.id === id ? 'page' : null, onclick: () => go(`settings/${part.id}`) }, icon(SETTINGS[part.id][0], 19), part.title))]))
  const body = h('.parts.settings-body', {})
  const { title } = state.parts.find(p => p.id === id), [, about] = SETTINGS[id]
  let draw
  if (inMemories) { const [parts, update] = memoriesPage(); body.append(...parts); draw = update } else {
    const inside = h('.parts', {})
    body.append(pageHead(title, small ? 'settings' : null), h('p.quiet', {}, about), inside)
    if (id === 'personal') draw = personal(inside)
    else {
      let had = {}
      if (id === 'tools' || id === 'devices') send('offers').catch(() => {})
      draw = () => {
        const names = Object.keys({ ...had, ...state }).filter(name => name !== 'open' && name !== 'place')
        if (inside.firstChild && names.every(name => had[name] === state[name])) return
        if (typingIn(inside)) return
        had = state
        inside.replaceChildren(...tidy([PARTS[id]()]))
      }
      inside.addEventListener('focusout', () => setTimeout(() => { if (inside.isConnected) draw() }))
    }
  }
  return [[small ? body : h('.settings', {}, nav, body)], draw]
}
// Models

/** Each way to get models, the same as in the apps. */
const addModels = () => ask({
  title: 'Add models', yes: null,
  body: h('.card.list', {}, openRow(tile('computer'), 'Custom', 'Ollama, LM Studio, or any other OpenAI-compatible address.', () => provider()),
    state.presets.providers.filter(x => !state.providers.some(p => p.url === x.url)).map(x => openRow(tile('cloud'), x.name, x.hint, () => provider(null, x)))),
})

async function pickPictures() {
  const list = h('.parts', {}, spinner('Looking')), search = h('input', { type: 'search', placeholder: 'Search models', 'aria-label': 'Search models', oninput: () => draw() })
  const used = state.pictures, opened = new Set()
  let from = null
  const pick = (provider, model) => async () => { try { await send('picture', { provider, model }); dialog.close() } catch (e) { say(e.message) } }
  function draw() {
    if (!from) return
    const wanted = search.value.trim().toLowerCase()
    list.replaceChildren(...tidy(from.map(p => {
      const fits = names => names.filter(n => n.toLowerCase().includes(wanted)), known = fits(p.known), others = fits(p.others)
      const row = (model, typed) => h('button.open', { type: 'button', 'aria-pressed': String(used?.provider === p.id && used.model === model), onclick: pick(p.id, model) }, h('span.grow', {}, typed ? `Use "${model}"` : model), used?.provider === p.id && used.model === model && icon('check', 18))
      const all = !p.known.length || wanted || opened.has(p.id)
      return [part(p.name), p.problem && h('p.quiet', {}, p.problem), !p.known.length && h('p.quiet', {}, p.others.length ? "Swarm can't tell which of these make pictures, so pick the one you know does." : "It didn't list any models. If you know the name of one, type it above."),
        h('.card.list', {}, known.map(m => row(m)), all && others.map(m => row(m)), wanted && ![...p.known, ...p.others].some(m => m.toLowerCase().includes(wanted)) && row(search.value.trim(), true),
          p.known.length > 0 && others.length > 0 && !wanted && h('button.text', { type: 'button', onclick: () => { opened.has(p.id) ? opened.delete(p.id) : opened.add(p.id); draw() } }, opened.has(p.id) ? 'Hide other models' : `Show ${count(others.length, 'other model')}`))]
    })))
  }
  ask({ title: 'Pick an image model', yes: null, body: [search, list, used && h('.row', {}, h('button.danger', { type: 'button', onclick: async () => { try { await send('picture'); dialog.close() } catch (e) { say(e.message) } } }, 'Turn off'))] })
  try { ({ from } = await send('pictures')); draw() } catch (e) { list.replaceChildren(h('p.bad', {}, e.message)) }
}

function modelsPart() {
  const used = state.pictures, model = state.model
  return [
    state.providers.map(p => h('.card', {}, h('.row', {}, h('h3.grow', {}, p.name), h('span.quiet', {}, count(p.models.length, 'model'))), h('p.quiet', {}, p.url + (p.on ? `, on ${p.on}` : '')),
      p.models.length > 0 && h('details', { open: opened.has(p.id), ontoggle() { this.open ? opened.add(p.id) : opened.delete(p.id) } }, h('summary', {}, p.hidden.length ? `Hide models (${p.hidden.length} hidden)` : 'Hide models'),
        h('.row', {}, h('button', { onclick: act('provider/hide', { id: p.id, on: false }) }, 'Show all'), h('button', { onclick: act('provider/hide', { id: p.id, on: true }) }, 'Hide all')),
        p.models.map(m => h('.row', {}, h('.grow', {}, m), toggle('Shown', !p.hidden.includes(m), on => send('provider/hide', { id: p.id, model: m, on: !on }))))),
      h('.row', {}, h('button', { onclick: () => provider(p) }, 'Change'), h('button', { onclick: act('provider/refresh', { id: p.id }) }, 'Refresh models'), h('button.danger', { onclick: confirm(`Remove ${p.name}?`, state.matrix ? 'It goes from all the devices that share your settings.' : 'Its key is deleted from this server.', 'Remove', 'provider/remove', { id: p.id }) }, 'Remove')))),
    h('.row', {}, h('button', { onclick: addModels }, 'Add models')),
    part('Your assistant'),
    h('p.quiet', {}, 'What answers in the chat with your assistant, here and in Matrix, and does its tasks.'),
    h('.card.list', {}, modelRow('Model', model, 'Pick one', ref => send('model', ref))),
    part('Pictures'),
    h('.card', {}, h('.row.flat', {}, h('.grow', {}, h('b', {}, used ? `Make pictures with ${used.model} at ${used.at}` : 'Make and change pictures'),
      h('p.quiet', {}, !used ? 'Pick an image model from one of your providers. Any chat can then use it.' : `${used.picked ? '' : "Swarm picked it, as it's the only image model you have. "}Any chat can use it. Pictures you ask it to change are sent there.`)),
      h('button', { disabled: !state.providers.length, onclick: pickPictures }, used ? 'Change' : 'Pick'))),
    part('Threads'), h('p.quiet', {}, 'In a project, the coordinator splits big jobs into threads that work side by side.'), threadLimit(state),
  ]
}

// Tools

const lined = all => all.length < 2 ? all.join('') : `${all.slice(0, -1).join(', ')} and ${all.at(-1)}`

const addTools = () => ask({
  title: 'Add tools', yes: null,
  body: [h('.card.list', {}, openRow(tile('add', 34), 'Your own server', 'Any MCP server with a web address.', () => server())), h('p.quiet', {}, "Servers that run as a program are added in Swarm on a PC. Chats here can use them while it's open there."), part('Services Swarm knows'),
    h('.card.list', {}, state.presets.servers.filter(x => !state.servers.some(s => s.preset === x.id)).map(x => openRow(tile('extension', 34), x.name, x.about, () => server(null, x)))),
    h('p.quiet', {}, 'A few services sign in through an app registration of your own, like Microsoft 365. Connect those in the Swarm app, and they work here too.')],
})

/** Where the AI's browser runs. */
function browserChoice() {
  const now = state.browser, places = now.places
  const head = [part("The AI's browser"), h('p.quiet', {}, 'For sites the AI has to click through or fill in. You can watch, step in or stop it from the chat. You type passwords, codes and card details yourself, and the AI never sees them. It asks before it changes anything on a site, and every time before it sends, buys or deletes something.')]
  if (!places.length && !now.id) return [head, h('p.quiet', {}, "There's nowhere to run it at the moment. It needs Swarm open on a linked PC that lets your server use its browser, or a Honeycomb whose admin turned on the browser under AI tools.")]
  const there = places.some(p => p.id === now.id)
  const row = (id, name, about) => h('label.switch.pick-row', {}, h('input', { type: 'radio', name: 'browser', checked: (now.id || 'off') === id, onchange: () => send('browser/pick', { place: id }).catch(e => tell(e.message)) }), h('span.grow', {}, h('b', {}, name), about && h('span.quiet', {}, about)))
  return [head,
    h('.card.list', {}, places.map(p => row(p.id, p.name, p.id === 'honeycomb' ? "You get one of your own there, so it works with your PC off. Your sign-ins are kept apart from everyone else's, but whoever runs the server could get at them." : 'In a window on that PC, while Swarm is open there. Its sign-ins stay there.')),
      now.id && !there && row(now.id, now.name.replace(/^./, c => c.toUpperCase()), "Can't be reached now."), row('off', 'Off')),
    there && h('.row', {}, h('button.text', { onclick: () => browserWindow(now.id) }, 'Open it'),
      now.id === 'honeycomb' && h('button.text', { onclick: confirm('Delete what the browser keeps?', `It closes, and forgets every sign-in, cookie and site it has on ${now.name}. You'd have to sign in again there.`, 'Delete', 'browser/empty') }, 'Delete what it keeps'))]
}

function toolsPart() {
  const { code, office, search, internet } = state.offers
  const offers = lined([code && (office ? 'run code and work on documents' : 'run code'), search && 'search the web'].filter(Boolean))
  return [
    h('.card', {}, switchRow('Do routine work without asking', "Reading public websites, everyday work in your repositories, and pushing to a branch of its own. It still asks about the main branch, your home network, passwords and keys, and anything it can't be sure of.", state.routine, routine => send('settings', { routine })),
      switchRow('Read web pages', `A separate AI does this. It's told only the question, and has none of your chats, memories, files or sign-ins.${state.offers?.searchBrowser && state.serverTools ? ' Each question gets a new, empty browser on your Honeycomb.' : ''} Asks first if the question could give something private away.`, state.webPages, webPages => send('settings', { webPages })),
      offers && switchRow(`Use your Honeycomb to ${offers}`, [code && `Code, and the files it works on, are deleted ${office ? 'within two hours of the last use' : 'afterwards'}.`, code && internet && "It reaches the internet only to install packages, or when you allow it, and then only the sites you're shown.", search && 'Searches go through it to several search engines.'].filter(Boolean).join(' '), state.serverTools, on => send('server-tools', { on }))),
    browserChoice(),
    !search && h('p.quiet', {}, 'To search the web, turn on AI tools in your Honeycomb, or add Exa or Tavily below.'),
    vaultCard(),
    part('Services'), !state.servers.length && h('p.quiet', {}, 'Connect GitHub, Home Assistant and others, or any MCP server.'),
    state.servers.map(s => h('.card', {}, h('.row', {}, h('h3.grow', {}, s.name), toggle('On', s.on, on => send('server/switch', { id: s.id, on }))), h('p.quiet', {}, `${s.url} · ${mayLine(s)}`),
      h('.row', {}, s.tools > 0 && h('button', { onclick: async e => { const b = e.currentTarget; b.disabled = true; try { await tools(s.id) } catch (e) { tell(e.message) } finally { b.disabled = false } } }, 'Tools'), h('button', { onclick: () => server(s) }, 'Change'), s.signedIn && h('button', { onclick: async () => { try { await connect('server', { ...s, key: undefined, again: true }) && dialog.showModal() } catch (e) { tell(e.message) } } }, 'Sign in again'),
        h('button.danger', { onclick: confirm(`Disconnect ${s.name}?`, 'Its key or sign-in is deleted from this server.', 'Disconnect', 'server/remove', { id: s.id }) }, 'Disconnect')))),
    h('.row', {}, h('button', { onclick: addTools }, 'Add tools (MCP)')),
    part('What needs no more asking'), h('p.quiet', {}, 'When the AI asks to use a tool and you say always, it\'s listed here.'),
    state.grants.length > 0 ? h('.card.list', {}, state.grants.map(g => h('.item', {}, h('.grow', {}, h('b', {}, g.title), h('span.quiet', {}, [g.where, g.what].filter(Boolean).join(' · '))), h('button.text', { onclick: act('grant/remove', { grant: g.grant }) }, 'Ask again')))) : h('p.quiet', {}, 'Nothing yet.'),
  ]
}

// Instructions and memory

function personal(body) {
  const keep = saver(by => send('settings', by))
  const text = h('textarea', { rows: 5, 'aria-label': 'Anything else', placeholder: 'Use Australian English. Keep answers short.', maxLength: 20000, oninput() { keep.change({ instructions: this.value }) } })
  const guides = h('.parts', {}), memory = h('.parts', {})
  body.append(part('Instruction files'), h('p.quiet', {}, 'How the AI goes about things, in every chat and project. Change them to suit you, or turn one off. A project can have its own, under its Settings. For one kind of job, write a skill instead.'), guides,
    part('Anything else'), h('p.quiet', {}, 'Also sent with every chat, and wins over the files above.'), text, memory)
  text.addEventListener('blur', keep.now)
  let had = null, drawn = []
  return () => {
    if (!keep.busy && document.activeElement !== text) text.value = state.instructions
    if (had !== state.guidesAre) {
      const now = had = state.guidesAre
      send('guides').then(g => { if (now === had) guides.replaceChildren(...tidy(guidesSection(g.guides))) }, e => guides.replaceChildren(h('p.bad', {}, e.message)))
    }
    const now = [state.memory, state.memories, state.learn, state.learnLimit, state.learnSpent]
    if (now.every((x, i) => x === drawn[i]) || typingIn(memory)) return
    drawn = now
    memory.replaceChildren(...tidy([memoryCard()]))
  }
}

// Skills

function skillsPart() {
  const wrong = h('p.bad', { role: 'alert' })
  const file = pickFiles(async ([f]) => { wrong.textContent = ''; try { editSkill(await sendProjectFile('skill', '', f)) } catch (e) { wrong.textContent = e.message } }, { multiple: false, accept: '.md,.markdown,.txt,text/plain,text/markdown' })
  return [h('.card.list', {}, state.skills.map(s => h('.item', {}, tile('school', 34), h('button.plain.grow', { type: 'button', onclick: () => openSkill(s.id) }, h('b', {}, s.name), h('span.quiet', {}, s.about), s.builtIn && h('span.small.link', {}, 'Comes with Swarm')),
    h('input', { type: 'checkbox', role: 'switch', checked: s.on, 'aria-label': `Use ${s.name}`, onchange(e) { send('skill/switch', { id: s.id, on: e.target.checked }).catch(p => { e.target.checked = !e.target.checked; tell(p.message) }) } })))),
  h('.row', {}, h('button', { onclick: () => editSkill({}) }, 'Write a skill'), file, h('button', { onclick: () => file.click() }, 'Open a SKILL.md')), wrong,
  h('p.quiet', {}, "Skills made for Claude work here too, if they're only a SKILL.md: Swarm doesn't take scripts and other files that come with one. Models do what a skill says, so read one from someone else before you add it.")]
}
async function openSkill(id) {
  let s
  try { s = await send('skill', { id }) } catch (e) { return tell(e.message) }
  ask({
    title: s.name, wide: true, yes: s.builtIn ? 'Make my own version' : 'Edit', no: 'Close',
    body: [h('p.quiet', {}, s.about), s.builtIn && h('p.quiet', {}, 'This one comes with Swarm and changes with its updates. If you make your own version, turn this one off.'), h('p.lines-kept', {}, s.text),
      !s.builtIn && h('.row', {}, h('button.danger', { type: 'button', onclick: confirm(`Delete "${s.name}"?`, 'It goes from your other devices that share chats too.', 'Delete', 'skill/delete', { id }) }, 'Delete'))],
    async work() { editSkill(s.builtIn ? { name: `My ${s.name.replace(/^./, c => c.toLowerCase())}`, about: s.about, text: s.text } : s); return true },
  })
}
const editSkill = s => ask({
  title: s.id ? 'Change skill' : 'New skill', wide: true,
  body: [field('Name', 'name', { value: s.name || '', required: true, maxLength: 60, placeholder: 'Write a change request' }),
    field('When to use it', 'about', { rows: 2, value: s.about || '', required: true, maxLength: 500, placeholder: "For writing up a change to a server or service before it's made." }, 'Models see these two in every chat, and pick the skill by them. They read the rest once they use it.'),
    field('Instructions', 'text', { rows: 12, value: s.text || '', required: true, maxLength: 20000, placeholder: "1. Ask what's changing and when.\n2. List the risks, and how to undo it." })],
  async work(f) { await send('skill/save', { id: s.id, name: f.get('name'), about: f.get('about'), text: f.get('text') }) },
})

// Devices

function devicesPart() {
  const name = saver(by => send('device/name', by))
  const button = (d, label, title, text, what) => h('button.danger', { onclick: confirm(title, text, label, what, { id: d.id }) }, label)
  return [
    h('label', {}, "Your server's name", h('input', { value: state.deviceName, maxLength: 60, autocomplete: 'off', oninput() { if (this.value.trim()) name.change({ name: this.value }) }, onblur: name.now })),
    state.matrix && h('.card', {}, switchRow('Link my devices automatically', "Every Swarm that's verified in your Matrix account links with this one, with no code to scan.", state.autoLink, on => send('device/auto', { on }))),
    state.devices.map(d => h('.card', {}, h('.row.flat', {}, tile('devices'), h('.grow', {}, h('h3', {}, d.name), h('span.quiet', {}, `${d.reached === true ? 'Connected' : d.reached === false ? 'Not answering' : 'Looking for it'}, ${count(d.models, 'model')}`)),
      d.listed ? button(d, 'Hide', `Hide ${d.name}?`, "It can't use your server any more, and your server can't use its models. Your other devices stay linked with both, so chats can still reach it through them. You can show it again here.", 'device/remove')
        : button(d, 'Unlink', `Unlink ${d.name}?`, "It can't use your server any more, and your server can't use its models.", 'device/remove')),
      switchRow('Same chats, projects and memory on both', null, d.chats, on => send('device/chats', { id: d.id, on })))),
    state.hidden.length > 0 && [part('Hidden devices'), h('.card.list', {}, state.hidden.map(d => h('.item', {}, h('b.grow', {}, d.name), h('button.text', { onclick: act('device/show', { id: d.id }) }, 'Show'),
      button(d, 'Remove', `Remove ${d.name} everywhere?`, 'For a device you no longer have. All your devices that linked with it by themselves drop it. If it was lost or stolen, also sign it out of your Matrix account, and change your API keys. Any you linked with a code have to be unlinked there.', 'device/forget'))))],
    state.hosting > 0 && h('p.link', {}, `Working on ${state.hosting === 1 ? '1 reply' : `${state.hosting} replies`} for a linked device.`),
    state.code ? h('.card', {}, h('p', {}, 'In the Swarm app, go to Settings, Link a device, and scan this or paste the code. It works once, for ten minutes. Only link devices that are yours: a linked device can do everything you can here.'), qr(state.qr), h('input', { value: state.code, readOnly: true, 'aria-label': 'Code', onfocus() { this.select() } }), h('.row', {}, h('button', { onclick: act('link/end') }, 'Cancel')))
      : h('.row', {}, h('button', { onclick: act('link') }, state.matrix ? 'Link with a code' : 'Link a device'), h('button.text', { onclick: joinDevice }, 'I have a code from another device')),
    h('p.quiet', {}, "This browser isn't a device of its own, so it can't share folders, local models or the network it's on. Swarm on that phone or PC can."),
  ]
}
const joinDevice = () => ask({
  title: 'Link with a code', yes: 'Link',
  body: [h('p', {}, 'Only use a code you just copied from your own device. Linked devices share your chats and each other\'s models.'), field("The other device's code", 'code', { required: true })],
  async work(f) { await send('link/join', { code: f.get('code') }) },
})

// Account, looks and the server

const accountPart = () => [matrixCard(),
  h('.card', {}, h('h3', {}, 'This browser'), h('p.quiet', {}, `Signed in as ${state.user}.`), h('.row', {}, h('button', { onclick: async () => { await send('leave').catch(() => {}); signedOut() } }, 'Sign out of this page')))]

const lookPart = () => h('.looks', { role: 'radiogroup', 'aria-label': 'Appearance' }, THEMES.map(([theme, name]) => h('button', { type: 'button', role: 'radio', 'aria-checked': String((state.theme || null) === theme), onclick: () => quietly('look', { theme }) },
  h('span.sample', { 'aria-hidden': 'true' }, theme !== 'dark' && h('span.light', {}, h('i', {}), h('i', {}), h('i', {})), theme !== 'light' && h('span.dark', {}, h('i', {}), h('i', {}), h('i', {}))), name)))
/** The same as in the apps, and kept here so that the next visit starts in it. */
function wear(theme) {
  document.documentElement.classList.toggle('light', theme === 'light')
  document.documentElement.classList.toggle('dark', theme === 'dark')
  try { theme ? localStorage.setItem('swarm theme', theme) : localStorage.removeItem('swarm theme') } catch { /* A private window. */ }
}
// Before the first thing is on screen, which is also where they sign in.
try { wear(localStorage.getItem('swarm theme')) } catch { /* A private window. */ }

const serverPart = () => [
  h('.card', {}, h('.row.flat', {}, h('.grow', {}, h('b', {}, 'Daily limit for tasks and watches'), h('p.quiet', {}, `${state.spent.toLocaleString()} of ${state.limit.toLocaleString()} tokens used today`)), h('button', { onclick: limit }, 'Change'))),
  h('.card', {}, h('h3', {}, 'Time zone'), h('p', {}, state.zone), h('.row', {}, h('button', { onclick: () => ask({ title: 'Time zone', body: h('label', {}, 'Where you are', h('select', { name: 'zone' }, Intl.supportedValuesOf('timeZone').map(z => h('option', { selected: z === state.zone }, z)))), async work(f) { await send('settings', { zone: f.get('zone') }) } }) }, 'Change'))),
  lockCard(),
  h('.card', {}, h('h3', {}, 'Who can see this'), h('p.quiet', {}, `Your chat with ${state.bot} is end-to-end encrypted, so the Matrix server only has scrambled messages. I run on this server and have to open them, though. They, your keys and your tasks are encrypted on its disk, but while I'm running and unlocked, whoever has full control of the server could get at them. The AI provider you pick sees what I send it.`)),
]

const PARTS = { models: modelsPart, tools: toolsPart, skills: skillsPart, devices: devicesPart, account: accountPart, look: lookPart, server: serverPart }
