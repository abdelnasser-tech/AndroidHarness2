<div align="center">

<img src=".github/assets/icon.svg" alt="AndroidHarness 2 logo" width="128">

# AndroidHarness 2

**An AI coding agent and chat assistant that runs on your Android phone.**

No PC needed. No root needed.

<p>
  <a href="https://github.com/abdelnasser-tech/AndroidHarness2/releases/latest"><img src=".github/assets/download-from-github.png" alt="Download from GitHub" height="54"></a>
  <a href="https://discord.gg/NdC5K3XeWF"><img src=".github/assets/join-discord.png" alt="Join our Discord" height="54"></a>
</p>

[![Debug build](https://github.com/abdelnasser-tech/AndroidHarness2/actions/workflows/nightly.yml/badge.svg)](https://github.com/abdelnasser-tech/AndroidHarness2/actions/workflows/nightly.yml)
[![Version](https://img.shields.io/badge/version-4.1--104-blue)](https://github.com/abdelnasser-tech/AndroidHarness2/releases/latest)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)](https://developer.android.com/about/versions/oreo)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

</div>

## About

AndroidHarness 2 is a side-by-side fork of [Sanuu7/AndroidHarness](https://github.com/Sanuu7/AndroidHarness): it installs as `com.androidharness.app2` next to the original app, with its own data, updates and Meta Model API prompt-cache sticky routing. It is not the Google Play listing of the original app. It is a native Android app, written in Kotlin with Jetpack Compose, for working on real code projects from your phone. The agent reads and edits files, runs commands in a real Linux toolchain (bash, git, python, node), pushes to GitHub, drives a browser, and shows every step in a chat you can inspect.

The app has two sections:

- **Code** is the agent. It works inside a project folder with files, shell, git, tests and browser tools.
- **Chat** is for everyday questions, research, writing and brainstorming. It uses read-only tools and can hand work over to Code when a conversation turns into a project.

You can start for free with the built-in provider, which needs no account, or run models fully offline on the device.

## Screenshots

<table>
  <tr>
    <td align="center" width="20%"><img src=".github/assets/showcase/01-code.jpg" alt="Code agent building an app" width="100%"><br><sub>Code agent at work</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/02-chat.jpg" alt="Chat answering a question with a rich card" width="100%"><br><sub>Chat with rich answers</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/03-providers.jpg" alt="Provider picker" width="100%"><br><sub>Switch providers</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/04-code-installation.jpg" alt="Approval card for installing Linux packages" width="100%"><br><sub>Approve before installs</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/05-code-options.jpg" alt="Code chat options menu" width="100%"><br><sub>Chat tools and modes</sub></td>
  </tr>
  <tr>
    <td align="center" width="20%"><img src=".github/assets/showcase/06-settings.jpg" alt="Settings screen" width="100%"><br><sub>Settings</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/07-code-settings.jpg" alt="Coding settings" width="100%"><br><sub>Coding settings</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/08-plugins.jpg" alt="Plugin manager" width="100%"><br><sub>Plugins and skills</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/09-9router.jpg" alt="9Router local router page" width="100%"><br><sub>9Router on the phone</sub></td>
    <td align="center" width="20%"><img src=".github/assets/showcase/10-local-models.jpg" alt="Local models page" width="100%"><br><sub>Offline local models</sub></td>
  </tr>
</table>

## Highlights

- **A real coding agent.** File edits, shell, git, tests, browser control and subagents. Every tool call gets a card you can open to see exactly what happened.
- **An assistant everywhere.** Make AndroidHarness your phone's digital assistant and ask about any screen without leaving the app you are in. Models that cannot see pictures can read the text inside them on the phone.
- **Goals that finish the job.** `/goal` keeps the agent working turn after turn until a separate check agrees the task is done, with parts, a budget and a Resume that keeps its progress.
- **A real shell.** Commands run through Shizuku, Wireless ADB pairing, optional root, a Termux-based Linux toolchain, or a toybox fallback. A shell policy and a secret redactor sit on top.
- **Free to start.** The built-in keyless provider works without sign-up, and local GGUF models run offline. Cloud API keys and ChatGPT accounts are optional.
- **Free speech.** Edge speech is built in with no key, more than 300 Microsoft voices and a sample for each. Groq, OpenAI, ElevenLabs, Deepgram, Cartesia and AssemblyAI can listen, speak or both.
- **Many providers.** Anthropic, Google Gemini, ChatGPT accounts, any OpenAI-compatible endpoint, and fallback chains that switch models when one fails.
- **Research that reads.** Turn on any of eleven search providers; the agent picks one, falls through failures, reads the top pages and returns passages. Shaky statements can be flagged, and a question can be re-run deeper.
- **Plugins, skills and MCP.** Install plugins from npm, GitHub, Claude marketplaces, archives or a folder on the phone, and the agent can manage them when you ask. Plugin commands, binaries and language servers run like Claude Code, and MCP servers connect over stdio or HTTP.
- **Built for long runs.** A foreground service, resume cards, a saved message queue and optional auto-continue keep work safe when the screen turns off or the connection drops. The running notification (9101) is BigText-only with zero progress extras in 4.1-104: the 4.1-103 static-segment Option B failed on device (851 progressSegments lines in 60 seconds, 14.18/s, after unsnoozing), so Option A is implemented, idle explicitly requests no promotion, active-to-idle forces a repost, and a device retest after install is owed; do not re-snooze 9101.
- **Safe by default.** The agent stays inside the workspace, sensitive actions ask for approval, phone control is approved once per chat while destructive changes ask every time, and every change can be reviewed as a diff and undone.
- **22 languages.** Switch the app language at any time without a restart.
- **Prompt cache treated as money.** For Meta `muse-ember-1.1` (cached input $0.002/1M tokens vs $0.07/1M uncached in the app's price table), the frozen system/tool prefix is kept byte-stable across restarts and updates, and pending tool schemas stay frozen out of an existing chat (a compaction fold does not adopt them; a gone tool remains a stub at its frozen index, new tools load tail-only, and only a new chat starts from the current set). Keepalive (on by default, with 24h Meta cache retention) replays the exact prefix with 16-token, thinking-off pings: fixed dense 15-minute spacing through the first 120 idle minutes, then a 20/25/30/45/60/90/120-minute ladder capped by retention evidence with a 10-minute floor (proven survival 0 under a learned ceiling means 10). The first eviction in an idle period repopulates and protects the prefix for at most 8 pings within 2 hours, one repopulation per idle period, and a second eviction stops; a likely-cold ping is skipped before firing for $0. Forward spend (sunk repopulation excluded, next ping reserving the cached price) is budgeted at 0.25 of the cold-miss extra cost in the dense phase, 0.40 early, 0.50 base, and 0.60 only once overnight retention is proven, so the nominal 16th ping lands at 630 idle minutes, not overnight at 1,570. Each ping re-uploads the full prefix (at least 100k tokens, plausibly several MB), so future pings run on unmetered networks, a due ping may use any connected network, and the single metered fallback fires at due+5 minutes at dense/protect spacing and due+30 at wider ladder spacing. A stored legacy 25-minute interval auto-migrates to 15; a chosen sparse 30 minutes or more is kept exact. There is no claimed 22-minute TTL: one 0% probe at about 23 idle minutes was a single observation, not a universal cliff. Cache diagnostics name why a request missed instead of just reporting a percentage.
- **Questions as cards.** When a decision is genuinely yours, the agent asks with a simple card: 2–4 short options (up to 8 for multi-select), a recommended pick, a free-form answer field, and a 5-minute auto-continue on the recommended option if you walk away — the original AndroidHarness behavior, kept deliberately simple.
- **Managed components that update themselves.** CodeGraph and JADX MCP auto-update by default (toggleable, checked at most every 6 hours, never during a run or on a metered network), with checksum-verified downloads (CodeGraph requires a matching published checksum; JADX is digest-verified when upstream publishes one) and rollback to the previous working version on failure. Auto-update never first-installs a component.

## What's new in 4.1

- **Your assistant over any app.** Set AndroidHarness as your digital assistant and ask about what is on screen, by voice or typing, without leaving the app you are in. Models that cannot see images can now read the text inside pictures on the phone.
- **Goals that keep going.** `/goal` turns a task into a loop that keeps taking turns until a separate check agrees it is done, with a turn limit, an optional check command, a budget, named parts, a per-turn change summary and a Resume that keeps its progress. Keep improving can push past done.
- **Backups and setup rebuilt.** Backup & restore streams one file, lets you pick chats, and now carries images and usage stats. Setup is a page-by-page flow that can restore chats and settings, and file access is optional.
- **Memory you can shape.** Folders with colors, trigger words, trigger-only memories, multi-select move and delete, and a zoomable map of how memories connect.
- **Exa joins search.** Exa searches by meaning instead of keywords and can return full page text, alongside the ten existing providers.
- **A calmer chat.** A floating task pill, a slash menu docked on the composer that follows the cursor, editing a sent message's photos and files, background browser screenshots, and per-item trust for workspace tools.

See [CHANGELOG.md](CHANGELOG.md) for the full release notes.

## Getting started

1. Install AndroidHarness 2 (`com.androidharness.app2`, arm64-v8a, Android 8.0+) from [GitHub Releases](https://github.com/abdelnasser-tech/AndroidHarness2/releases/latest), or build it from source. There is no Play Store listing for this fork; the Play listing belongs to the original app and installs a different package.
2. Grant file access if you want it. All files access lets the shell and file tools use real paths; without it the app works in its own folder and asks when a task needs your files.
3. Pick a model. Use the built-in keyless provider, add an API key in Settings, or download a model in Settings → Local models.
4. Recommended: install [Shizuku](https://github.com/RikkaApps/Shizuku), pair Wireless ADB in Settings → Terminal & device, or install the Linux environment from inside the app. This lets shell commands run with proper permissions. Rooted devices can also turn on direct root there.

Then open a workspace and ask for a change, or open Chat for anything that does not need a project. If something feels off, run `/doctor` to test every tool family.

## Features

A short tour of what the app can do. The complete list, with every detail, is in [FEATURES.md](FEATURES.md).

**Code**
- Streaming chat with thinking blocks, tool cards, diffs and verification cards that list every build or test that ran.
- A workspace is one folder, and a project groups workspaces for chats that need several, each editable or read only.
- Plan mode, dual planning (plan on one model, execute on another), subagents and a persistent message queue that can hold send to choose when a queued message is read.
- Goals that keep working across turns until a separate check agrees the task is done, with parts, a turn limit, a check command, a budget and Keep improving.
- Approve phone control once per chat, set reminders, alarms and timers, and schedule a message from the chat itself.
- Scheduled automations that run prompts daily, hourly or on demand.

**Chat**
- Web research across eleven providers, with the top pages read for passages, cited sources, claim checks and adjustable depth.
- Reminders, alarms and timers, photo paste, a single attachment tray and a full-screen gallery.
- Personal Chat agents with their own instructions, model, tools and knowledge files.
- Rich answers with tables, charts, diagrams, images and interactive previews.
- Shared memory with Code, saved answers and voice input and output.

**Assistant**
- Ask about any screen from the phone's assistant gesture, over other apps, by voice or typing, with screen text sent only when the question is about it.
- Read text in images on the phone for models that cannot see pictures.

**Files, editor and Git**
- File manager, tabbed code editor with syntax highlighting, search and replace, and offline language tools.
- Side-by-side diff viewer, per-chat change tracking with undo, and a Build & Test dashboard.
- GitHub sign-in, repository import, commit and push, and pull requests from the app.
- SSH workspaces and FTP or SFTP sync.

**Models**
- Built-in free provider, ChatGPT accounts, Anthropic, Gemini and any OpenAI-compatible API.
- Up to 20 rotating API keys per provider, proxies, custom headers, key testing and fallback chains.
- Voice providers for listening and speaking, including free Edge speech with more than 300 voices.
- On-device GGUF models with optional GPU acceleration, plus 9Router as a local model router.

**Personalization**
- Custom color palettes, a background canvas, experimental glass effects and haptic feedback.
- Expressive settings in named sections, custom settings sections you build yourself, and motion blur on long lists.
- Phone and desktop layouts with keyboard shortcuts.

## Shell access

Commands always run in the strongest environment the device allows.

| Command target | Runs as | Environment |
| --- | --- | --- |
| Privileged commands | shell uid via Shizuku | system access, like adb shell |
| Privileged commands, no Shizuku | shell uid (2000) via Wireless ADB | system access, like adb shell |
| Explicit root requests | UID 0 via the verified root service | full device access, when root is enabled |
| Workspace commands | app uid | Linux toolchain with bash, git, python and node |
| Fallback | app uid | toybox sh when nothing else is installed |

Root is always optional and opt-in. More detail is in [FEATURES.md](FEATURES.md#terminal-and-shells).

## FAQ

**Do I need a PC?**
No. Editing, shell, git, GitHub, SSH, the models, and even building and signing APKs all happen on the phone.

**Do I need an API key?**
No. The built-in provider offers free models without an account, and local models run offline. Keys are only needed for cloud providers.

**Do I need root?**
No. Shizuku or the built-in Wireless ADB pairing gives shell-level access without unlocking the bootloader. Root is supported if you have it.

**Does it work offline?**
Local models do, once downloaded. Web search, page reading and GitHub need a connection.

**Which languages are supported?**
English, Simplified Chinese, Traditional Chinese, Russian, Arabic, Persian, Brazilian Portuguese, German, Spanish, Japanese, Indonesian, Sinhala, Vietnamese, Turkish, Malay, Thai, French, Hindi, Korean, Tamil, Bengali and Filipino.

**Where do my chats and keys go?**
Chat traffic goes only to the provider you choose. Credentials are stored encrypted on the device, and secrets are redacted before they reach a model. Settings backups include API keys only if you ask, and ChatGPT sign-ins are never included.

**Can it damage my files?**
The agent is limited to the workspace, every write shows up as a diff, and changes can be rewound or undone.

**Which devices are supported?**
Android 8.0 and newer, arm64-v8a only: 32-bit and x86 devices are not supported. Local models need a compatible 64-bit device.

## Build from source

You need JDK 17 (CI uses JDK 21), the Android SDK with platform 37, and the pinned NDK 27.2.12479018 for the native local-model code. Without that exact NDK the build configures without native code and the resulting APK has no on-device model runtime.

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Run the unit tests:

```bash
./gradlew :app:testDebugUnitTest
```

Debug APKs are also built on every push to `main` and nightly in the Actions tab. See [CONTRIBUTING.md](CONTRIBUTING.md) for the full setup.

## GitHub setup

In Settings → GitHub, choose **Sign in with GitHub** or **Use a personal access token**.

- Device sign-in shows a code that you enter on GitHub in your browser.
- Only enable workflow access if you need to edit GitHub Actions files.
- Fine-grained tokens need the target repositories and **Contents: read and write**. Editing workflows also needs **Workflows** access.
- Organizations may require approval or SSO authorization.

Importing a repository needs the Linux environment. Clones go into private app storage, so broad storage permission is not required. Pushes never force-push, and each pushed commit is checked against the remote branch.

If a push automation fails, open its history to see the real cause. Common ones are the wrong workspace, missing Git, an SSH remote, missing token permissions, newer commits on the remote, or branch protection. A failed push can be retried with **Push existing commits**.

<details>
<summary>Building with your own OAuth app</summary>

Register a [GitHub OAuth app](https://github.com/settings/developers), turn on **Enable Device Flow**, and set `GITHUB_CLIENT_ID` in the ignored `local.properties` file. Local debug and release builds include that value. The Client ID is not stored in the repository source, docs or public workflows, and no client secret or auth server is used. Builds without it still support token login. Keep a token as a backup, since GitHub rate limits Device Flow for shared OAuth apps.

</details>

## Documentation

- [FEATURES.md](FEATURES.md): the complete feature reference
- [Configuration guide](docs/configuration/README.md) and [JSON Schema](docs/harness.schema.json) for `harness.json`
- [Plugin guide](docs/configuration/plugin-manager.md)
- [Developer repo wiki](repowiki): architecture of the agent engine, tools, providers, MCP and workspaces (inherited from upstream; parts describe an older build)
- [CHANGELOG.md](CHANGELOG.md), [PRIVACY.md](PRIVACY.md) and [SECURITY.md](SECURITY.md)

## Contributing

Bug reports, fixes, tests and documentation are all welcome. Start with [CONTRIBUTING.md](CONTRIBUTING.md) and use the issue forms for bugs and feature requests. Please follow the [Code of Conduct](CODE_OF_CONDUCT.md). Translations are handled on [POEditor](https://poeditor.com/join/project/ZPbHNa9WWc).

## Acknowledgements

AndroidHarness takes ideas and design inspiration from these open source projects:

[Hermes Agent](https://github.com/NousResearch/hermes-agent),
[Aider](https://github.com/Aider-AI/aider),
[pi (ohmypi)](https://github.com/earendil-works/pi),
[OpenCode](https://github.com/anomalyco/opencode),
[Claude Code](https://github.com/anthropics),
[Roo Code](https://github.com/RooCodeInc/Roo-Code),
[Cline](https://github.com/cline/cline),
[browser-use](https://github.com/browser-use/browser-use),
[Termux](https://github.com/termux),
[Shizuku](https://github.com/RikkaApps/Shizuku),
[CodeGraph](https://github.com/colbymchenry/codegraph),
[Caveman](https://github.com/JuliusBrussee/caveman),
[llama.cpp](https://github.com/ggerganov/llama.cpp),
[sora-editor](https://github.com/Rosemoe/sora-editor) and
[Eruda](https://github.com/liriliri/eruda).

## License

Released under the [MIT License](LICENSE).
