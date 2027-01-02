# Contributing to Codex Droid

Small changes that improve older devices are especially useful. Open an issue for a bug or a focused pull request with a short explanation, the Android version, how you tested and, where useful, a screenshot of the **offline demo**. Never share real conversations or pairing screens with active codes.

## Local checks for coding agents

The [reviewed VibeCode Helper revision](https://github.com/ArtyomKlimenko/vibecode_helper/tree/8a2c2795bec79ed1fbf43c0462293da7a0daab09) supplies the marked rules in `AGENTS.md`, six workflows in `.agents/skills` and a project Stop hook. No experimental modules or reviewer role are enabled.

Run `python3 -IB .vibecode/gate.py` from the repository root with Python 3.11+ and JDK 17 or 21. It checks bridge folder matching, both locales, Markdown, mobile state and release metadata offline. Missing tests, skips and timeouts fail the check. Run the full bridge tests and builds below separately.

Review `.codex/hooks.json`, `.vibecode/checks.json` and their commands before enabling the hook in Codex `/hooks`. To verify the installation, run `python3 /path/to/vibecode_helper/vibe.py doctor .`. To change the checks, edit a copy of the policy outside the repository and preview `vibe.py install . --checks PATH` before repeating with `--apply`. Keep the manifest, hook and managed files together.

## Desktop bridge

Use a Linux workstation with Python 3.11 or newer. From a fresh checkout run the following.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -e . build
python -m unittest discover -v
python -m build --wheel
```

Tests use temporary directories and synthetic data. To exercise an installed [Codex CLI](https://developers.openai.com/codex/cli/) with an isolated profile and a local fixture for model responses, run `CODEX_DROID_TEST_CLI=1 python -m unittest tests.test_cli -v`. This checks actual thread creation, resume and history without using your account.

See [bridge benchmarks](docs/BRIDGE_BENCHMARKS.md) for reproducible measurements of project grouping, history paging, SQLite contention and interrupted transfers. For additional static checks with Ruff, mypy and the voice extra installed, run the following.

```bash
ruff check .
ruff format --check .
mypy --follow-untyped-imports --check-untyped-defs --explicit-package-bases codex_droid scripts
```

- `codex_droid/__main__.py` starts the private listener. `identity.py` and `pairing.py` handle the desktop certificate and one-device enrollment.
- `server.py` and `wire.py` implement the authenticated HTTPS interface and bounded transfers.
- `codex_adapter.py` talks to the local [app-server](https://developers.openai.com/codex/app-server/). `library.py` and `projects.py` turn desktop state into mobile pages. `jobs.py` tracks independent turns, questions and file handoff.
- `voice.py` runs the optional offline recognizer. `preview.py` produces small images in a separate worker.

## Android app

Build on Linux with Bash 4+, Python 3, JDK 17 or 21, zip and the Android SDK. Set `ANDROID_HOME` to your SDK. The script uses platform 34 and Build Tools 35.0.0 by default. To use other installed paths, set `DROID_ANDROID_JAR` and `DROID_BUILD_TOOLS`. There is no Gradle download or embedded server configuration.

```bash
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-34" "build-tools;35.0.0"
./build.sh debug
adb install -r out/Codex-Droid-debug.apk
python scripts/check_release.py out/Codex-Droid-debug.apk dist/*.whl --channel debug
```

Use a dedicated emulator for testing. A development key cannot install over a public release. The package is `io.github.codexdroid`. Android UI code lives under `android/src/io/github/codexdroid`. Keep the two string catalogs in sync. The Android client uses system APIs and targets phones as old as API 28. Check narrow screens with the keyboard open. Keep long histories paged, avoid full-size bitmaps in lists and do network and disk work off the UI thread.

### Manual checks

1. With networking disabled, try the offline demo, select a reply, switch folders, change effort and exit. It should return to setup without creating a device pairing.
2. With a disposable profile and a trusted PC, pair once, restart Android and reopen the same chat. Revoke access and verify that the next server response returns the app to setup.
3. Exercise a long reply, attachment round-trip, background question, cancellation and reconnection. Check both English and Russian at 360 dp width.
4. In the **Reduce battery use** demo, swipe to the final column and open the table. Check the first column and the navigation arrows after rotating the phone. For longer replies, try a 150-row table and a fenced log over 4,800 characters. Verify that copying includes the last line and that you can zoom and pan a chart attachment.
5. On an isolated emulator, test a newer release, a current build, loss of connectivity, a corrupt APK, a different channel and a different signer. Check that the first request fetches only metadata, the notification opens the update panel without pairing, and the banner works with notifications off. During a slow download enter and exit demo, rotate, background the app and revoke PC access. Reopen the panel, cancel installation and try again. Turn off automatic checks and verify that the scheduled job is gone. Keep test builds on a separate signing key.

6. On an isolated profile, switch a paired phone from a private address to a test relay with the same PC key. Check that the draft survives, the phone rejects another key without sending its credential, and a disconnected SSH link recovers. Test the final configuration on mobile data with Wi-Fi off.

### Chat and attachment regression checks

Use a disposable phone, bridge profile and files. Serve test web links from a loopback HTTP fixture accessible through the emulator.

- Start a chat while scrolled down, type a draft and go back. Reopen it from the top of Chats. Delay the next task sync, send once and refresh the library after the PC assigns the thread. Check for one row and one run. Repeat with the previous bridge.
- Give three chats identical titles in one project and another the same title in a different project. Expand the first group, open distinct histories, then check search, favorites, a manually moved chat and one with no project. Check an empty project and two projects sharing one directory.
- Tap links in a sent message, a quoted or bold reply, a table and the end of a long reply. Include a URL with balanced parentheses, query parameters, a fragment and punctuation after it. Check the browser destination and request count. Long press to select, scroll, and tap outside a link. None of those gestures should navigate.
- Cancel the picker. Add a photo, interrupt a document upload, retry and restart Android. Verify the draft and both attachments. Compare received bytes with the originals. Select multiple documents, remove one, and verify only retained files arrive. Check that a file over 25 MB is rejected before upload.
- Open a returned file from both its label and its card. Cancel the first save, retry, and compare the saved bytes. Check that a missing file cannot open an unrelated attachment.

## Release notes for maintainers

The phone must be able to discover and install the next release in the app. GitHub CI only builds a debug APK. For each stable release follow this checklist.

1. Increase `VERSION_CODE` and `__version__` in `codex_droid/__init__.py` together. Update the wheel links in both readmes. Build one clean wheel in `dist/` and run `./build.sh release`. The build generates `out/update.json` from the signed APK.
2. Obtain the previous public APK from its versioned release and check its published checksum. Run `python scripts/check_release.py out/Codex-Droid.apk dist/*.whl --previous-apk /path/to/previous.apk` even on a clean workstation. This verifies both signatures, the application ID, the signing certificate and the version increase. Inspect the diff and archives. Test an upgrade over the previous release with a disposable pairing. Confirm that the pairing, existing chat, favorite and draft survive. Repeat discovery through installation with a separate test pair of builds, no paired computer and no browser. Include the slow-download and cancellation checks above.
3. Draft the tag `vX.Y.Z` at the tested commit. Attach `Codex-Droid.apk`, `update.json`, the versioned wheel and `SHA256SUMS` covering the other three files. Preserve the exact filenames. Download the draft and verify against local checksums before marking it latest.
4. Fetch [update.json](https://github.com/ArtyomKlimenko/codex_droid/releases/latest/download/update.json) and the [stable APK link](https://github.com/ArtyomKlimenko/codex_droid/releases/latest/download/Codex-Droid.apk) without credentials. Verify the bytes match the versioned files. On an older public APK without a paired PC, check that the app offers this release from GitHub. Install it through the app and confirm that the upgraded app reports the new build as current.

Signing files are created outside the repository in `~/.local/share/codex-droid-signing`, configurable via `DROID_SIGNING_DIR`. Keep a secure backup of the release key and password. A new key cannot update older installations. Never commit signing material, local bridge state or personal test data. Distribute forks under a distinct application ID and your own signing key.

Use [MIT](LICENSE) for contributions. No command in this guide uploads a build or publishes to a package registry.
