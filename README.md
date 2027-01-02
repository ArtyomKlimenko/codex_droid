<div align="center">

# Codex Droid

**Requires your own computer running Codex CLI and your own Codex account.**

The APK includes an offline demo. Live chats connect to the PC you pair.

[Download the APK](https://github.com/ArtyomKlimenko/codex_droid/releases/latest/download/Codex-Droid.apk) · [Quick start](#quick-start) · [По-русски](README.ru.md) · [Contribute](CONTRIBUTING.md)

Android 9+ &nbsp; · &nbsp; Native Java &nbsp; · &nbsp; English and Russian &nbsp; · &nbsp; MIT

<img src="docs/media/recent.png" width="23%" alt="Chats and favorites">
<img src="docs/media/chat.png" width="23%" alt="Chat on a narrow phone">
<img src="docs/media/question.png" width="23%" alt="A question with suggested replies">
<img src="docs/media/effort.png" width="23%" alt="Reasoning effort picker">

</div>

Codex Droid is an independent, self-hosted Android companion for [OpenAI Codex](https://developers.openai.com/codex/cli/). The APK is under **250 KiB**. It uses Android Views, paged history and small file transfers. Your computer runs Codex, processes images and handles optional dictation.

**Try it first.** Install the APK and tap **Try offline demo**. Open the weekly forecast chat and pick a layout. All examples are fictional, run in memory and disappear when you leave the demo. No computer, account or network is needed for this preview.

**Reduce battery use** is a sample chat about forecast refresh intervals. It leaves phone settings unchanged. Swipe across the table to compare columns or tap **Open** to keep the header in view. Tables and code blocks have their own copy buttons. In a connected chat, open an image and pinch or double-tap to zoom in on chart labels.

**Install once.** From version 1.2.0, your phone checks GitHub Releases automatically. Tap the notification or the update banner, tap **Install update**, then confirm in Android. This works even without a paired computer. You can check now or turn off automatic checks under **More → Check for updates**.

**Already on 1.0.0 or 1.1.0?** These versions check the paired PC. Use the [one-time command in the 1.2.0 release notes](https://github.com/ArtyomKlimenko/codex_droid/releases/tag/v1.2.0) to offer the upgrade from your computer. Keep your existing bridge and pairing. [Update details](docs/SETUP.md#updating)

**New in 1.5.3.** Recent chats show their project. Tap the number beside a title to expand conversations with that exact title in the same project. Tap the title to open the most recent one. Search, favorites and folders still list each chat separately. When you return from a new chat, its draft is at the top. Web links now work in your own messages and replies, including tables. Tap an attachment name in a reply to use its file card. The 1.5.2 PC bridge still works.

**New in 1.5.2.** Open **Chats** to resume a new draft, including a draft saved in 1.5.1. Each folder and the default working directory have their own draft. After you send, you can reopen the request while the PC creates the chat. If the PC could not start it, open the failed request and tap **Restore draft**. Only you can send it again. The 1.5.1 PC bridge supports these changes.

**Full access.** With version 1.5.0 or later on both devices, choose **Access → Full access** before sending your first message in a new chat. This uses the same unsandboxed mode as Codex Desktop.

The update banner shows the available version. To see the version installed on the phone, open **More** and look under **Check for updates**. You can upgrade directly from 1.2.0 to the latest release. For the full project list, queued messages and images from project folders, also update the PC bridge using the [quick start](#quick-start) below. Then open **Folders** and tap **Refresh**. Your pairing stays in place.

## Connect over mobile data

**[Remote access guide](docs/REMOTE.en.md)** · With 1.3.0 you can use the same address at home and on the go. Connect Tailscale on both devices and run `codex-droid --tailscale`. If you already manage a VPS, the guide also covers an optional TCP relay with a reverse SSH tunnel and no phone VPN.

To move an existing pairing, upgrade both components and use **More → Change PC address**. Android checks the original PC key before saving the new address. Favorites and drafts stay on the phone.

## Quick start

For real tasks, use your own computer with Codex CLI, Python 3.11+ and [pipx](https://pipx.pypa.io/stable/installation/). The bridge is tested on Linux. It uses POSIX APIs. Native Windows is not supported. Choose home Wi-Fi, Tailscale or your own TCP relay.

1. **On your computer**, [install Codex CLI](https://developers.openai.com/codex/cli/), sign in with `codex login` and check that `codex` works. Install the bridge from this release. When upgrading, let active jobs finish, stop the bridge and add `--force`. From a source checkout, use `pipx install .`.

   ```bash
   pipx install "https://github.com/ArtyomKlimenko/codex_droid/releases/download/v1.5.3/codex_droid-1.5.3-py3-none-any.whl"
   ```

2. For home Wi-Fi, run `codex-droid` in your project directory. Choose the computer's private IPv4 address when prompted. Keep the terminal open. To specify the address directly, run `codex-droid --host 192.168.1.5` using **your** PC's address.
3. **On the phone**, install [Codex-Droid.apk](https://github.com/ArtyomKlimenko/codex_droid/releases/latest/download/Codex-Droid.apk) from [Releases](https://github.com/ArtyomKlimenko/codex_droid/releases). Enter the address printed by the bridge and tap **Check address**.
4. **Compare all five fingerprint groups** on the phone and computer. Stop if any differ. If they match, enter the ten-digit code from the terminal within five minutes.
5. Open **Folders** to resume a chat, or tap **New**. Keep the computer awake and the bridge running.

Run `codex-droid pair` in a second terminal for a new code. A successful pairing replaces the previous device. Run `codex-droid unpair` on the PC to revoke access.

## What you can do

| On your phone | What happens |
| --- | --- |
| Browse projects | Search chats, long-press a favorite, load earlier messages and reopen cached history. The bridge uses desktop projects when available and groups CLI threads by directory otherwise. |
| Choose how Codex works | Select a model, reasoning effort and Plan mode where available. See remaining usage on **Chats** and reset times in **More**. |
| Switch between tasks | See elapsed time, progress, changed files and short diffs. Respond to questions, steer or stop requests started on the phone. |
| Continue an active chat | Send a follow-up to the current task or queue a message for the next turn. If an idle desktop window keeps the chat locked, close it and retry or choose to continue in a copy with the same history. |
| View images | Tap a card to load a preview, tap again to zoom or use the download arrow to save the original. For automatic previews, select **More → Images in chats → Always load previews**. |
| Share files | Add pictures and documents through Android's file picker or Share menu. Ask Codex to send back a file, then choose its destination. |
| Dictate | Install the [optional speech model](docs/SETUP.md#dictation) on your PC. Review the transcript before sending. |
| Report a bug | Review the optional diagnostics from **More → Report a bug**, then describe the problem and attach a screenshot in the public GitHub issue form. |

A running desktop window can retain control of its own turn. Some actions, including approvals for those turns, may need that window. The remote client uses your existing Codex provider, account limits and permissions. It does not include model access.

## Where your data goes

```text
Android  ── HTTPS ──▶  Your computer  ── local socket or stdio ──▶  Codex CLI
                                                                        │
                                                                 Your provider
```

The APK ships without a server address, server certificate, account, analytics SDK or bot credentials. A fresh installation cannot connect to the maintainer's computer. The bridge uses the [Codex app-server protocol](https://developers.openai.com/codex/app-server/). Prompts and relevant context may go to the provider configured in Codex.

**Treat a paired phone like access to your desktop Codex account.** The workspace option picks a starting directory. It does not restrict which chats the account can see or what Codex may do. Keep the listener private, lock the phone and use the minimum Codex permissions you need. See [security and storage](SECURITY.md).

## More

- [Network options, speech, updates and troubleshooting](docs/SETUP.md)
- [Build the APK, test the bridge and open a pull request](CONTRIBUTING.md)
- [Release files and checksums](https://github.com/ArtyomKlimenko/codex_droid/releases/latest)
- [MIT license](LICENSE)

Codex Droid is a community project. It is not affiliated with or endorsed by OpenAI.
