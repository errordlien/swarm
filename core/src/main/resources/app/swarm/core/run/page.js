// The code runs in a worker, and can keep it so busy that nothing it sends would leave. This page is still free then,
// so it passes on what the code printed, in order, and how it ended.
let last = Promise.resolve()
let printed = [], asked = false
const post = (path, body) => { last = last.then(() => fetch(path, { method: 'POST', body })) }
const pass = () => { asked = false; if (printed.length) post('printed', new Blob(printed)); printed = [] }
const fail = (e) => post('failed', String(e?.message || 'The worker did not start.'))
try {
  const worker = new Worker('worker.js', { type: 'module' })
  worker.onerror = fail
  worker.onmessage = ({ data }) => {
    if (data instanceof Uint8Array) {
      printed.push(data)
      if (!asked) { asked = true; setTimeout(pass, 50) }
    } else { pass(); post(data.end, data.body) }
  }
} catch (e) { fail(e) }
