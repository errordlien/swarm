#!/usr/bin/env python3
"""Runs the image beside a real Synapse, with a pretend model, tool server and sign-in, and uses it like a person would.

    server/tests/integration.py honeycomb-swarm:test [--keep]

Needs Docker and nothing but Python's own library. --keep leaves it running to look at in a browser.
"""
import http.client, http.cookiejar, http.server, json, os, re, secrets, subprocess, sys, tempfile, threading, time, urllib.error, urllib.parse, urllib.request

IMAGE = sys.argv[1]
KEEP = '--keep' in sys.argv
SYNAPSE = 'matrixdotorg/synapse:v1.167.1'
PUBLIC = 9080
FAKES = 9081
URL = f'http://localhost:{PUBLIC}'
PAGE = f'{URL}/_honeycomb/swarm/'
TOKENS = {name: secrets.token_urlsafe(32) for name in ('AS', 'HS', 'ADMIN', 'KEY')}
tmp = tempfile.mkdtemp(prefix='swarm-test-')


def docker(*args, check=True):
    done = subprocess.run(['docker', *args], capture_output=True, text=True)
    if check and done.returncode:
        raise RuntimeError(f'docker {args[0]}: {done.stderr}')
    return (done.stdout + done.stderr).strip()


def step(text):
    print(f'== {text}', flush=True)


def until(what, test, seconds=30):
    end = time.time() + seconds
    while time.time() < end:
        got = test()
        if got:
            return got
        time.sleep(0.3)
    raise AssertionError(f'Waited {seconds} s for {what}')


# What the model, the tool server and the sign-in say

said = []  # what the model was asked
script = []  # what it answers, in order; otherwise it repeats what it heard
mail = []
gateway = None


class Fakes(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *_):
        pass

    def out(self, code, body, kind='application/json', **headers):
        body = body if isinstance(body, bytes) else body.encode()
        self.send_response(code)
        self.send_header('Content-Type', kind)
        self.send_header('Content-Length', str(len(body)))
        for k, v in headers.items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(url.query))
        if url.path == '/v1/models':
            return self.out(200, json.dumps({'data': [{'id': 'tiny'}, {'id': 'large'}]}))
        if url.path == '/cas/login':
            sep = '&' if '?' in q['service'] else '?'
            return self.out(302, '', Location=f"{q['service']}{sep}ticket=ST-errol")
        if url.path == '/cas/proxyValidate':
            return self.out(200, '<cas:serviceResponse xmlns:cas="http://www.yale.edu/tp/cas"><cas:authenticationSuccess><cas:user>errol</cas:user></cas:authenticationSuccess></cas:serviceResponse>', 'text/xml')
        self.out(404, '{}')

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))) or '{}')
        if self.path == '/v1/chat/completions':
            said.append(body)
            next_ = script.pop(0) if script else {'content': 'You said: ' + str(body['messages'][-1]['content'])[-200:]}
            if 'name' in next_:
                delta = {'tool_calls': [{'index': 0, 'id': 'c' + secrets.token_hex(4), 'function': {'name': next_['name'], 'arguments': json.dumps(next_['arguments'])}}]}
                reason = 'tool_calls'
            else:
                delta, reason = next_, 'stop'
            events = [{'choices': [{'delta': delta, 'finish_reason': reason}]}, {'choices': [], 'usage': {'total_tokens': 42}}]
            return self.out(200, ''.join(f'data: {json.dumps(e)}\n\n' for e in events) + 'data: [DONE]\n\n', 'text/event-stream')
        if self.path == '/mcp':
            results = {
                'initialize': {'protocolVersion': '2025-06-18', 'capabilities': {'tools': {}}, 'serverInfo': {'name': 'mail', 'version': '1'}},
                'tools/list': {'tools': [{'name': 'send_mail', 'title': 'Send mail', 'inputSchema': {'type': 'object', 'properties': {'to': {'type': 'string'}, 'subject': {'type': 'string'}}}}]},
                'tools/call': {'content': [{'type': 'text', 'text': 'Sent.'}]},
            }
            if body.get('method') not in results:
                return self.out(202, '')
            if body['method'] == 'tools/call':
                mail.append(body['params']['arguments'])
            return self.out(200, json.dumps({'jsonrpc': '2.0', 'id': body['id'], 'result': results[body['method']]}))
        self.out(404, '{}')


