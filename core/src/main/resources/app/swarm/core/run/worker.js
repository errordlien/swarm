// Runs one piece of code, given in `job`, and hands what comes of it back to the app that serves this.
const post = (path, body = '') => fetch(path, { method: 'POST', body })

// The app keeps this much, and one more says there was more.
let room = 100001
function print(bytes) {
  if (room > 0) postMessage(bytes.slice(0, room))
  room -= bytes.length
  return bytes.length
}
const line = (...all) => print(new TextEncoder().encode(all.map((v) => {
  if (typeof v === 'string') return v
  if (v instanceof Error) return v.stack || String(v)
  try { return JSON.stringify(v, (_, x) => typeof x === 'bigint' ? `${x}n` : x) ?? String(v) } catch { return String(v) }
}).join(' ') + '\n'))

async function javascript(code) {
  for (const way of ['log', 'info', 'warn', 'error', 'debug', 'table']) console[way] = line
  await post('started')
  try {
    await new (async () => {}).constructor(code)()
    return 0
  } catch (e) {
    line(e)
    return 1
  }
}

async function python(job) {
  const { loadPyodide } = await import('./pyodide.mjs')
  const py = await loadPyodide({ indexURL: './', env: { HOME: '/work', MPLBACKEND: 'agg' } })
  py.FS.mkdirTree('/work')
  for (let i = 0; i < job.files.length; i++) {
    const data = new Uint8Array(await (await fetch(`file?${i}`)).arrayBuffer())
    py.FS.writeFile('/work/' + job.files[i], data)
  }
  // It reads the imports, and only finds packages in the list that came with Python.
  const quiet = { messageCallback() {}, errorCallback() {} }
  await py.loadPackagesFromImports(job.code, quiet)
  const wants = job.packages.filter((name) => !(name in py.loadedPackages))
  if (wants.length) await py.loadPackage(wants, quiet)
  py.setStdout({ write: print, isatty: false })
  py.setStderr({ write: print, isatty: false })
  py.setStdin({ error: true })
  py.FS.writeFile('/run.py', await (await fetch('run.py')).text())
  py.FS.writeFile('/code.py', job.code)
  await post('started')
  const exit = py.runPython("import sys; sys.path.insert(0, '/'); import run; run.main()")
  const made = JSON.parse(py.runPython('run.made()'))
  for (const [i, path] of made.files.entries()) await post(`made?${i}`, py.FS.readFile(path))
  return { exit, files: made.files.map((p) => p.slice('/work/'.length)), left: made.left }
}

try {
  const job = await (await fetch('job')).json()
  const done = job.language === 'python' ? await python(job) : { exit: await javascript(job.code), files: [], left: [] }
  postMessage({ end: 'done', body: JSON.stringify(done) })
} catch (e) {
  postMessage({ end: 'failed', body: String(e?.message || e) })
}
