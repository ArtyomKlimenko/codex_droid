# Running your own bridge

**You need your own computer, working Codex CLI and access to a model for live chats.** Installing the Android app alone lets you explore the offline demo. The project does not provide a hosted backend, shared account, free model credits or remote access to the developer.

[Quick start](../README.md#quick-start) · [Инструкция на русском](../README.ru.md) · [Data and permissions](../SECURITY.md)

## Choose a connection

| Connection | On the computer | On Android |
| --- | --- | --- |
| Home Wi-Fi | `codex-droid --host 192.168.1.5` with your LAN address | Enter the computer address shown in the terminal |
| [Tailscale](REMOTE.en.md#tailscale) | `codex-droid --tailscale` | Connect Tailscale and enter the printed address |
| [Your VPS](REMOTE.en.md#your-own-vps) | After TCP relay setup, run `codex-droid --relay droid.example.org:19443 --ssh droid-vps` with your own host and SSH alias | Enter the full `https://` address, including the port |
| Private network away from home | Connect both devices to your private network. Use `--host` with the computer's private IPv4 | Enter the same private address and port |
| USB or emulator | `codex-droid --host 127.0.0.1` and, from another terminal, `adb reverse tcp:18765 tcp:18765` | Enter `127.0.0.1` |

The default port is 18765. A custom port from 1024 through 65535 is supported with `--port`. The terminal prints the full address. The PC listener accepts IPv4 loopback, LAN ranges and the shared address range used by some private overlays. Relay mode binds to PC loopback by default. To retain your home IP, add [an explicit private listener](REMOTE.en.md#keep-your-wi-fi-address). Use only a network you trust. If your firewall prompts, allow access from your own device on that network. **Keep inbound ports on your home router closed.**

USB requires [Android Platform Tools](https://developer.android.com/tools/adb) and an authorized computer. Remove the mapping with `adb reverse --remove tcp:18765` and disable USB debugging when finished.

## First run

Run `codex-droid` under the same OS user as Codex CLI. Start in the directory where you normally work or pass `--workspace /path/to/project`. The bridge reads the profile selected by `CODEX_HOME`, with the usual default of `~/.codex`. The workspace flag changes the default folder for new chats, **not the account-wide scope of this bridge**.

If you prefer an isolated setup, use a separate OS user and a separate Codex login. Each user should run their own bridge. Do not share the pairing code.

Pair at an interactive terminal. Compare every group of the fingerprint, then enter the code. Keep the computer awake and the process running. The server remembers its private address, port and pairing. VPS mode requires an explicit `--relay` at each launch. It does not start automatically at login. Stop it with Ctrl+C after outstanding tasks finish.

| Command | Purpose |
| --- | --- |
| `codex-droid` | Start the bridge. On first run, select your IP address. |
| `codex-droid check` | Verify the last advertised address and certificate from the PC without sending a pairing code. |
| `codex-droid pair` | Print a new one-use code and the PC fingerprint in another terminal. No code is printed to redirected output. |
| `codex-droid unpair` | Revoke current access and cancel pending codes. |
| `codex-droid reset` | While stopped, remove the listener settings and identity, keeping chat data. For a new IP on the same PC use **More → Change PC address** instead. |
| `codex-droid voice` | Install the optional speech model after adding the voice dependencies. |
| `codex-droid storage` | Show approximate logical bytes by category. Omit document names. |
| `codex-droid storage --clean` | While stopped, remove expired, unused uploads and partial transfers older than 24 hours. |
| `codex-droid storage --documents` | List archived document names, sizes and IDs in a private terminal. |
| `codex-droid storage --delete-document ID` | While stopped, permanently remove one archived document after typing the confirmation. Its chat link will stop working. |

Unsent uploads expire after 24 hours. The bridge prunes old task records after 30 days and keeps the latest 100. Saved documents and images have no automatic expiry. The cleanup command preserves chat records, archived documents and images. Desktop Codex may need the image files to reopen older turns. Deleting a document does not erase any copies already exported from the phone.

## Using the app

- The folder picker includes empty projects and reads the current desktop catalog when available. With a CLI-only profile, the first folder appears after a thread has been saved. Start a new chat in the default working directory if the list is empty.
- Long-press a chat to mark it as a favorite on this phone. History opens at the latest message. Load older pages from the top.
- The model picker uses the catalog reported by your local CLI. Reasoning levels and usage information depend on the provider. Plan mode can ask for more input. Use Standard mode to carry out the plan.
- Start up to six phone tasks in different chats. The PC continues processing while the phone disconnects. Use **Tasks** to reconnect. User-input questions time out after an hour. Review approvals before responding. If desktop Codex controls an active chat, you may need to answer, steer or stop from that window.
- Attach up to 20 files, 25 MiB per file and 80 MiB total. Select **Share** in another app to send material into a draft. Ask for a finished file explicitly. The bridge archives files offered in the per-turn output directory up to 50 MB each. It does not expose a general file browser.
- **Chats** shows the main Codex quota windows. Tap the remaining percentages for details or refresh. Automatic checks run while the list is visible, at most once every three minutes unless a task finishes.
- If the active turn accepts steering, you can send it an update. Otherwise, queue one follow-up to run after it succeeds. When an idle window holds the chat on the PC, the bridge can withdraw its own unconsumed entry. Retry after closing that window or choose to open a copy, review the draft and send it there.
- **More → Images in chats** defaults to **Load on tap**. **Always load previews** uses mobile data for visible thumbnails. The download arrow opens the Android file picker after the original passes verification. A changed project image requires a chat refresh.
- **More** includes notification behavior, popup questions, text size, rotation, transfers and usage. Android or manufacturer battery restrictions can delay notifications. Open the app to resync after a force stop.

## Dictation

Optional, on the **computer** only. The first command adds the decoder to your pipx environment. The second downloads the multilingual Whisper small model from Hugging Face. Allow about half a gigabyte for model files in addition to the Python dependencies.

```bash
pipx inject codex-droid 'faster-whisper==1.2.1' 'av==18.1.1' --force
codex-droid voice
```

For a source installation, install `python -m pip install '.[voice]'` in your virtual environment instead of the pipx injection. Restart the bridge after setup. Tap the microphone twice to start and finish a recording, then edit the transcript before sending. Recording recognition runs in an offline CPU worker. A submitted transcript follows the normal Codex request path.

The two pinned packages are tested together on Linux. Run both commands again if an older setup reports an M4A decoding error. The voice command checks the decoder with a short, locally generated silent recording before downloading weights. It reuses an existing local model. See [the maintainer checks](../CONTRIBUTING.md) before changing either dependency.

- `CODEX_DROID_VOICE_MODEL` overrides the model directory. Use a pre-downloaded faster-whisper model with local tokenizer files.
- `CODEX_DROID_VOICE_LANGUAGE` can be `en`, `ru` or another supported language. Leave unset for detection.
- The bridge has no dependency on voice packages for regular text chat.

## Updating

**Android 1.2.0 and later.** The app checks the latest stable GitHub release on startup and about every 12 hours when connected. The background schedule depends on Android. A small version file is enough to check. The PC may be off.

1. Tap the notification or the banner on the Chats or setup screen. You can also tap **More → Check for updates** at any time. Exit the offline demo first.
2. Tap **Install update** to download and verify the APK inside Codex Droid.
3. If prompted, open settings, allow installs from Codex Droid and go back. Confirm the upgrade in Android. Keep the existing app installed to retain pairing and local data.

You can turn off **Check GitHub automatically** in the update panel. With system notifications disabled, available updates still appear in the app. If GitHub is unreachable on the phone, a paired PC can offer a verified APK as `update.apk` in the bridge state directory. Choose **Check for an update on the PC**.

**Android 1.0.0 and 1.1.0.** These builds only check the paired PC. Run the [one-time command in the 1.2.0 notes](https://github.com/ArtyomKlimenko/codex_droid/releases/tag/v1.2.0) on that PC as the bridge user. It verifies the download and puts `update.apk` in `~/.local/state/codex-droid` or `CODEX_DROID_HOME`. Open **More → Check for updates** on the phone and confirm the upgrade. The existing bridge can stay running.

The 1.4.0 project, queue and local image features require bridge 1.4.0 or later. To update the bridge, stop it after active tasks finish and install the new wheel URL with `pipx install --force "URL"`. Use the actual versioned wheel link from Releases. Keep your state directory private.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Command missing | Run `pipx ensurepath`, reopen the terminal and run `codex-droid --version`. Python 3.11 or newer is required. |
| No connection | Keep the bridge running. Check the IP, port, firewall and Wi-Fi client isolation. A phone on a guest network may not see other devices. |
| Fingerprint changed | Stop. Confirm the PC address and whether its identity changed. Revoke the old session and pair again from a trusted terminal. |
| No code | Run `codex-droid pair` directly in an interactive terminal. Codes expire in five minutes and after six wrong attempts. |
| Chat list empty | Verify `codex login status`, the selected OS user, `CODEX_HOME` and the CLI version. Closed or archived threads may not be listed. |
| Large files stall | Start with 256 KiB chunks and try 64 KiB or 11 KiB on unreliable connections. **Whole files** can be faster on stable networks. |
| Phone lost | Run `codex-droid unpair` immediately. See [security notes](../SECURITY.md) for what revocation can and cannot clear. |
