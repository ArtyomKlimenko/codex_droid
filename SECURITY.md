# Security and privacy

Codex Droid is a **single-owner remote control** for a local Codex installation. It has no shared service and no maintainer access to paired desktops. Use it only with your own trusted devices and account.

## Boundaries

- The phone connects to a private IPv4 address or an explicitly entered HTTPS relay endpoint. The computer generates its own self-signed TLS identity on first launch. The initial certificate probe rejects the handshake before sending HTTP data. Compare all five groups of the SHA-256 fingerprint shown on the phone and PC before entering any code. The comparison string shows the first 80 bits. After confirmation, Android uses a trust store containing the selected certificate and keeps hostname verification enabled.
- A ten-digit pairing code is single-use, valid for five minutes and limited to six wrong attempts. It is printed in an interactive terminal. The phone generates a random 32-byte device credential. The PC stores hashes of the code and device credential. Pairing another device replaces the previous credential.
- One session can browse the owner's Codex chats and submit work with the owner's Codex permissions. Project filtering is an organizational feature. The app does not reduce a permissive local Codex policy. Review local workspace, sandbox, tool and approval settings before pairing.
- Keep the local Codex app-server and PC bridge behind the host firewall. Prefer private networking. In [optional VPS mode](docs/REMOTE.en.md) the PC listens only on loopback unless you also specify a private interface with `--also-lan`. The VPS forwards TCP, which makes the pairing and authenticated HTTPS endpoints reachable through a public port. Limit the exposed listener to trusted sources where possible and keep the SSH reverse port on VPS loopback. The VPS sees connection metadata and may drop traffic. TLS terminates on the PC. Keep the computer, CLI and Android OS updated. A private IP address alone cannot establish trust.
- An explicit change of address can issue a new self-signed leaf with the same PC key and the new address in its subject alternative name. The private key stays in the original PC profile. Before sending its existing credential the phone compares the candidate public key with the pinned one. It verifies the HTTPS connection, including the new name, and requires a successful authenticated sync before replacing its saved address.
- The app includes no analytics service. Pairing and chats use the selected bridge. The optional voice installer contacts Hugging Face to fetch model files. Local Codex may use configured providers, tools and integrations.
- Treat files, messages and model output as untrusted input. Never approve an action you do not understand. The app cannot guarantee that model output or logs contain no secrets.

## Android updates

Starting with 1.2.0, Codex Droid requests a small public `update.json` from GitHub Releases on first use and periodically, including before pairing. GitHub and its download hosts see the network IP address, requested asset and a generic updater user agent. These HTTPS requests contain no bridge credentials, PC address, chat data or device identifier. No new checks start during the offline demo. Disable automatic checks in **More → Check for updates** or **Check for updates** on the setup screen.

Only tapping **Install update** starts an APK download. The app builds the URL from a fixed repository and a numeric version, restricts HTTPS redirects to GitHub release hosts, and checks file size and SHA-256. For both GitHub and paired-PC updates it also verifies the package name, higher version code, version name, build channel and matching signing certificates before handing the file to the Android installer. Android asks for confirmation.

## Local data

Android stores the device credential and recent cached content encrypted with a key in Android Keystore. Preferences and manually downloaded files are separate. Device backup is disabled for this app. Use a screen lock and control notification previews. Temporary recordings and pending downloads may exist in the app's private storage.

The phone can preview and save images attached to a chat. The bridge also recognizes images shared in Codex replies, generated outputs and local image attachments from Desktop. Outside the private archive it accepts regular PNG, JPEG, GIF and WebP files up to 50 MB under the chat working directory or the chat’s own `$CODEX_HOME/generated_images/<thread-id>` folder. It rejects symlinks, hard links and paths that traverse parent directories. The phone requests opaque, chat-specific IDs. Changing or replacing a referenced image requires refreshing the chat. The bridge never fetches remote image URLs. Previews load on tap by default. Automatic loading also uses mobile data when enabled. The phone keeps a small in-memory thumbnail cache and saves originals only when you choose a destination.

The computer stores its identity, pairing database, task history, uploads, chat files, images and preferences under `~/.local/state/codex-droid` or `CODEX_DROID_HOME`. This must be a dedicated private directory owned by the account, mode `0700`. Do not sync it to a public location or place it inside a source checkout. Normal Codex data remains in its own profile. The bridge's desktop data is not separately encrypted at rest. Use disk encryption where appropriate.

## Disconnect or rotate

Run `codex-droid unpair` on the PC to reject future authenticated requests and invalidate outstanding codes. Already-running turns may continue. An offline phone may still display previously cached content until the next authorization check. Files the user saved outside the app are not remotely erased. On a device you control, use **More → Disconnect phone** or clear app storage.

To retire an identity, first stop the bridge and run `codex-droid reset`. This preserves task data and files. Only pair again after checking the new fingerprint on the trusted PC.

## Report a bug

The app's **Report a bug** button previews the app version, Android API level, screen, connection status and any chat turn status from a fixed set of values. You can turn these details off before opening the public form. GitHub displays the account that posts the issue. Crop or cover private details before attaching a screenshot or use the offline demo.

## Report privately

Do not publish private chat content, credentials, pairing codes, unredacted logs or live host addresses in issues. For a sensitive report use [GitHub private vulnerability reporting](https://github.com/ArtyomKlimenko/codex_droid/security/advisories/new) if available. If unavailable, open an issue asking for a private contact channel without including sensitive details.