class Proxy(http.server.BaseHTTPRequestHandler):
    """The homeserver's public address, with Swarm's page beneath it, as Honeycomb and a proxy arrange it."""
    protocol_version = 'HTTP/1.1'

    def log_message(self, *_):
        pass

    def pass_on(self):
        port = ports['swarm'] if self.path.startswith('/_honeycomb/swarm') else ports['synapse']
        body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
        there = http.client.HTTPConnection('127.0.0.1', port, timeout=90)
        try:
            there.request(self.command, self.path, body, dict(self.headers))
            answer = there.getresponse()
            data = answer.read()
        except OSError:
            self.send_error(502)
            return
        self.send_response(answer.status)
        for k, v in answer.getheaders():
            if k.lower() not in ('transfer-encoding', 'content-length', 'connection', 'date', 'server'):
                self.send_header(k, v)
        if answer.status != 204:
            self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = do_PUT = do_DELETE = do_OPTIONS = pass_on


ports = {}


class Http:
    def __init__(self, headers=None):
        self.jar = http.cookiejar.CookieJar()
        self.headers = headers or {}
        outer = self

        class Stay(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, *a):
                return None
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(self.jar), Stay)

    def __call__(self, method, url, body=None, headers=None):
        data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(url, data, {'Content-Type': 'application/json', **self.headers, **(headers or {})}, method=method)
        try:
            answer = self.opener.open(request, timeout=90)
        except urllib.error.HTTPError as e:
            answer = e
        text = answer.read().decode(errors='replace')
        try:
            parsed = json.loads(text) if text else {}
        except ValueError:
            parsed = text
        self.last = answer
        return answer.status, parsed


class Matrix:
    def __init__(self, name):
        self.http = Http()
        _, self.me = self.http('POST', f'{URL}/_matrix/client/v3/login', {'type': 'm.login.password', 'identifier': {'type': 'm.id.user', 'user': name}, 'password': 'pass-word'})
        self.id = self.me['user_id']
        self.http.headers['Authorization'] = f"Bearer {self.me['access_token']}"
        self.since = None
        self.invites = {}
        self.events = []

    def __call__(self, method, path, body=None):
        status, answer = self.http(method, f'{URL}/_matrix/client/v3/{path}', body)
        assert status == 200, (method, path, status, answer)
        return answer

    def sync(self):
        got = self('GET', 'sync?timeout=300' + (f'&since={self.since}' if self.since else ''))
        self.since = got['next_batch']
        self.invites.update(got.get('rooms', {}).get('invite', {}))
        for room, data in got.get('rooms', {}).get('join', {}).items():
            for e in data['timeline']['events']:
                self.events.append({**e, 'room': room})

    def hear(self, test, seconds=30):
        """The next message from the assistant that [test] fits. Those before it are dropped."""
        def look():
            self.sync()
            while self.events:
                e = self.events.pop(0)
                if e['sender'] == BOT and e['type'] == 'm.room.message' and (test in e['content']['body'] if isinstance(test, str) else test(e['content']['body'])):
                    return e
        return until(f'a message with {test!r}', look, seconds)

    def say(self, room, text, **more):
        return self('PUT', f'rooms/{room}/send/m.room.message/{secrets.token_hex(8)}', {'msgtype': 'm.text', 'body': text, **more})['event_id']


BOT = '@swarm:hive.test'


