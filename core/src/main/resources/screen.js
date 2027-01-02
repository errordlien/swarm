'use strict'
// Talks to a tool server's own screen, which runs boxed in and can't see anything of Swarm (MCP Apps).

/**
 * [frame] holds the screen, and [screen] is what it's about. [host] has what Swarm does for it:
 * agree(text), service({ method, params, agreed }), open(url), draft(text) and size(height).
 * Returns what to call when it's closed.
 */
function hostScreen(frame, screen, host) {
  const MOST = 8
  const allowed = new Set()
  let going = 0, shown = false, drafted = false
  const tell = message => frame.contentWindow?.postMessage({ jsonrpc: '2.0', ...message }, '*')
  const words = content => (Array.isArray(content) ? content : [content]).filter(c => c?.type === 'text' && typeof c.text === 'string').map(c => c.text).join('\n').slice(0, 20000)
  async function service(method, params) {
    const key = JSON.stringify([method, params.name])
    const first = await host.service({ method, params, agreed: allowed.has(key) })
    if (!first.agree) return first.result
    const input = JSON.stringify(params.arguments ?? {}, null, 1)
    if (!await host.agree(`${screen.from}'s screen wants to use "${first.agree}".\n\n${input.length > 1500 ? `${input.slice(0, 1500)}… (${input.length} characters in all)` : input}\n\nAllow this while the screen is open?`)) throw new Error('The person said no.')
    allowed.add(key)
    return (await host.service({ method, params, agreed: true })).result
  }
  const does = {
    ping: () => ({}),
    // It starts over when it's loaded again.
    'ui/initialize': () => (shown = false, {
      protocolVersion: '2026-01-26', hostInfo: { name: 'Swarm', version: '1.0.0' },
      hostCapabilities: { openLinks: {}, serverTools: {}, serverResources: {}, message: { text: {} } },
      hostContext: { theme: host.dark ? 'dark' : 'light', displayMode: 'inline', availableDisplayModes: ['inline'], locale: navigator.language, timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone, toolInfo: { tool: { name: screen.tool, inputSchema: { type: 'object' } } } },
    }),
    'tools/call': p => service('tools/call', { name: String(p.name), arguments: p.arguments ?? {} }),
    'resources/read': p => service('resources/read', { uri: String(p.uri) }),
    'ui/request-display-mode': () => ({ mode: 'inline' }),
    'ui/open-link': async p => {
      const url = new URL(String(p.url))
      if (url.protocol !== 'https:') throw new Error('Only https links can be opened.')
      if (!await host.agree(`${screen.from}'s screen wants to open this page:\n\n${url.href.slice(0, 2000)}`)) return { isError: true }
      await host.open(url.href)
      return {}
    },
    // It's the person who says things here, so it only gets as far as their message box.
    'ui/message': async p => {
      const text = words(p.content).trim()
      if (!text) throw new Error('There was no text in it.')
      if (drafted && !await host.agree(`${screen.from}'s screen wants to add to your message:\n\n${text.slice(0, 1500)}`)) return { isError: true }
      drafted = true
      await host.draft(text)
      return {}
    },
  }
  async function hear(event) {
    const m = event.data
    if (event.source !== frame.contentWindow || m?.jsonrpc !== '2.0' || typeof m.method !== 'string') return
    if (m.id === undefined) {
      if (m.method === 'ui/notifications/initialized' && !shown) {
        shown = true
        tell({ method: 'ui/notifications/tool-input', params: { arguments: screen.input } })
        tell({ method: 'ui/notifications/tool-result', params: screen.result })
      }
      const height = Number(m.params?.height)
      if (m.method === 'ui/notifications/size-changed' && height > 0) host.size?.(Math.ceil(height))
      return
    }
    const no = (code, message) => tell({ id: m.id, error: { code, message } })
    if (!Object.hasOwn(does, m.method)) return no(-32601, "Swarm doesn't do that.")
    if (going >= MOST) return no(-32000, 'Too much at once.')
    going++
    try { tell({ id: m.id, result: await does[m.method](m.params ?? {}) ?? {} }) } catch (e) { no(-32000, e.message) } finally { going-- }
  }
  window.addEventListener('message', hear)
  return () => { window.removeEventListener('message', hear); tell({ id: 'close', method: 'ui/resource-teardown', params: {} }) }
}
