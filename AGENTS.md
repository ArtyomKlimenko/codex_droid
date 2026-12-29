# Android updates

The first install is the only time a user should have to find and download an APK by hand. Keep subsequent updates inside Codex Droid, including discovery, the update notice, download, verification and the handoff to Android for confirmation. A user must be able to update without a paired computer or a browser.

For every public release, follow the release checklist in [CONTRIBUTING.md](CONTRIBUTING.md). Preserve the application ID and signing identity. Verify that the stable download link, the update manifest and the signed APK all refer to the same build. Test an upgrade over the previous release with a disposable pairing.

## Release verified changes to everyone

The maintainer authorizes publishing every working, verified version of Codex Droid to everyone by default. When a change to the app or bridge is ready, complete the checklist, push the tested source and tag, publish the signed build and bridge wheel as the latest stable GitHub Release, and verify that an older installation offers the update in the app. Check that the upgraded app reports the new version as current. A local build or a draft alone does not complete the task. No separate release confirmation is needed unless the maintainer explicitly asks to hold publication.

Reproduce the reported user flow in the Android UI with disposable data. If a user reports a problem on a release older than the previous one, also check a direct upgrade from their version. For changes to project discovery, check shared directories, manually moved chats, empty projects and the transition from an older bridge.

If a required check fails, fix the problem and repeat the check before publishing. If an external blocker remains, report the exact failed step, the version users can currently install and what remains to be verified. Keep the last working release available. Never force installation or clear the user's data.