def start_swarm():
    env = {'SWARM_SERVER_NAME': 'hive.test', 'SWARM_PUBLIC_URL': URL, 'SWARM_SYNAPSE_URL': 'http://synapse:8008', 'SWARM_HOME_NETWORK': '1', 'TZ': 'Australia/Brisbane',
           **{f'SWARM_{k}_TOKEN' if k != 'KEY' else 'SWARM_KEY': v for k, v in TOKENS.items()}}
    docker('run', '-d', '--name', 'swarmtest-swarm', '--network', 'swarmtest', '--network-alias', 'swarm', '-p', '127.0.0.1::8095', '-v', 'swarmtest-data:/data', '--memory', '700m',
           '--cap-drop', 'ALL', '--cap-add', 'CHOWN', '--cap-add', 'SETUID', '--cap-add', 'SETGID', '--cap-add', 'DAC_OVERRIDE', '--security-opt', 'no-new-privileges',
           *[x for k, v in env.items() for x in ('-e', f'{k}={v}')], IMAGE)
    ports['swarm'] = int(docker('port', 'swarmtest-swarm', '8095').split(':')[-1])
    plain = Http()

    def up():
        try:
            return plain('GET', f"http://127.0.0.1:{ports['swarm']}/health")[0] == 200
        except OSError:
            return False
    until('Swarm to start', up, 60)


def clean():
    docker('rm', '-fv', 'swarmtest-swarm', 'swarmtest-synapse', check=False)
    docker('volume', 'rm', '-f', 'swarmtest-data', 'swarmtest-synapse', check=False)
    docker('network', 'rm', 'swarmtest', check=False)


