# Privacy Policy for AndroidHarness 2

Last updated: December 23, 2026

AndroidHarness 2 (the side-by-side fork, `com.androidharness.app2`) runs on your device. It is a tool that connects to services you
choose and configure yourself. I built it so that your data stays between you
and those services. This page explains what the app handles and what it does
with it.

## What the app stores on your device

Everything the app needs to work is stored locally: your chats and agent
history, files you open or edit through the file manager, your settings, and
the credentials you enter. Credentials such as API keys, GitHub tokens, and
sign-in tokens for MCP servers are kept in encrypted storage that uses the
Android Keystore. Chats and files remain local unless you use a feature that sends them to a service as described below.

## What the app sends, and where

When you use the agent, the app sends your prompts and the context needed to answer
them (which can include file contents and command output from your device) to
the AI provider you configured, for example OpenAI, Anthropic, or any other
OpenAI-compatible endpoint you entered. Web search queries go to the search
service you configured, or to public search engines when no API key is set.
If you connect a GitHub account, you either sign in with GitHub's device
flow (you enter a code on GitHub in your browser) or create a personal
access token on GitHub and paste it into the app. The app checks the token
by calling GitHub's API with it and saves it only after GitHub confirms it
belongs to you. The token is sent only to GitHub: for the check, for
repository requests, and for Git operations. There is no separate login
server between you and GitHub. Inside the Linux toolchain the GitHub token
is materialized in app-private files (mode 0600) so `git` and `gh` can use
it, which means shell commands you approve can read it. If you add an MCP
server, the app talks to that server directly, and any OAuth sign-in
happens between you and that server.

Two built-in exceptions need no key from you: the built-in keyless model
provider receives the prompts you send it, and the built-in Edge speech
voices send the text being spoken to Microsoft's speech service. Voice
providers you configure (for listening or speaking) receive the audio or
text you send them. Prompt-cache keepalive for Meta models is on by
default (you can turn it off in Settings). After a large eligible
chat goes idle, the app periodically replays that chat's existing context to Meta in the
background to keep it cached; it sends nothing new, and it stops on its
own budget and time caps. Each ping re-uploads the full cached prefix —
at least 100k tokens, plausibly several megabytes — first after about
15 idle minutes, every 15 minutes through the first 120 idle minutes,
then spacing longer after full hits, for up to 30 idle hours and up to
3 chats (a selected interval of 30+ minutes is kept). Pings prefer
unmetered networks; on metered data a ping may still run shortly after
its due time. Deleting a chat — directly, by deleting its project, or by
resetting the app workspace — cancels its keepalive and deletes the
stored copy of its prefix, as does truncating or clearing its
history; a ping already in flight at that moment may still complete. Managed
components (such as CodeGraph and JADX) download their updates from
their upstream release pages.

Model requests also carry a stable per-install identifier derived by
hashing a Keystore-held secret (sent as Meta/OpenAI `safety_identifier`,
Anthropic `metadata.user_id`, and prompt-cache routing keys). It identifies
this installation to the provider for abuse and cache routing; it is not
your name, account, or device serial, and no backup path exports it.
Optional features you turn on talk to their own services: the Telegram
gateway, SSH/SFTP and FTP sync, plugin discovery and auto-update, and
in-app update checks each contact the servers they are configured for.

Which services receive data, and what keys they use, is entirely up to you.
If you remove or change a provider, server, or key in settings, the app stops
using it.

## What I collect

The app itself has no analytics, advertising, crash reporting, or telemetry code. Bundled libraries (such as on-device text recognition) run locally; the app does not send them your data.

## Backups

Some app data (chats, images, skills, todos and the app workspace) may be
included in backups handled by your device's backup system and your Google
account settings, and in device-to-device transfers. Credentials, trust and
approval decisions, plugins, debug logs and toolchains are explicitly
excluded from both cloud backup and device transfer, so they must be set up
again on a new device. You can turn backup off in your device's backup
settings. Backups you export from inside the app include API keys only if
you ask for that, and never include ChatGPT sign-ins.

## Children

The app is a developer and power-user tool and is not directed at children
under 13.

## Changes

If the app's data handling ever changes, I will update this page and the
change will be reflected in the app's store listing.

## Contact

Questions or concerns: open an issue at
https://github.com/abdelnasser-tech/AndroidHarness2/issues
