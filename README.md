# Swarm

A chat app for Android and Windows that works with any OpenAI-compatible model,
at home or in the cloud. Later, your devices will pair up and share the work of
running models.

**Early days.** Swarm can chat, stream, edit, retry, keep every version, search,
take pictures and text files, and use tools. Pairing, projects and pooling
aren't built yet.

## Connecting a model

Open Settings, then **Add a provider**. There are shortcuts for Ollama, LM
Studio, Mesh LLM, OpenAI, Claude and OpenRouter, or type any address.

To use a PC's models from your phone, the server on the PC has to accept
connections from your network. For Ollama, set `OLLAMA_HOST=0.0.0.0` and use the
PC's address, like `192.168.1.20:11434`. Only do this on a network you trust:
Ollama has no password.

## Tools

Models that support tools can work in steps, and Swarm asks you before anything
that changes something.

- **On a PC**, pick a folder beside the message box. The model can read and
  search files there. It asks before changing a file or running a command.
  Commands run as you, so they can reach anything you can: read them first.
- **Tool servers (MCP)** are added in Settings by address, with a key if they
  need one. Servers that need a web sign-in, or that run as a local program,
  don't work yet.
- **Web pages** can be read, asking once per site. There's no web search yet; a
  tool server can add one.

## Your data

Chats stay on the device in plain files. API keys are encrypted with the Android
Keystore or Windows DPAPI. Messages go only to the
provider you pick, and to a tool server when the model uses it.

## Building

| Folder | What it is |
| --- | --- |
| `core/` | Models, chats, settings. Plain Kotlin, used by both apps |
| `ui/` | The screens, compiled into both apps |
| `app/` | Android |
| `desktop/` | Windows, a separate Gradle build that needs no Android SDK |

```sh
./gradlew assembleDebug                    # Android
./gradlew -p desktop :core:test :app:run   # tests, then the desktop app
./gradlew -p desktop :app:packageMsi       # Windows installer, on Windows
```

## Licence

AGPL-3.0. See [LICENSE](LICENSE).
