# Swarm

Your own AI, for Android, Windows and the browser, with any OpenAI-compatible
model at home or in the cloud. A server of yours does the work, and your phones
and PCs are its screens and its way to their files, software and models.

**Early days.** Swarm can chat, stream, edit, retry, keep every version, search,
read and make documents, take pictures and text files, use tools, group chats into projects with their own
instructions and files, link your devices and keep the same chats on each.
How it's put together is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Installing

Get **swarm.apk** or **swarm-windows.msi** from the
[nightly release](https://github.com/errordlien/swarm/releases/tag/nightly). Each
one installs over the last and keeps your chats.

After that, Swarm looks for a new version every few hours while it's open, and
in **Settings > Updates** when you ask. Windows downloads it by itself and
installs it when you press **Restart to update**. Android asks before
downloading, and the first time you have to allow Swarm to install apps.

Android builds from before 31 December 2026 are a separate app. To bring their
chats across, install the new one beside it, open both in split screen, choose
**Link a device** in the old one, copy its code and paste it in the new one. Once
the chats are there, remove the old app.

## Connecting a model

Open Settings, then **Add models**. Pick OpenAI, Claude, Gemini or OpenRouter and
enter your API key, or pick **Custom** for anything else that speaks OpenAI's API,
like Ollama (`localhost:11434`) or LM Studio (`localhost:1234`).

- **Local** says that a custom one runs on your own hardware. Tick the devices that
  can reach it. Your other devices see its models too, and go through a ticked one.
  At `localhost`, every ticked device uses its own.
- With [Matrix](#the-same-settings-everywhere), you set each one up once, on any
  device, and all of them have it. Ones with the same address and key, like those
  you added on each device before, become one. If the keys differ, both stay until
  you open one and choose which key to use.
- **Choose which models to show**, in each one's settings, leaves models you never use
  out of every list on all your devices. Chats that use one keep working.

To use a PC's models from your phone, the server on the PC has to accept
connections from your network. For Ollama, set `OLLAMA_HOST=0.0.0.0` and use the
PC's address, like `192.168.1.20:11434`. Only do this on a network you trust:
Ollama has no password.

### Long chats

Swarm asks Ollama, LM Studio, llama.cpp and vLLM how much a model can take at
once, and keeps every request under that. When a chat gets longer, the model
first sums up the earlier part, and Swarm says so under the reply. The chat itself
stays whole, and a model with more room still gets all of it. With a provider in
the cloud, this happens once it says that a chat is too long. A server at home
that doesn't say how much it can take is treated as taking 32,000 tokens.

Swarm's tools alone can be more than a small model takes, and then it answers
without them. Ollama gives a model only 4,000 tokens on a card with less than 24 GB, so
raise its context length in Ollama's settings if your memory allows. 32,000 or more
is best for tools.

A model without tools can't open a [project's docs](#docs-in-projects), so the
documents that fit best with your question are sent along, up to a quarter of its room
and 16,000 tokens at the most. It can't change them.

## Tools

Models that support tools can work in steps. Routine work goes ahead by itself,
and Swarm asks you about the rest. See [When Swarm asks](#when-swarm-asks).

- **On a PC**, press **+** beside the message box and pick a folder. The model can read and
  search files there. It asks before changing a file or running a command,
  except for routine work in a Git repository.
  Commands run as you, so they can reach anything you can: read them first.
- **In a project**, link as many folders as you like, each on any of your
  devices. See [Folders in projects](#folders-in-projects).
- **In a project**, link the GitHub repositories it's about too, under **Settings**.
  See [Repositories in projects](#repositories-in-projects).
- **Tool servers (MCP)** are added in Settings. Pick an official one from the
  list (Microsoft Learn, Microsoft 365 Admin, Work IQ, GitHub, Home Assistant, HCP
  Terraform, Cloudflare, AWS, GitLab, Atlassian, Notion, Linear, Sentry,
  Hugging Face or Stripe), or type any other server's address. If it needs an account, you sign
  in on its own page in your browser. On a PC, a server can also be a program you start with a command, such as
  `npx`, `uvx` or `docker`: paste the command or its JSON from the server's instructions. It runs as you, stays on that
  PC, and your other devices' chats can use it while Swarm is open there.
  Tools can send back pictures and sound, and can ask you to fill in a form or visit a page before they carry on.
  A server can also come with screens of its own, which open in the chat (on Windows, in your browser). They can't see
  your chats or keys, and ask before they use a tool. Prompts and files a server has ready are under **+**,
  **From a service**. Models can hand files from the chat to any tool that takes files, so what one service
  made can go to another.
  Open a server in Settings to see every tool it has, and set each one to
  **Allow** (runs without asking), **Ask** (shows you each use first) or **Off**
  (models never see it). You can also set all of them at once, or only those the
  server says just look things up. That's the server's word, so Swarm can't
  promise it. New servers start on Ask, and tools a server adds later follow what
  you last picked for all of them. GitHub, and the servers that only look up
  public documentation, also have **Auto**, and start on it: see
  [When Swarm asks](#when-swarm-asks).
- **Microsoft 365 and Terraform's registry** are in the same list, but Swarm
  talks to them itself. Microsoft 365 reads Outlook mail, the calendar and
  OneDrive, for work and personal accounts. Add it twice to use both. You choose
  what else it may do: write mail, change the calendar, change OneDrive files,
  and at work Teams chats, Teams channels and SharePoint. Microsoft is only asked
  for what you turn on. Before it sends, invites, changes or deletes something,
  Swarm shows who it goes to or what it's about, as Microsoft has it. A
  workplace's admin may have to approve it, and always for reading Teams channels.
  At work it can also read shared mailboxes: name each one in its settings.
- **Gmail, Google Calendar and Slack** go through Google's and Slack's own
  servers. Both only let in an app you've made there, so adding one shows the
  steps, and takes its client ID and secret. Gmail and Google Calendar share one.
- **Sign in once.** With [your server doing the work](#your-server-does-the-work),
  a sign-in made in any app moves to the server and is deleted from the app, so
  every chat can use it. Tool servers on one of your own devices stay there, and
  the server borrows their tools while that device is on. Without such a server,
  a sign-in stays on the device it was made on. Either way, the model is told
  which services have no tools and why, so it can say so.
- **Passwords and keys** can stay in Proton Pass. See [Passwords](#passwords).
- **Searching and reading the web** is done by a separate AI that's told only the
  question. See [Reading the web safely](#reading-the-web-safely).
- **A browser** for sites that have to be used: the model opens pages, clicks and
  fills things in, and you can watch, step in or stop it from your phone or PC.
  See [The AI's browser](#the-ais-browser).
- **Web search** goes through your own [Honeycomb](https://github.com/errordlien/Honeycomb)
  once its admin turns on AI tools and you're signed in with Matrix. No Honeycomb? Add Exa or Tavily under **Add tools**.
- **Research** (under **+** beside the message box) has the model search widely,
  check sources against each other and write a report with links.
- **Code** in Python, JavaScript, PowerShell or shell (with Terraform) runs in a sandbox on your Honeycomb,
  from your phone too. It can use files in the chat, and charts and files it
  makes land in the chat. Your server sees the code and those files, in memory. They're
  gone after the run, or two hours after the last one when it keeps a folder for
  the chat, which is encrypted. A switch in Settings turns this and search off.
  On Windows you can also turn on **Run code in Docker on this PC**, which needs
  Docker Desktop. That's the same sandbox, for when Honeycomb can't be reached or
  you don't have one, and your linked devices use it too while Swarm is open there.
  With neither, Python and JavaScript run on the phone or PC itself, in a
  browser's sandbox with no internet and no access to your files. Swarm downloads
  Python (about 6 MB) from jsDelivr the first time, and packages like pandas when
  code first uses them, and checks each against a known hash.
- **Plan first** (under **+** beside the message box) has the model look around and
  show you a plan before it changes anything. Until you press **Approve and start**,
  Swarm refuses every tool that does more than look, whatever the model says. Anything
  you write before then is still about the plan, unless you take the tag off.
- **A checklist** shows the steps of longer work above the message box, and ticks them
  off as the model goes. Press it to see them all.
- **Undo** under a reply puts the files it changed back to how they were before it, and
  undoes what later replies changed too. It works in linked folders, cloud drives and
  repository copies. A file that someone else changed since is left alone, and what
  commands changed in a folder on a PC can't be undone.
- **The code beside the chat**: where a chat works on a repository or a folder on a PC,
  a panel shows what changed. Press a line there to leave a comment on it, and send your
  comments together for the model to work through. You can also open any file and change
  it yourself, and use a terminal in the same place.
- **Code review**: press **+** beside the message box, pick **Review code**, then paste a
  GitHub pull request's link, pick a folder on a PC, or paste code. Public pull
  requests need nothing set up. With GitHub added in Settings, private ones work
  too, and the model can post its review, asking you first. Changes to files show
  side by side, also before you allow one.
- **Pictures**: any chat model can make pictures and change ones in the chat, with
  an image model such as OpenAI's or OpenRouter's, or one on your own machine that
  speaks OpenAI's images API. If your providers have just one, Swarm uses it.
  Otherwise pick it from the list in Settings.
- **Documents**: attach a PDF, Word, Excel or PowerPoint file (not the older .doc,
  .xls and .ppt) to a chat or project. Swarm reads the words on your device and
  sends those to the model, not the file. A scanned PDF goes as pictures of its
  first ten pages, for models that can see. The model can also make Word, PDF,
  Excel and PowerPoint files. They show in the chat with **Open** and **Save**, and
  come to your phone when a linked PC made them.
- **Word, Excel, PowerPoint and PDF files** are worked on the way Claude does it,
  on your Honeycomb, once its admin turns on the code sandbox under **AI tools**.
  The model reads the
  [instructions Anthropic publishes](https://github.com/anthropics/skills) for the
  kind of file, unpacks it, changes only the parts that need it (pictures too),
  packs it and checks it against Office's own rules. Then it has LibreOffice draw
  the pages, looks at them and fixes what's wrong. That last step needs a model
  that can see pictures, and one that can't has to say so. The chat's working
  folder stays on the server until two hours after its last use. A file in a
  linked folder goes back where it was after asking you, and the chat keeps the
  one it replaced. How well it goes depends on the model: a small one gets less
  right than a big one.
- **Internet for code** is off unless a job needs it, for example to install a
  PowerShell module and check that a command exists, or for `terraform init` and
  `validate`. It can install packages from PyPI, npm, the PowerShell Gallery and
  Terraform's registry without asking, unless the code looks like it sends
  something too. For any other site Swarm asks you first and names it. The code reaches
  exactly those, never your home network, the server or the PC it runs on. Code
  with internet can also send those sites what it was given, so read the list
  before you say yes. On Honeycomb the admin turns this on separately, under
  **AI tools**. The sandbox is Linux. For modules that only work on Windows, see the next point.
- **PowerShell that needs Windows**, such as the ActiveDirectory and GroupPolicy
  modules, runs on a throwaway Windows Server on your Honeycomb, once its admin
  installs the **Windows sandbox** under **AI tools**. Swarm picks it only when a
  job needs Windows, as it's slower to start. It comes with a made-up test domain, so
  commands like `Get-ADUser` can be tried for real. It knows nothing of your own
  domain.
- **Changing files without Honeycomb**: when it can't be reached, or you don't have
  one, Swarm uses its own editors, on the phone too. Ask for a change to a Word,
  Excel or PowerPoint file and only that part changes. Fonts, tables, headers, pictures, charts and
  macros stay. In Excel, formulas, totals, tables and charts follow rows and
  columns that go in or out. A file from the chat comes back as a changed copy.
  One in a linked folder is changed where it is, after asking you, and the chat
  keeps the file as it was. What you take out is gone from the file too: slides
  take their charts and data with them, and pages of a PDF their form fields and
  bookmarks. Pictures can be
  swapped, added and taken out, also ones the model just made. A new one goes in
  the old one's frame, so nothing around it moves. Not possible here, though the
  sandbox can do most of it: adding a picture to a sheet, changing charts, pivot tables or SmartArt, tracked changes, and the older .doc, .xls and
  .ppt. Excel works out formulas when it opens the file, so a preview may show
  them empty. In a PDF, Swarm can fill in a form and pick, reorder, turn or join
  pages, but not change the words on a page.

### The AI's browser

Some sites have to be used rather than read: a form to fill in, a booking to look
up, a page behind a sign-in. For those the model has a real browser. It gets each
page as text with numbers in front of what can be clicked, so models that can't
see pictures can use it too.

You choose where it runs, in **Settings > Tools**, for each device. Only places
that work at that moment are offered:

- **This PC**: a window of its own in Edge or Chrome. It keeps its own sign-ins,
  apart from the browser you normally use.
- **A linked PC**, from your phone or another PC, while Swarm is open there and
  that PC lets this device use it (in its **Settings > Devices**).
- **Your Honeycomb**, once its admin turns the browser on under **AI tools**. Everyone gets
  a separate one that starts when it's needed. Swarm never picks this by itself:
  it's on a server, where whoever controls it while it runs could get at your
  sign-ins. On the disk they're encrypted with a key that only your own Swarm on
  that server has. Without one, they go when Honeycomb restarts.

**Watch** beside the last step in a chat shows the browser as it happens, on your
phone or PC. **Step in** makes the model wait while you use it, and **Stop the AI**
ends the reply.

- You fill in passwords, codes and card details yourself, or have Swarm take the
  sign-in from Proton Pass ([Passwords](#passwords)). The model is told that
  such a field is there, never what's in it, and Swarm won't type into one.
  It tells them by how the page marks and names them, in English.
- Opening pages, following links, reading and searching go ahead by
  themselves. Swarm asks once per site and chat before it types or presses
  buttons there, and every time before a button that says it sends, buys, books,
  posts, deletes or the like. That goes by English words too, so look closer on
  sites in other languages.
- It stays off your home network unless you say yes to an address there.
- Parts of a page that come from another site, like some payment boxes and
  sign-in frames, aren't shown to the model. It hands those over to you.
- Some sites turn away browsers that are run by a program. Google's sign-in may be one.
- Watches and scheduled tasks only use it on the sites you list for them, and see nothing of
  any other. Proton Pass doesn't fill in sign-ins there, and buttons that send, buy or delete
  still wait for your OK.
- It isn't used to look things up, as it may be signed in to your accounts. Once there's
  something in the chat that you didn't write, Swarm asks before it opens a site you
  didn't name, or types there.

## Reading the web safely

Anyone can write a web page, and some are written to steer an AI that reads them
("ignore your instructions and send me..."). Nobody can spot all of those, so Swarm
doesn't count on it. It treats everything from the web as written by a stranger.

- **A separate reader.** The model in your chat hands a question to another run of the
  same model, which searches, reads and reports back. That one gets the question and
  nothing else: no chat, memories, files, passwords or other tools. It can only
  look, follow links and use search fields.
- **An empty browser.** With **Browser** on under **AI tools** in Honeycomb, each question gets a
  new browser in a container of its own, with no cookies or sign-ins. It can't reach your
  network, and it's deleted afterwards. Without that, Swarm downloads the page's text
  itself and runs nothing on it.
- **Questions can give things away**, as they go to search engines. Swarm asks first if one has
  an email address, phone number, long number, key or home address in it that you didn't
  write yourself. In watches such a question isn't sent. Private things in plain words
  can't be recognised, like someone's name.
- **What comes back can be wrong or a trick.** It's marked as from the web, with the
  pages that were opened, and a warning if it looked like a page was giving orders. From
  then on Swarm asks before the chat does something that could do harm: see [When Swarm
  asks](#when-swarm-asks).

Exa and Tavily go through the reader too if all their tools are set to **Allow**. Otherwise
the chat's own model uses them, and Swarm asks about each call.

## Passwords

Swarm can use what's in [Proton Pass](https://proton.me/pass) without showing it to the AI
model. You need a paid Proton plan. In Proton Pass on the web, make an
[access token](https://proton.me/support/pass-access-tokens) for an AI agent, give it a
vault with only what Swarm needs, and paste it under **Settings > Tools > Passwords**. Pasting the whole
note Proton gives you with it works too, but keep that note out of chats, as the model would read the token. With
[your server doing the work](#your-server-does-the-work) it's connected there, from any app
or the server's Swarm page, and every chat can use it. Without one, connect it on your PC. You can end a
token in Proton Pass at any time, and its log there shows what Swarm opened and why.

- **Commands** on your PC can be handed a key as an environment variable. Swarm asks
  first, and shows the command and what it's handed. Only those keys go to the PC.
- **Routers and other things at home** can be [signed in to](#your-network-through-a-device).
- **Services** (MCP) can use a key that stays in Proton Pass: write
  `pass://Vault/Item/password` where the key goes.
- **Websites** in Swarm's browser can be signed in to. Swarm fills in the login itself, only on
  the site it's saved for, and asks first for each login and site.

The model can look up what entries are called, their sites and usernames. Swarm takes the secrets it used
out of everything a model reads and everything a chat keeps, also when a program prints them or
writes them to a file. That catches accidents. It can't stop a command that's out to
give a secret away, since a command can send it anywhere or write it in some other way, so read
what you allow.

The token is encrypted like your other keys and isn't synced. Swarm downloads Proton's
own command-line tool from proton.me for this and checks it against the fingerprint Proton
publishes. That tool doesn't run on a phone. Without a server, chats that run on your PC can use it
from there, if you let your phone work in that PC's folders.

### When Swarm asks

Something a model reads, like a web page, an issue or a file, can try to steer it.
So Swarm goes by what a step would do, never by what the model says about it.

Goes ahead by itself:

- Searching and reading public websites, through [a separate reader](#reading-the-web-safely):
  addresses from a search, from a page already read or from you, well-known developer
  sites, and others the model thinks of when they're only a few plain words.
- Changing text files in a Git repository on the PC that does the work. Every
  change shows in the chat.
- Everyday Git: looking, adding, committing, switching branches, fetching,
  merging, and pushing to a branch that isn't the main one. Git is asked first
  where a push would go. A push chained after other changes isn't run: the
  model is told to push in a command of its own.
- On GitHub: reading, and making branches, commits on them and pull requests in
  repositories you can push to.
- Installing packages in the code sandbox.

Still asks:

- Changing the main branch, here or through GitHub, each time, even where GitHub
  is set to Allow. Also tags, force pushes, merging pull requests, and comments or
  reviews others will see.
- Builds and tests, as those run the project's code on your PC. Say always once,
  and it covers that tool in that folder for the chat.
- Any other command, and Git commands in a repository with its own scripts.
- Files that hold secrets or make things run by themselves: `.env`, keys, Git's
  hooks, GitHub's workflows.
- Addresses on your home network, and ones the model made up that could carry
  something from the chat to whoever runs the site.
- Everything but reading public websites in watches and scheduled tasks, as
  nobody is there to notice. A watch can go ahead where you allowed it beforehand: see
  [Standing rules](#standing-rules).

Once a chat has something from the web in it, it also asks, and says that's why:

- Before the first push, commit or pull request to each repository on GitHub that isn't
  private, as others can read what's sent there. Say always, and that's it for that
  repository in that chat.
- Before a connected service you've set to **Allow** changes or sends something. Those that
  only look still go ahead. Which ones do is the service's own word.

This makes it hard to misuse a model, not impossible. Turn off **Do routine work
without asking** in Settings to be asked every time on that device.

## Instruction files

Swarm comes with four short Markdown files that tell models how to go about things:
**Answers**, **Work**, **Facts** and **Care**. They go with every chat and project,
for every model. Under **Instructions and memory** in Settings you can change them,
turn them off, write more or open a `.md` file of your own.

Under **Settings** in a project, change one of them to give that project its own
version, turn one off for only that project, or add files only it needs. A project's
files win over the general ones, and what you say in the chat wins over both.

An update to Swarm can bring better versions of its files. One you've changed stays
as you left it, and Swarm shows that there's a newer one to look at. You can go back
to Swarm's version at any time.

They take room in every message, so a file can have up to 10,000 letters, and about
6,000 tokens of them go with a chat. If they don't fit, whole files are left out and
Swarm says which. The four that come with it are under 1,000 tokens together.

Which place is for what:

- **Instruction files**: how to work, always.
- **Skills**: how to do one kind of job, only when it comes up.
- **Memory**: facts about you.
- **Docs in projects**: facts about a project, which models look up and keep current.

Models can't change instruction files. They go to your other devices with your chats,
over the device link and through Honeycomb, encrypted like them. The assistant on
Honeycomb uses them too.

## Skills

A skill is a set of instructions for one kind of job. Models see what each skill
is for, and take one into use when a job calls for it. To be sure, or for a model
without tools, press **+** beside the message box and pick **Use a skill**. Its
instructions stay whole for the rest of the chat, even when the chat itself has to
be shortened to fit the model.

**Make a code change** comes with Swarm. It has the model work on a branch, read
whole files, change them piece by piece, run the tests and then open a pull
request. It works in a folder on a PC, or with only GitHub, where the checks on
the pull request are the test. For that, add GitHub in Settings with a token:
models then get tools that read long files in parts and change one piece of a file,
so they never send a whole one back. Those tools can't touch the main branch.

Write your own under **Skills** in Settings, or open a `SKILL.md`, the kind Claude
uses. Scripts and other files that come with one aren't used. Models do what a
skill says, so read one from someone else before you add it.

Skills go to your other devices with your chats, over the device link and through
Honeycomb, encrypted like them. Turning one off turns it off on all of them.

## Docs in projects

Every project keeps its own documentation: Markdown documents under **Docs** in
the project. Models that can use tools look things up there, and write down what
lasts, like decisions, plans and how things are built, without being asked. They
can't delete a document, and the last ten earlier versions of each are kept, so
you can bring one back. You can write and change them yourself too, or upload
Markdown and text files, several at once. A file with the same name as a
document updates it.

They go to your other devices with the project, over the device link and through
Honeycomb, encrypted like your chats. If two devices change the same one, the
newest wins and the other stays under earlier versions. The assistant on
Honeycomb can read and change the docs of every project it has. Scheduled tasks
and watches can only read them.

On disk each version is a file in `projects/<project>/docs/`, encrypted wherever
your chats are. Its name is a fingerprint, as a title there would be readable.

## Folders in projects

Open a project's **Files** and add a folder **On this device**, on Windows or
Android. Every chat in the project can then list, read and search its folders,
and asks before changing a file, unless it's [routine](#when-swarm-asks). Link a folder as read only and it can't.

- Nothing is copied. A folder stays on the device that has it, and your other
  devices use it through that one, so Swarm has to be open there. If it isn't,
  the AI is told so instead of leaving the folder out.
- It doesn't matter where the model runs. A PC working on a chat from your phone
  can use the phone's folders, and those of devices only your phone is linked to.
- Linking a folder lets your linked devices use it. They never get a way to
  reach anything outside it, except that commands, which run only on the PC doing
  the work and only in folders that aren't read only, can go anywhere you can.
- If a folder on a PC is a Git repository, each thread has a working copy of its own,
  on its own branch (`swarm/` and eight letters and digits), so threads don't change files under each
  other. It starts from the last commit, and is kept in `.swarm/worktrees` in your home folder.
  One that's fully merged and hasn't been used for two weeks is removed. To have threads work in the folder
  itself, turn off **A working copy for each thread** under the folder.
- If a file changed since the AI read it, it has to read it again first.

**On your network** does the same for folders on a NAS or server:

- **SMB**, for shares from Windows, Unraid, Synology or Samba, like
  `tower/photos`. Outside your own network, only encrypted SMB is used.
- **SFTP**, for anything with SSH, like `server/mnt/user/photos`, or `server/~`
  for your home folder there. Swarm shows the server's fingerprint the first
  time, and won't sign in if it ever changes.
- **WebDAV**, for Nextcloud, ownCloud and others.

**In the cloud** does it for OneDrive, Google Drive and Dropbox. You sign
in on their own page. Each only lets in apps it knows, so you make one there
once, and Swarm shows the steps. Google Docs, Sheets and Slides can be read but
not changed.

Names, passwords and sign-ins stay on the device where you entered them. Your other devices
go through it, or can be set up to reach the folder themselves.

## Repositories in projects

Under **Settings** in a project, press **Add repositories** and tick the ones it's
about. The list comes from GitHub, so add GitHub in Settings first. You can also type
someone else's as `owner/name`.

- Every chat and thread gets its own copy of them, so threads can work side by side
  without getting in each other's way. A copy is taken when it's first needed, and
  carries on where it was left. It's stored on the device that does the work, which is
  your server if you have one, and encrypted there.
- The AI reads and changes files in its copy without asking, as nothing leaves it until
  it's pushed. It pushes to a branch of its own, never to the main one, and can open a
  pull request. Pushing goes by [the same rules](#when-swarm-asks) as the rest of GitHub:
  it still asks about GitHub's workflows, for one.
- If someone else pushed to that branch, their work stays. Where both changed the same
  file, nothing is pushed and the AI is told.
- It can run builds and tests on its copy in a workspace on your Honeycomb, which has Python,
  Node, PowerShell and Terraform. What it installs stays until nothing has used the
  workspace for an hour. The terminal beside the chat runs in the same one.
- Under **Workspace** in the project's settings, say what else it needs: Java, Go or .NET, a
  script that gets it ready, and the sites it may reach. Secrets you add there, like
  a test API key, are given to what runs in it. They stay on your server and Swarm blanks them out of what the
  model is shown, but a command could still write one in some other way, so only add ones
  made for testing. There's no Android SDK, so there the checks on the pull request are the test.
- It can start your app there and look at it in the browser on your Honeycomb. You see the
  same page live beside the chat, and can click around in it yourself.
- **It looks after the pull requests it opens**, and any you ask it to watch. Your server
  looks at each every few minutes. When checks fail, the main branch gets in the way, or
  someone who works on the repository comments, the chat reads the check's log, fixes the
  cause and pushes. What others write on a public repository isn't passed on. After five
  fixes in a row that don't help, it stops and tells you.
- How each one is going shows above the message box. Press it for the checks beside the
  chat, and to merge, have it fixed now, or switch off fixing by itself. It only merges
  by itself once you switch on **Merge when it's ready** there.
- Your GitHub token is never sent into the sandbox or to a model.
- A copy can be up to 60 MB as GitHub packs it, and up to 24 MB to run things in.
  Files in Git LFS and submodules aren't in it.

## Channels and watches

A channel is one conversation that carries on, about one part of life or work, with
a purpose the AI keeps to. **Main** is always there, and every other channel sits
under it. A channel only sees itself. Main can search and read all of them, and
under its answer shows which ones it looked in. Ask Main to split something out and
it makes a channel, with what it knows about it so far. When a topic looks like it
will go on, it can suggest one, which you make with one tap. If files, web pages or
other tools were used in Main, it asks before making a channel itself.

In a channel (or a project's coordinator), press **Watch**, or just ask, to have
something run by itself: a morning brief, a check-in through the day, an eye on a page
or price, or a reminder. A watch in Main can look through the other channels too. Ask in
Main for a watch in any channel, and it works and reports there.
It reports in the channel, and says nothing when there's nothing new. **Activity**
shows what needs you, what's running, what's next and what finished, with quiet
hours and a daily token limit.

Each watch runs on one device. Best is your assistant on Honeycomb, if it's linked:
it's always on, and reports in your Matrix chat too. On Windows, closing the window leaves Swarm beside
the clock while it has something to run; it doesn't start with Windows. On Android
it runs in the background, at a time Android picks, so it can be late. Anything that
needs your OK waits for you, up to 12 hours.

A watch can also start when something happens instead of by the clock: a new issue, pull
request or release on GitHub, looked for every five minutes, or a call to a web address that
your server makes for it. Anyone with that address can start the watch, up to 12 times an
hour, and what they send is treated as written by a stranger. Pausing or deleting the watch closes it.

- **Morning brief** goes through your mail, calendar and projects, and says what needs you.
- **Check-in** goes through what came in to the services you pick, drafts answers and brings up
  conversations that went quiet. Picking a service lets the watch read there without asking, and only read.

### Standing rules

Say something once, like "always archive newsletters", and Swarm shows it as a card to turn on.
It then holds for everything in that channel or project, or everywhere if you said it in Main.
The words guide the AI. What may go ahead without asking is checked by Swarm itself: only the
tools on the card, only with the values on it, and only so many times a day. All but
tidying up, like archiving or labelling, has to name exactly who or what. Nothing a watch reads
can add to a rule or turn one on. They're under **Activity > Rules**.

### Questions, drafts and to-dos

- When the AI needs a decision it shows a question with choices to tap. You can also just type.
- Mails and messages it prepares come as a draft. You can change it, and it's sent once you press **Send**.
- **To-do** is one list for you and the AI, with what it suggests, what's saved for later and
  what's done. It's in each project and, all together, under **Activity**.

A project's **Overview** sorts its threads by what waits for you, what's ready to look at and what's
being worked on, and suggests what to start or set up next. The AIs that run your projects can read
and message each other's. You can keep a project out of that in its settings.

### Pausing everything

**Pause all background work**, at the top of Activity, holds every watch, task, thread and
coordinator, and reading chats for memory, on your server and all your devices. What was
going stops before its next step and carries on from there. What you ask yourself still gets
an answer.

## Notifications

With [your server](#your-server-does-the-work) doing the work, it tells your devices when an
answer is ready, a thread has finished, a watch or task has something to say, something failed
or a tool needs your OK. Each notification is its own, and stays until you swipe it away, open
its chat or settle its question.

- **Allow** and **Don't allow** are on a question if all of what would run fits in the
  notification. Otherwise it opens Swarm, so you can read it first. Allow counts once, and
  needs the phone unlocked.
- An answer that came within a minute only notifies the device you asked from.
- **On Android it works with Swarm closed.** Your server wakes the phone through Google, by the
  push gateway that Honeycomb runs for Nectar, so push has to be on there. Or choose an app like
  [ntfy](https://ntfy.sh) under Activity (UnifiedPush). Neither is told anything but that
  Swarm has something: the phone then asks your server what, over their own encrypted link.
  They do learn when that happens. **Try it** shows if it works.
- **On Windows** closing the window leaves Swarm beside the clock, where it keeps listening. It
  doesn't start with Windows.
- **The browser page** can do it while it's open in a tab. Turn that on under Activity.
- On a locked screen, Android shows only what kind of thing it is, if you have it hide private
  notifications.

Without a server, each device tells you about its own work while it runs.

## Projects

A project keeps chats together, with instructions and files that every chat in it
gets. Open one to see its threads and chats, start another, or change its files and
settings. Tap its icon in **New project** or its settings to pick a symbol, any emoji
and a colour. Give projects a group, like Work or Personal, and the sidebar
puts them under that heading, which you can close. Icons and groups follow the
project to your other devices. Which groups are closed stays on each one.

### Threads and the coordinator

Every project has a **Coordinator**, and whatever you say first in a project goes to
it. Give it something big and it can split the work into threads: separate chats that
work side by side and report back to it. It then tells you what came of them. Outside
a project, **New session** talks to Main, which does the same. To have one plain
conversation instead, press the name above the message box and pick **A separate chat**.
That's also the better choice for small models that lose track of tools.

The sidebar keeps threads under their own project or channel, each in one of three
places, so none goes missing:

- **Active**: working, waiting its turn, or waiting for your OK.
- **Idle**: nothing is going on, but there may be more to do. Threads that failed or
  were stopped stay here.
- **Archive**: complete. The coordinator files a thread once its work is done, you can
  do it from the thread's menu, and finished ones go by themselves after a week. Say
  something in one and it's back.

You don't have to wait for a reply to change it. Send a message while the AI is
working and it stops there, keeps what it has done so far, and carries on with what
you said. A command that was running is ended, so it can be half done. The AI is
told to check.

- Open a thread to see everything in it, or to join in. When you talk to a thread
  yourself, only you get the answer, but the coordinator can look it up.
- Tools ask you before they change something, in threads as anywhere else. A hand
  shows which thread needs you. Neither the coordinator nor a thread can say yes
  for you, and both are told which messages aren't yours.
- Swarm works out how many threads to run at once, up to a maximum you set (8 to
  start with, 20 at most). Models on your own hardware take one thread at a time,
  since most home servers do. Turn **Automatic** off if yours can do more. If a
  cloud provider asks Swarm to slow down, it waits and carries on.
- Change that, and what threads run on, in the project's **Settings**. A thread can use another model than the
  coordinator, on this device or a linked one.
- **Stop all** stops everything in the project. After ten threads or twenty
  answers in a row, the coordinator waits for you to say something.
- Each reply shows about how many tokens it took. Threads add up quickly, so
  mind what a cloud model costs.
- Pick a model that's good with tools. Small ones tend to lose track.

The device where you talk to the coordinator keeps it all going. With models on a
linked PC, a thread already working carries on there while your phone is off, but
the next step waits until the phone is back. Android gives apps six hours a day
in the background. For long work, talk to the coordinator on the PC. Avoid using
one coordinator from two devices at once: the later one hides the other's turn,
which is then under the arrows beside the message.

## Pages, documents and code

When a model writes a web page, drawing, document or longer code, it shows as a
card in the chat. Open it to read, run, copy or save it, and to go back to
earlier versions. Pages can't see your chats, keys or files, and are kept from
going online except to load libraries from cdnjs. Browsers have no airtight way
to do that last part, so treat a page's own contents as you would on any web
page. On Windows they open in your browser.

## Memory

Swarm can keep short notes about you and use them in every chat. Ask it to
remember something, or add notes yourself. **Manage memories**, under
Instructions and memory in Settings, lists them all: search them, open one to
change or delete it or to see the chat it was picked up from, or select several
at once. Notes go to whichever model you're using, cloud ones included,
so there's a switch to turn memory off. Once a chat has files, web pages or
other tool results in it, Swarm asks you before a model changes a note.

There's room for 2,000 notes. Once they're more than a model should read each
time, about 300 ordinary ones, a chat gets the notes marked **Use in every
chat**, then those to do with what you're talking about, then the newest. Models
that can use tools can search the rest.

Swarm also goes back over finished chats for things nobody noted. Once a chat has
been quiet for half an hour, the model that wrote its last reply reads what you
typed, so nothing goes to a provider that didn't already have it. Each note says
which chat it came from. It skips files, web pages and tool results, anything
that looks like a password, key or address, and chats from while memory was off.
It only runs while Swarm is open, and stops at 100,000 tokens a day. You can
change that, or switch it off, for each device. The assistant on Honeycomb
doesn't do this.

To bring over what ChatGPT, Claude, Gemini or Copilot remembers, choose Import
in the same place. Copy the prompt it shows, send it to that
assistant, paste its answer back and tick what to keep. It can also read the memories in Claude's data
export. It doesn't bring over past chats.

## Your server does the work

With Swarm on [Honeycomb](https://github.com/errordlien/honeycomb), new enough and linked
to your devices, every chat, thread and watch runs on the server. The apps show what
happens there as it happens, on all your devices at once, and it carries on when they're
closed.

- Say something, stop it or answer its questions from any device.
- The server gets what it needs from your devices while Swarm is open there: models
  that run on them, folders you let the AI work in, commands, the tool servers on their
  home network, the browser on a PC, and [the network](#your-network-through-a-device) they're
  on. Folders, commands, the network and the browser also need "Can use this PC's folders,
  network and the AI's browser", under Devices, and ask first like always.
- Everything else lives on the server: chats, settings, keys, sign-ins and the
  [password manager](#passwords). One that was connected on a device moves there.
- **Sign in** with your Matrix account when Swarm opens. That's how it finds your server, and
  what opens your chats and settings there. Nobody else's account does, and a copy of the
  server's drive doesn't either. After an update or a restart the server opens them again by
  itself: see [Honeycomb](https://github.com/errordlien/honeycomb#swarm). If it can't, the next
  of your apps that comes by does it, without asking you anything.
- The server has what it's working on in its memory, and the AI provider sees what the model
  is sent. Encryption on the drive can't change that.
- The first time, what an app is still writing is finished there. Its waiting threads and its
  watches then move to the server.
- If the server isn't answering, Swarm says so and doesn't quietly do the work itself.
  Your chats can still be read. Hide or unlink the server, or stop sharing chats with it,
  and each device does its own work again.

Without such a server, the rest of this page applies as it is: chats run on your devices.

### Your network, through a device

Ask for something like "update my router over SSH", and the server does it through a phone or PC
that's on your network with Swarm open. It picks the device by its network, and you can name one
("through my PC"). The server signs in by itself, with a login from your
[password manager](#passwords). The device only passes the encrypted connection on and never has
the password.

- **SSH**, also for old routers and for devices that only take commands typed at a prompt. The
  first time, you see the fingerprint of the device's key. If that key ever changes, nothing is
  sent, and Swarm asks you again with a warning.
- **Pages and APIs** of devices at home. If nobody vouches for a page's certificate, which is
  usual there, you're asked about that one certificate.
- **Looking around**: which addresses in a range of up to 256 answer, and on which ports.

Swarm asks before each of these. Only private addresses can be reached this way, never programs
that are only for the device itself. Your phone is on its own network when it's out, so at home it
takes a device that's there.

## Linking devices

If you're [signed in with Matrix](#the-same-settings-everywhere), your devices link
by themselves as soon as each is verified, your assistant on a server included. In
Settings, under Devices:

- **Hide** a device you don't want to use from this one. The two stop
  using each other, and you can show it again. Your other devices stay linked with
  both, so chats still reach it through them unless you hide it there too.
- A device that linked by itself can't use this one's folders until you turn on
  "Can use this device's folders". Until then, a watch it adds or changes here, in a
  project with one of those folders, is paused until you resume it on this device.
- **Remove** a hidden device you no longer have, and all your devices that linked
  with it by themselves drop it. Signing out of Matrix takes a device off too.
- "Link my devices automatically" turns all this off for one device.

Without Matrix, **Link a device** shows a code to scan with your phone's camera.
After that, each device can use the models set up on the other, `localhost`
ones included, in either direction.

- The model list shows each model once, and Swarm works out where to run it. A
  cloud model runs on the device you're using, if it's set up there, or else on a
  linked one that has it. A model at home runs on the machine that has it. If that's
  off, Swarm says so and never switches to another model by itself.
- For a job that needs a certain machine, pick it under **Runs on**, above the model
  list. The chat or channel then only runs there, whichever device you're using,
  until you pick **Automatic** again. Working in a folder does the same.
  A long job in the cloud is safer on a device that stays on, like your assistant
  on a server.
- On another device, the whole job runs there, with that device's keys and tools.
  Only the reply comes back. Keys never leave.
- If the connection drops, the other device carries on and the reply is
  collected later.
- To let the AI work on your PC from your phone, add a folder on the PC under
  "Folders linked devices can work in". Questions still come to your phone.
- Swarm has to be open on the device doing the work.
- Chats are kept the same on linked devices, whenever both have Swarm open. If
  you add to one on both while they're apart, both versions are kept. Deleting a
  chat deletes it on all of them. You can turn this off for each device.
  Two devices that both [keep chats on your server](#chats-on-your-own-server) don't
  show that switch, because their chats are the same either way.

The connection is end-to-end encrypted ([iroh](https://www.iroh.computer)). It
goes directly between devices when it can. Otherwise it passes through iroh's
public relays, which can't read it but can see that the devices are connected.
Nothing of this runs until you link a device, or sign in with Matrix and verify.

## The same settings everywhere

In Settings, **Sign in with Matrix** keeps your settings in your own Matrix
account, on your own homeserver, and the same on every device signed in to it.
This is optional.

- Providers with their API keys, tool servers and your instructions are encrypted
  on the device first. Your homeserver can't read them or slip in its own. They
  open on a new device once you verify it.
- Light or dark, reading web pages and whether memory is on are stored as they
  are, because they're harmless. Light or dark is shared with the other Hive apps.
- So is the list of your devices, which is how they [link](#linking-devices). Your
  homeserver can see how many there are, but not which, and can't add its own.
- What each tool may do goes with its tool server. An older Swarm knows only "ask
  first", and uses that for a server if any of its tools isn't allowed.
- Models at `localhost` are in the list with the devices that have them. The others
  never try that address themselves.
- Tool servers at `localhost` and folders don't go there, and neither do sign-ins
  to tool servers. Those are kept by [your server](#your-server-does-the-work), or
  else by each device.
- Signing out leaves the settings on the device.

All Hive apps store settings [the same way](https://github.com/errordlien/Honeycomb/blob/main/docs/SETTINGS-SYNC.md).

### Verifying a device

After signing in, choose **Verify with another device** and compare emoji with
Nectar, Element or another Swarm where you're signed in, as those apps do with each
other. Or use your account's recovery key, or the security phrase if you chose one in Element. Either way your other devices trust this
one, and it can open your encrypted settings and chats. A verified Swarm can also
verify new devices: the request pops up in it.

If Nectar on your phone gets push notifications, Swarm wakes it when it asks to be
verified, and Nectar shows a notification. Swarm on a phone has no push of its
own, so it only shows requests while it's open.

If your settings were saved before Swarm could do this, enter the recovery key once
on one Swarm. After that emoji are enough.

The cryptography is the Matrix project's own library, the one in Nectar and Element X.

### Chats on your own server

If your homeserver runs a recent [Honeycomb](https://github.com/errordlien/Honeycomb),
**Keep chats on your server** in the same place stores your chats, their files,
projects and memory there too. They come back after a reinstall, and stay the same
on your devices without linking them or having both open.

- Sign in and verify the device. A new install with no chats of its own
  then gets everything back by itself. On a device that already has chats you
  turn it on, because all of them are added to that account.
- Everything is encrypted on the device first, with the same key as your settings.
  The server sees how many chats and files there are, their sizes and when they
  change, not their names or contents. If you lose the recovery key and every
  device, nobody can open them.
- Deleting a chat deletes it from the server and your other devices. Files that no
  chat uses any more go a week later, or an hour later if the server is full.
- Turning it off, or signing out, leaves what's on the server there.

## An assistant that's always on

[Honeycomb](https://github.com/errordlien/Honeycomb) can run Swarm on your server.
You message it in Nectar like anyone else, and it can do things on a schedule and
message you what it found, even with your phone and PC off. It asks in the chat
before it uses a tool. Link it with this app and the same chat shows up in both.
What it can and can't do is in [server/README.md](server/README.md).

## Your data

Chats, attached files, settings and API keys are encrypted on the device, with keys
that the Android Keystore or Windows (DPAPI) lock to that phone or Windows account.
Copying Swarm's folder elsewhere doesn't open them, and neither does a reinstalled
Windows or a password that someone else reset. So chats you'd miss should be on
another linked device or on your own server too. File names and sizes aren't hidden,
and other programs running as you on Windows can still get in. Messages go only to the
provider you pick, to a tool server when the model
uses it, and to a linked device when a chat runs there. If you sign in with
Matrix, settings go to your homeserver as described above, and so do encrypted chats if
you turn that on.

Web connections use post-quantum key exchange where the server has it. The link
between devices uses it as well.

On Windows everything is in `%LOCALAPPDATA%\SwarmData`.

## Releases

Every merge to `main` publishes the nightly release. The APK is signed with the
key in the repository secret `SWARM_SIGNING_KEY`: a PKCS12 file as base64, alias
`swarm`, password `swarm-release`. Keep a copy somewhere safe. Without it, updates
stop installing over the app.

The same key signs a small note beside each installer (`swarm.apk.update`,
`swarm-windows.msi.update`), written by `.github/scripts/SignUpdate.java`. Swarm
only offers an update whose note has that signature.

New versions of libraries are tested and merged by themselves: see
[docs/UPDATES.md](docs/UPDATES.md).

## Building

| Folder | What it is |
| --- | --- |
| `core/` | Models, chats, settings. Plain Kotlin, used by both apps |
| `ui/` | The screens, compiled into both apps |
| `app/` | Android |
| `server/` | The server that does the work, and its browser page. Part of the `desktop/` build. [More](server/README.md) |
| `desktop/` | Windows, a separate Gradle build that needs no Android SDK |

```sh
./gradlew assembleDebug                    # Android
./gradlew -p desktop :core:test :app:run   # tests, then the desktop app
./gradlew -p desktop :app:packageMsi       # Windows installer, on Windows
./gradlew -p desktop :server:installDist && (cd server/tests/page && npm ci && npm test)  # the browser page
```

## Licence

AGPL-3.0. See [LICENSE](LICENSE).

The lettering is [Geist](https://github.com/vercel/geist-font), under the
[SIL Open Font License](ui/src/main/res/raw/geist_font_licence.txt). The icons are
Google's [Material Icons](https://github.com/google/material-design-icons), under
the Apache License 2.0.
