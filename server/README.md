# Swarm for a server

Swarm without a screen: an always-on assistant for each person on a Matrix server. They write to it in an ordinary Matrix chat, from Nectar or any other app, and it can do things later or regularly and message them about it.

[Honeycomb](https://github.com/errordlien/Honeycomb) runs it as a container and fills in everything below. It isn't made to be set up by hand.

## What it does

- **Chat.** `@swarm:<your server>` is one account, and everyone has their own private chat with it. There's one conversation that carries on, with notes about the person kept between chats.
- **Tasks.** "Every weekday at 7, tell me what's on" becomes a task. When it runs, the model gets only the task's own instructions and what it sent last time. The answer is sent as a message, so it notifies like any other. A task can also be told to stay quiet unless something is worth saying.
- **Notifications.** What's worth knowing goes to the person's Swarm apps, and wakes their phones through Honeycomb's push gateway (Sygnal) or UnifiedPush. Only the fact that there's something goes that way. Once a phone hears of it, the same message in the Matrix chat is sent without a sound.
- **Pausing.** One switch under Activity, here or in an app, holds tasks, watches, threads and reading for memory.
- **Asking first.** Before a tool is used, the person gets a message showing exactly what would be sent. They answer yes, no or always, with a reply or an emoji. "Always" counts for that one tool, in the chat or in that one task, and can be taken back. Tasks ask even for tools that may run freely in the chat. No answer in 12 hours means no. Under Connections, **Tools** shows what each tool server has, and sets each tool, or all of them, to run without asking in the chat, ask, or be off.
- **The page.** At `/_honeycomb/swarm/` on the homeserver's address is Swarm as it is in the apps: every chat with its threads, search, files, edits and earlier answers, the models to pick from, projects and channels with their documents, files and watches, and everything remembered about the person. Each browser tab looks at its own chat, and follows along as it's written. Settings has the same parts as in the apps (models, tools, instructions and memory, skills, devices, account and appearance), and one more for the server itself. Tasks are under Activity. The AI's browser can be watched and used there as well: the page asks for one picture after another, and sends on what the person presses and types, which is kept nowhere. What a browser can't do stays with the apps: share folders, local models or the network it's on, and run the AI's browser on a PC. The way in is a Matrix sign-in, or a one-time link from the chat (say "settings") or from Honeycomb. A web page that a model makes is shown in a sandboxed frame, which can't reach this page or its sign-in.
- **Keys from Proton Pass.** Under Connections, or in the Swarm app, a person can connect their own Proton Pass with an access token. A service's key can then stay there, as `pass://Vault/Item/password`. Each person has a sign-in of their own, in memory and a temporary folder that only opens with a key in memory. Proton's tool is downloaded from proton.me to `/data/proton-pass` when the first one connects, so the server has to reach proton.me.
- **Watches.** A watch in a channel or project of the Swarm app can be given to this server ("Runs on"), when it's linked and shares chats. It then runs without a phone or PC. Its reports go in its channel and in the Matrix chat, and its questions in the Matrix chat. While the assistant is locked it waits. Afterwards it runs once if it was due in the last 12 hours, however many times it missed.
- **The Swarm app.** Linked by itself once both are verified in the person's Matrix account, or with a code, like any two devices with Swarm. Either side can hide the other. The chat then shows up there, and chats there can use what's connected here.

## Limits it keeps to

- Tasks and watches may together use 500,000 tokens a day for each person until they change it. After that they wait until tomorrow. A task that fails three times in a row is paused.
- It has no commands, and no files to work with but the ones it's sent and the ones it makes.
- Files it makes (Word, Excel, PowerPoint, PDF) are sent in the chat, and can be saved from the page.
- It can't reach its own container's network or anything on the server itself. It reaches the home network only with `SWARM_HOME_NETWORK=1`. See `Rules.kt`.
- If it's stopped in the middle of a task, it says so and doesn't start again by itself, in case part of it was done.

## Who can see what

The chat with the assistant is end-to-end encrypted, files too, so Synapse only has scrambled messages. Reactions and who writes when aren't hidden, as in any Matrix chat. The assistant opens the messages to answer them, so while it runs it has the keys in memory. They're never saved: at each start it's a new Matrix device, and `/data/identity` vouches for that. A message sent while it's restarting can't be opened, and it asks for that one again.

What it keeps is encrypted on the disk (AES-256-GCM) with a random key for each person. That key is only in memory. `door.json` in their folder has copies of it, each locked with something the disk doesn't have:

- **Their Matrix account.** A secret made from the account's settings key, which only their signed-in and verified apps have. An app hands it over at `/internal/link`, by way of Honeycomb, whenever it finds the assistant locked.
- **Honeycomb.** A random secret that Honeycomb holds in memory, and on its own disk behind the machine's TPM if it has one (`SWARM_HONEYCOMB_URL`). It's what opens the assistant after a restart without anyone doing anything. A person can turn it off on the page, and then only their own apps do that.
- **Their browsers and their recovery code**, if they made one on the page.

Until an app or a browser of theirs has signed in once, the key is made from `SWARM_KEY`, or locked with it. After that, `SWARM_KEY` opens nothing of theirs, and everything has been encrypted again. Backups from before still open with the old key.

While an assistant is locked it says so in the chat if that lasts more than five minutes, holds on to what they write (up to 50 messages, still encrypted, in memory), and their tasks wait. Losing every signed-in app, the account's recovery key, the browsers and the code loses what it kept.

Files are also stored under names that don't say which files they are, and what the browser on Honeycomb keeps is encrypted with a key that's in here with the rest. What can still be read on the disk is people's Matrix names, how many chats and files they have, how big those are and when they changed.

All of this is symmetric encryption with 256-bit keys, which a quantum computer doesn't break. Nothing here protects from someone who has full control of the server while an assistant is unlocked, or who changes the page.

The page asks for a Matrix sign-in, or takes a one-time link from the chat or from Honeycomb.

## Settings

| Variable | |
| --- | --- |
| `SWARM_SERVER_NAME` | The part of a Matrix ID after the colon |
| `SWARM_PUBLIC_URL` | The homeserver's public address |
| `SWARM_SYNAPSE_URL`, `SWARM_MAS_URL`, `SWARM_HONEYCOMB_URL` | Where those are from inside. The last two are optional. Honeycomb holds what opens assistants after a restart, and without it their apps do that |
| `SWARM_AS_TOKEN`, `SWARM_HS_TOKEN` | As in the registration given to Synapse. Its `sender_localpart` has to be another name than `SWARM_BOT`, since Synapse gives that account no encryption keys |
| `SWARM_ADMIN_TOKEN` | For `POST /internal/link` (an app wants to link), `/internal/ticket`, `/internal/signout` (ends their page sessions) and `/internal/end` (also stops their tasks), which take `{"user": "@you:example.org"}` |
| `SWARM_KEY` | Opens what's saved for people who haven't signed in from an app or browser yet. Losing it loses that |
| `SWARM_BOT` | The account's name, `swarm` if left out |
| `SWARM_HOME_NETWORK` | `1` lets assistants reach the home network |
| `SWARM_PUSH_URL` | Where Honeycomb's push gateway is from inside, like `http://honeycomb-sygnal:5000`. Without it, phones can only be woken through UnifiedPush |
| `SWARM_MEMORY` | `512m` if left out |
| `TZ` | Used for people whose own time zone isn't known yet |
| `UID`, `GID` | Who it runs as |

## Working on it

```
desktop/scripts/build-crypto.sh server/build/crypto      # once; needs Rust
./gradlew -p desktop :server:test :server:installDist
docker build -t honeycomb-swarm:test server
pip install 'matrix-nio[e2e]'                            # for the test's own encrypted chats
server/tests/integration.py honeycomb-swarm:test         # --keep leaves it running to look at
```

Each change on main publishes `ghcr.io/errordlien/swarm:0.1.<number>`.