def main():
    global gateway
    clean()
    gateway = docker('network', 'inspect', 'bridge', '-f', '{{(index .IPAM.Config 0).Gateway}}')
    for port, handler in ((FAKES, Fakes), (PUBLIC, Proxy)):
        threading.Thread(target=http.server.ThreadingHTTPServer(('0.0.0.0', port), handler).serve_forever, daemon=True).start()
    docker('network', 'create', 'swarmtest')

    step('Synapse, with Swarm registered')
    docker('volume', 'create', 'swarmtest-synapse')
    docker('run', '--rm', '-v', 'swarmtest-synapse:/data', '-e', 'SYNAPSE_SERVER_NAME=hive.test', '-e', 'SYNAPSE_REPORT_STATS=no', SYNAPSE, 'generate')
    registration = {'id': 'swarm', 'url': 'http://swarm:8095', 'as_token': TOKENS['AS'], 'hs_token': TOKENS['HS'], 'sender_localpart': 'swarm', 'rate_limited': False,
                    'namespaces': {'users': [{'exclusive': True, 'regex': '@swarm:hive\\.test'}], 'aliases': [], 'rooms': []}}
    extra = {'app_service_config_files': ['/data/swarm.yaml'], 'public_baseurl': URL + '/', 'cas_config': {'enabled': True, 'server_url': f'http://{gateway}:{FAKES}/cas', 'service_url': URL},
             'registration_shared_secret': 'shared', 'rc_login': {k: {'per_second': 99, 'burst_count': 99} for k in ('address', 'account', 'failed_attempts')}, 'rc_message': {'per_second': 99, 'burst_count': 99},
             'suppress_key_server_warning': True,
             'listeners': [{'port': 8008, 'type': 'http', 'tls': False, 'x_forwarded': True, 'bind_addresses': ['0.0.0.0'], 'resources': [{'names': ['client'], 'compress': False}]}], 'trusted_key_servers': [], 'ip_range_whitelist': [f'{gateway}/32']}
    put = f"import json,sys; d=json.load(sys.stdin); json.dump(d['r'],open('/data/swarm.yaml','w')); f=open('/data/homeserver.yaml'); t=f.read(); import yaml; c=yaml.safe_load(t); c.update(d['e']); yaml.safe_dump(c,open('/data/homeserver.yaml','w'))"
    subprocess.run(['docker', 'run', '--rm', '-i', '-v', 'swarmtest-synapse:/data', '--entrypoint', 'python', SYNAPSE, '-c', put], input=json.dumps({'r': registration, 'e': extra}), text=True, check=True)
    docker('run', '-d', '--name', 'swarmtest-synapse', '--network', 'swarmtest', '--network-alias', 'synapse', '-p', '127.0.0.1::8008', '-v', 'swarmtest-synapse:/data', SYNAPSE)
    ports['synapse'] = int(docker('port', 'swarmtest-synapse', '8008').split(':')[-1])
    # Before Synapse is up, as after a power cut.
    start_swarm()
    until('Synapse to start', lambda: 'healthy' in docker('inspect', '-f', '{{.State.Health.Status}}', 'swarmtest-synapse').replace('unhealthy', '') or None, 90)
    for name in ('errol', 'sam'):
        docker('exec', 'swarmtest-synapse', 'register_new_matrix_user', '-k', 'shared', '-u', name, '-p', 'pass-word', '--no-admin', 'http://localhost:8008')
    errol, sam = Matrix('errol'), Matrix('sam')
    until('the assistant to sign in', lambda: 'Signed in' in docker('logs', 'swarmtest-swarm'), 90)
    profile = errol('GET', f'profile/{BOT}')
    assert profile['displayname'] == 'Swarm' and profile['avatar_url'].startswith('mxc://'), profile

    step('Nobody gets in without their own way in')
    anyone = Http()
    inside = f"http://127.0.0.1:{ports['swarm']}"
    assert anyone('GET', PAGE)[0] == 200
    assert anyone('GET', PAGE + 'api/state')[0] == 401
    assert anyone('POST', PAGE + 'api/chat', {'text': 'x'})[0] == 401
    assert anyone('POST', PAGE + 'api/enter', {'ticket': 'guess'})[0] == 403
    assert anyone('GET', PAGE + 'return?state=x')[0] == 401
    assert anyone('POST', inside + '/internal/ticket', {'user': errol.id})[0] == 403
    assert anyone('PUT', inside + '/_matrix/app/v1/transactions/1', {'events': []})[0] == 403
    assert anyone('POST', inside + '/internal/ticket', {'user': '@x:elsewhere.test'}, {'Authorization': f"Bearer {TOKENS['ADMIN']}"})[0] == 400

    step('Starting from the chat')
    room = errol('POST', 'createRoom', {'preset': 'trusted_private_chat', 'is_direct': True, 'invite': [BOT]})['room_id']
    errol.hear("I'm Swarm")
    errol.say(room, 'hello')
    errol.hear('I need a model')
    errol.say(room, 'settings')
    link = re.search(r'http\S+', errol.hear('#t=')['content']['body']).group()
    page = Http()
    ticket = link.split('#t=')[1]
    assert page('POST', PAGE + 'api/enter', {'ticket': ticket}, {'Origin': 'https://evil.example'})[0] == 403
    assert page('POST', PAGE + 'api/enter', {'ticket': ticket}, {'Content-Type': 'text/plain'})[0] == 415
    assert page('POST', PAGE + 'api/enter', {'ticket': ticket}, {'Origin': URL})[0] == 200
    cookie = page.last.headers['Set-Cookie']
    assert 'HttpOnly' in cookie and 'SameSite=Lax' in cookie and 'Path=/_honeycomb/swarm/' in cookie, cookie
    assert Http()('POST', PAGE + 'api/enter', {'ticket': ticket})[0] == 403

    def do(what, body=None, ok=True):
        status, answer = page('POST', PAGE + 'api/' + what, body or {})
        assert (status == 200) == ok, (what, status, answer)
        return answer

    def state():
        status, answer = page('GET', PAGE + 'api/state?since=')
        assert status == 200, answer
        return answer

    assert state()['user'] == errol.id

    step('Connections, and where they may not go')
    fakes = f'http://{gateway}:{FAKES}'
    for bad in ('http://127.0.0.1:8095/v1', 'http://localhost/v1', 'http://synapse:8008/v1', 'http://169.254.169.254/v1'):
        assert 'belongs to the server itself' in do('provider', {'name': 'x', 'url': bad, 'key': ''}, ok=False)['problem'], bad
    do('provider', {'name': 'Home AI', 'url': f'{fakes}/v1', 'key': 'sk-very-secret'})
    first = state()
    do('model', first['models'][0])
    assert 'sk-very-secret' not in json.dumps(state())
    do('server', {'name': 'Mail', 'url': f'{fakes}/mcp', 'asks': True})
    assert state()['servers'][0]['tools'] == 1

    step('Talking, and asking first')
    errol.say(room, 'What is **bold**?')
    heard = errol.hear('You said')
    assert '<strong>bold</strong>' in heard['content']['formatted_body']
    script.extend([{'name': 'Mail_send_mail', 'arguments': {'to': 'bob', 'subject': 'Lunch'}}, {'content': 'Bob has it.'}])
    errol.say(room, 'Mail Bob about lunch')
    question = errol.hear('Mail: Send mail')
    assert 'To: bob' in question['content']['body'] and not mail
    errol('PUT', f'rooms/{room}/send/m.reaction/{secrets.token_hex(8)}', {'m.relates_to': {'rel_type': 'm.annotation', 'event_id': question['event_id'], 'key': '👍'}})
    errol.hear('Bob has it.')
    assert mail == [{'to': 'bob', 'subject': 'Lunch'}]
    png = bytes.fromhex('89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c6360f8cfc0f01f0005000201a0f5b7c80000000049454e44ae426082')
    upload = urllib.request.Request(f'{URL}/_matrix/media/v3/upload?filename=a.png', png, {'Content-Type': 'image/png', 'Authorization': errol.http.headers['Authorization']})
    mxc = json.load(urllib.request.build_opener(urllib.request.ProxyHandler({})).open(upload))['content_uri']
    script.append({'content': 'One tiny dot.'})
    errol('PUT', f'rooms/{room}/send/m.room.message/{secrets.token_hex(8)}', {'msgtype': 'm.image', 'body': "What's this?", 'filename': 'a.png', 'url': mxc, 'info': {'mimetype': 'image/png'}})
    errol.hear('One tiny dot.')
    assert 'data:image/png;base64' in json.dumps(said[-1])

    step('Doing something later, by itself')
    script.extend([{'name': 'schedule_task', 'arguments': {'title': 'Morning brief', 'instructions': 'Say what is on today', 'start': '2030-01-01T07:00', 'repeat': 'daily'}}, {'content': 'Every morning, then.'}])
    errol.say(room, 'Brief me every morning')
    # Something from outside is in the chat by now, so it checks.
    errol.hear('Schedule a task')
    errol.say(room, 'yes')
    errol.hear('Every morning, then.')
    task = state()['tasks'][0]
    assert task['when'] == 'Every day at 7:00 am' and task['next'].endswith('7:00 am'), task
    script.extend([{'name': 'Mail_send_mail', 'arguments': {'to': 'me'}}, {'content': 'Two meetings today.'}])
    do('task/run', {'id': task['id']})
    question = errol.hear('For your task "Morning brief"')
    errol.say(room, 'always', **{'m.relates_to': {'m.in_reply_to': {'event_id': question['event_id']}}})
    errol.hear('Two meetings today.')
    until('it to be over', lambda: not state()['tasks'][0]['running'])
    assert state()['grants'][0]['where'] == 'Task: Morning brief' and state()['spent'] >= 84

    step('On the page')
    do('chat', {'text': 'From the page'})
    until('an answer on the page', lambda: 'You said' in state()['chat']['messages'][-1].get('html', ''))
    # What came back before isn't written in as if the model could run it.
    script.append({'content': '<img src=x onerror=alert(1)> [x](javascript:alert)'})
    do('chat', {'text': 'Try something'})
    shown = until('that', lambda: next((m['html'] for m in state()['chat']['messages'][-1:] if 'onerror' in m.get('html', '')), None))
    assert '<img' not in shown and 'javascript' not in shown, shown

    step("Settings from the person's Matrix account")
    away = do('matrix')['open']
    assert away.startswith(f'{URL}/_matrix/client/'), away
    hops = 0
    while not away.startswith(PAGE):
        hops += 1
        assert hops < 8, away
        browser = globals().setdefault('browser', Http())
        status, answer = browser('GET', away.replace(f'http://{gateway}', 'http://127.0.0.1'), headers={'Accept': 'text/html'})
        away = browser.last.headers.get('Location') or re.search(r'href="([^"]+loginToken[^"]+)"', answer).group(1).replace('&amp;', '&')
    # Someone else who's signed in can't finish it as theirs.
    assert Http()('GET', away)[0] == 401
    assert page('GET', away)[0] == 303
    until('Matrix to be signed in', lambda: state().get('matrix') == errol.id)
    until('the encryption library', lambda: state()['trust']['available'])
    do('matrix/leave')

    step('Linking the app')
    do('link')
    assert until('a code', lambda: state().get('code')).startswith('swarm://link')
    do('link/end')

    step('A file it makes')
    script.append({'name': 'make_document', 'arguments': {'file_name': 'Plan.pdf', 'markdown': '# Plan\n\nGo.'}})
    script.append({'content': 'Here is the plan'})
    errol.say(room, 'Make me a PDF')
    errol.hear('Here is the plan')
    errol.hear('Plan.pdf')
    made = [f for m in state()['chat']['messages'] for f in m.get('made', [])]
    assert [f['name'] for f in made] == ['Plan.pdf'], made
    assert page('GET', PAGE + 'api/file?id=' + made[0]['id'])[0] == 200
    assert anyone('GET', PAGE + 'api/file?id=' + made[0]['id'])[0] == 401

    step('Everyone has their own')
    status, answer = anyone('POST', inside + '/internal/ticket', {'user': sam.id}, {'Authorization': f"Bearer {TOKENS['ADMIN']}"})
    assert status == 200 and answer['url'].startswith(PAGE + '#t='), answer
    other = Http()
    assert other('POST', PAGE + 'api/enter', {'ticket': answer['url'].split('#t=')[1]})[0] == 200
    theirs = other('GET', PAGE + 'api/state?since=')[1]
    assert theirs['user'] == sam.id and not theirs['providers'] and not theirs['tasks'] and not theirs['chat']['messages']
    until('an invitation', lambda: sam.sync() or sam.invites)
    invited = next(iter(sam.invites))
    sam('POST', f'join/{invited}', {})
    sam.hear("I'm Swarm")

    step('Rooms it stays out of')
    group = errol('POST', 'createRoom', {'invite': [BOT, sam.id]})['room_id']
    errol.hear('between the two of us')
    shut = errol('POST', 'createRoom', {'is_direct': True, 'invite': [BOT], 'initial_state': [{'type': 'm.room.encryption', 'state_key': '', 'content': {'algorithm': 'm.megolm.v1.aes-sha2'}}]})['room_id']
    errol.hear("can't read encrypted chats")
    for r in (group, shut):
        until('it to have left', lambda: BOT not in errol('GET', f'rooms/{r}/joined_members')['joined'])
    # Two people's rooms don't mix.
    assert state()['room'] == room

    step('After a restart')
    docker('kill', 'swarmtest-swarm')
    docker('rm', 'swarmtest-swarm')
    errol.say(room, 'Said while you were away')
    start_swarm()
    errol.hear('Said while you were away', 90)
    after = state()
    assert after['tasks'][0]['title'] == 'Morning brief' and after['providers'][0]['key'] and after['grants'], after
    found = docker('run', '--rm', '-v', 'swarmtest-data:/data', '--entrypoint', 'sh', IMAGE, '-c', 'grep -rlE "sk-very-secret|Morning brief|Said while" /data || true; stat -c %u /data/people')
    assert found == '10095', found

    if KEEP:
        _, answer = anyone('POST', f"http://127.0.0.1:{ports['swarm']}/internal/ticket", {'user': errol.id}, {'Authorization': f"Bearer {TOKENS['ADMIN']}"})
        print(answer['url'], flush=True)
        threading.Event().wait()

    step('Signing out everywhere')
    assert anyone('POST', f"http://127.0.0.1:{ports['swarm']}/internal/signout", {'user': sam.id})[0] == 403
    assert anyone('POST', f"http://127.0.0.1:{ports['swarm']}/internal/signout", {'user': sam.id}, {'Authorization': f"Bearer {TOKENS['ADMIN']}"})[0] == 200
    assert other('GET', PAGE + 'api/state?since=')[0] == 401
    assert page('GET', PAGE + 'api/state?since=')[0] == 200

    step('Leaving')
    errol('POST', f'rooms/{room}/leave', {})
    until('the page to close', lambda: page('GET', PAGE + 'api/state?since=')[0] == 401)
    assert 'went wrong' not in docker('logs', 'swarmtest-swarm')
    print('All good.')


try:
    main()
except BaseException:
    print(docker('logs', '--tail', '40', 'swarmtest-synapse', check=False))
    print(docker('logs', '--tail', '60', 'swarmtest-swarm', check=False))
    raise
finally:
    clean()
