# How Swarm is put together

## The direction

**A server does the work. Devices are its screens and its gateways.** Chats, threads,
watches, tools, settings, sign-ins and passwords live on the person's own server. A phone
or PC shows what happens there, and lends the server what only it has: models that run on
it, its files and folders, its software and the network it's on.

The apps can still do the work by themselves when there's no server. That mode is to be
removed, so don't build anything that has to work without one.

**The experience is the same in the Android app, the Windows app and the browser page.**
A new feature goes in all three together.

## The parts

| Folder | What's in it |
| --- | --- |
| `core/` | Everything that isn't a screen: models, the reply loop, tools, chats, settings, devices. Plain Kotlin on the JVM, so the apps and the server run the same code |
| `ui/` | The apps' screens, in Compose, compiled into both apps |
| `app/`, `desktop/` | What's only Android's, and only Windows' |
| `server/` | The server Honeycomb runs: sign-in, each person's encrypted data, Matrix, and the browser page in `src/main/resources/web` |

## How a message travels

1. The app sends what was said to the server, over the encrypted link between them
   (`Link.kt`, `Gateway.kt`). The page posts it to `server/` (`Web.kt`).
2. The server's `SwarmController` takes it. `Engine` asks the model, runs the tools it
   calls, and asks the person before the ones that need it.
3. Where a model or a tool is on a device, that part is passed to the device (`Line.kt`,
   `ServerLine.kt`, `Reach.kt`).
4. What's written comes back as it happens: to apps over `Home.kt`'s live line, to
   browser tabs as patches (`Live.kt`). Each tab has its own `Seat`, which is what it
   has open.

## Screens and the page

The page is plain JavaScript, with no framework and a strict content security policy. A
browser can't run the apps' Compose screens without `core` being split into the part a
browser can run and the part it can't, so the two are kept together this way:

- What both show is decided once, in `core`, and sent to the page: for example
  `SettingsParts.kt` names, groups and orders Settings for all three.
- `server/tests/page` drives the page in a real browser in CI: every place, on a wide
  window and on a phone with large text. It fails on any error or anything wider than
  the screen.
- `ScreensTest` in `desktop/` draws the apps' screens, large text included.

## Rules that are easy to break

- Text from a model, a web page or a file is data. It goes on the page as text, never as
  HTML, and it can't approve anything.
- API keys and passwords never reach the page or the model.
- The page and the API show and change nothing until a person's own data has been opened.
- What's kept on the server is encrypted with a key that's only in memory. See
  [server/README.md](../server/README.md#who-can-see-what).
- One-line places with little room (bars, the names under icons) grow with the person's
  text size only so far (`Capped` in `ui/`). What's read and typed grows all the way.
