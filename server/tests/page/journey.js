// Opens Swarm's page in a real browser and goes round it the way a person would:
// adds a model, chats, and visits every place and every part of Settings, on a
// wide window and on a phone with large text. Any error in the page's code, any
// failed request, and anything too wide for the screen fails it.
//
//   ./gradlew -p desktop :server:installDist && cd server/tests/page && npm install && npm test
//
// Pictures of what it saw go in server/tests/page/shots.

const { chromium } = require('playwright')
const { spawn } = require('node:child_process')
const fs = require('node:fs')
const http = require('node:http')
const os = require('node:os')
const path = require('node:path')

const PORT = 8095, MODEL_PORT = 9099
const SERVER = `http://localhost:${PORT}`
const TOKEN = '0123456789abcdef0123456789abcdef'
const MODEL = 'qwen3-coder:30b-instruct-q4_K_M' // A long name, as local ones are.

/** Something that answers like a provider of models. */
const models = http.createServer((request, response) => {
  if (request.method === 'GET') return response.setHeader('Content-Type', 'application/json').end(JSON.stringify({ data: [{ id: MODEL }] }))
  request.resume().on('end', () => {
    response.setHeader('Content-Type', 'text/event-stream')
    const say = (delta, finish = null) => response.write(`data: ${JSON.stringify({ choices: [{ delta, finish_reason: finish }] })}\n\n`)
    say({ content: 'Panels first, then the **inverter**.\n\n| Panel | Watts |\n|---|---|\n| A | 440 |\n\n```python\nprint("hi")\n```\n' })
    say({}, 'stop')
    response.end('data: [DONE]\n\n')
  })
})

const data = fs.mkdtempSync(path.join(os.tmpdir(), 'swarm-page-'))
const lib = path.resolve(__dirname, '../../build/install/swarm/lib')
const env = {
  ...process.env, SWARM_DATA: data, SWARM_PORT: String(PORT), SWARM_SERVER_NAME: 'hive.test', SWARM_PUBLIC_URL: SERVER,
  SWARM_SYNAPSE_URL: 'http://localhost:9', SWARM_HOME_NETWORK: '1', SWARM_AS_TOKEN: `a${TOKEN}`, SWARM_HS_TOKEN: `h${TOKEN}`,
  SWARM_ADMIN_TOKEN: `d${TOKEN}`, SWARM_KEY: `k${TOKEN}`, TZ: 'Australia/Brisbane',
}
for (const name of ['HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy']) delete env[name]

const wrong = []

async function started(server) {
  for (let i = 0; i < 200; i++) {
    if (server.exitCode !== null) break
    try { if ((await fetch(`${SERVER}/health`)).ok) return } catch { /* Not up yet. */ }
    await new Promise(done => setTimeout(done, 300))
  }
  throw new Error("The server didn't start")
}

/** A browser signed in as someone, the way the link the assistant sends in Matrix does it. */
async function signIn(browser, options) {
  const ticket = await fetch(`${SERVER}/internal/ticket`, { method: 'POST', headers: { Authorization: `Bearer d${TOKEN}`, 'Content-Type': 'application/json' }, body: JSON.stringify({ user: '@sam:hive.test' }) }).then(r => r.json())
  const page = await (await browser.newContext(options)).newPage()
  page.setDefaultTimeout(15_000)
  page.on('pageerror', e => wrong.push(`In the page's code: ${e.stack}`))
  page.on('console', m => m.type() === 'error' && wrong.push(`In the console: ${m.text()}`))
  page.on('response', r => r.status() >= 400 && wrong.push(`${r.status()} from ${r.url()}`))
  await page.goto(ticket.url)
  await page.waitForFunction(() => typeof state !== 'undefined' && state?.loaded)
  return page
}

/** Goes somewhere, and checks what's there. */
async function visit(page, shape, place) {
  await page.evaluate(at => go(at), place)
  await page.waitForFunction(() => document.querySelector('main h1, main h2, main textarea'))
  await page.waitForTimeout(400)
  const name = `${shape}-${place.replace(/\W+/g, '-')}`
  await page.screenshot({ path: path.join(__dirname, 'shots', `${name}.png`) })
  const over = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
  if (over > 1) wrong.push(`${name} is ${over} pixels wider than the screen`)
}

async function round(page, shape) {
  const parts = await page.evaluate(() => state.parts.map(p => p.id))
  // A part the apps gained and the page has nothing for would be left out without a word.
  const missing = await page.evaluate(() => state.parts.filter(p => !(p.id in SETTINGS)).map(p => p.title))
  if (missing.length) wrong.push(`The page has nothing for these parts of Settings: ${missing.join(', ')}`)
  const chat = await page.evaluate(() => state.open?.id)
  for (const place of ['chat', 'channels', 'activity', 'projects', 'settings', ...parts.map(id => `settings/${id}`), 'settings/memories']) await visit(page, shape, place)
  if (chat) await visit(page, shape, `chat/${chat}`)
}

async function main() {
  fs.mkdirSync(path.join(__dirname, 'shots'), { recursive: true })
  await new Promise(done => models.listen(MODEL_PORT, '127.0.0.1', done))
  const log = fs.openSync(path.join(data, 'log'), 'w')
  const server = spawn('java', ['-cp', `${lib}/*`, path.join(__dirname, 'Launch.java')], { env, stdio: ['ignore', log, log] })
  let browser
  try {
    await started(server)
    browser = await chromium.launch()

    const wide = await signIn(browser, { viewport: { width: 1280, height: 860 }, colorScheme: 'dark' })
    const api = (what, body) => wide.evaluate(([w, b]) => send(w, b), [what, body])
    await api('provider', { name: 'Home PC', url: `http://127.0.0.1:${MODEL_PORT}/v1`, key: 'x' })
    await wide.waitForFunction(() => state.providers.length)
    await api('model', { provider: await wide.evaluate(() => state.providers[0].id), model: MODEL })
    await wide.evaluate(() => go('chat'))
    await wide.fill('textarea[aria-label=Message]', 'How should I compare these solar panels?')
    await wide.keyboard.press('Enter')
    await wide.waitForFunction(() => state.open && !state.chats[state.open.id].busy && state.open.path.length === 2)
    await wide.waitForSelector('text=Panels first')
    await round(wide, 'wide')

    const phone = await signIn(browser, { viewport: { width: 360, height: 760 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true })
    // As with large text turned on in the browser's settings.
    await phone.evaluate(() => { document.documentElement.style.fontSize = '150%' })
    await round(phone, 'phone')
  } finally {
    await browser?.close()
    server.kill()
    models.close()
    if (wrong.length) console.log(fs.readFileSync(path.join(data, 'log'), 'utf8').slice(-4000))
  }
}

main().catch(e => { wrong.push(e.stack) }).finally(() => {
  if (wrong.length) { console.error([...new Set(wrong)].join('\n')); process.exit(1) }
  console.log('The page did everything asked of it.')
})
