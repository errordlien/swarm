# Swarm for a server

Swarm without a screen: an always-on assistant for each person on a Matrix server. They write to it in an ordinary Matrix chat, from Nectar or any other app, and it can do things later or regularly and message them about it.

[Honeycomb](https://github.com/errordlien/Honeycomb) runs it as a container and fills in everything below. It isn't made to be set up by hand.

## What it does

- **Chat.** `@swarm:<your server>` is one account, and everyone has their own private chat with it. There's one conversation that carries on, with notes about the person kept between chats.
- **Tasks.** "Every weekday at 7, tell me what's on" becomes a task. When it runs, the model gets only the task's own instructions and what it sent last time. The answer is sent as a message, so it notifies like any other. A task can also be told to stay quiet unless something is worth saying.
- **Asking first.** Before a tool is used, the person gets a message showing exactly what would be sent. They answer yes, no or always, with a reply or an emoji. "Always" counts for that one tool, in the chat or in that one task, and can be taken back. Tasks ask even for tools that may run freely in the chat. No answer in 12 hours means no.
- **The page.** Models, tool servers, tasks and settings are at `/_honeycomb/swarm/` on the homeserver's address. The way in is a one-time link from the chat (say "settings") or from Honeycomb.
- **The Swarm app.** Linked with a code, like any two devices with Swarm. The chat then shows up there, and chats there can use what's connected here.

## Limits it keeps to

- Tasks may use 500,000 tokens a day for each person until they change it. After that they wait until tomorrow. A task that fails three times in a row is paused.
- It has no commands, and no files to work with but the ones it's sent and the ones it makes.
- Files it makes (Word, Excel, PowerPoint, PDF) are sent in the chat, and can be saved from the page.
- It can't reach its own container's network or anything on the server itself. It reaches the home network only with `SWARM_HOME_NETWORK=1`. See `Rules.kt`.
- If it's stopped in the middle of a task, it says so and doesn't start again by itself, in case part of it was done.

## Who can see what

The chat with the assistant is end-to-end encrypted, files too, so Synapse only has scrambled messages. Reactions and who writes when aren't hidden, as in any Matrix chat. The assistant opens the messages to answer them, so its container has the keys. They're in `/data/matrix`. Leave that folder out of backups, because old keys must not be used again. Without it the assistant makes new ones, and `/data/identity` vouches for them.

What it keeps is encrypted on the disk with a key for each person, made from `SWARM_KEY`, which has to be kept somewhere else than `/data`. That protects a copied disk or backup. It doesn't protect against whoever runs the server.

Signing in with Matrix on the page is optional. It brings the settings and keys from the Swarm app, and once the person compares emoji, this server can open them.

## Settings

| Variable | |
| --- | --- |
| `SWARM_SERVER_NAME` | The part of a Matrix ID after the colon |
| `SWARM_PUBLIC_URL` | The homeserver's public address |
| `SWARM_SYNAPSE_URL`, `SWARM_MAS_URL`, `SWARM_HONEYCOMB_URL` | Where those are from inside. The last two are optional |
| `SWARM_AS_TOKEN`, `SWARM_HS_TOKEN` | As in the registration given to Synapse. Its `sender_localpart` has to be another name than `SWARM_BOT`, since Synapse gives that account no encryption keys |
| `SWARM_ADMIN_TOKEN` | For `POST /internal/ticket`, `/internal/signout` (ends their page sessions) and `/internal/end` (also stops their tasks), which take `{"user": "@you:example.org"}` |
| `SWARM_KEY` | What everything saved is encrypted with. Losing it loses all of it |
| `SWARM_BOT` | The account's name, `swarm` if left out |
| `SWARM_HOME_NETWORK` | `1` lets assistants reach the home network |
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
