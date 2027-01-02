# Release signing

The release key belongs to the owner. It is never committed, and nobody else should generate it. Losing it means later builds cannot update an installed TuckCue.

## Create it once

```sh
keytool -genkeypair -v -keystore ~/tuckcue-release.jks -alias tuckcue -keyalg RSA -keysize 4096 -validity 10000
```

Keep the file and its passwords in two places outside this repository, such as a password manager and an offline drive.

## Build locally

Set these as environment variables, or in `~/.gradle/gradle.properties` (your user directory, not the project's):

```
TUCKCUE_KEYSTORE=/absolute/path/tuckcue-release.jks
TUCKCUE_KEYSTORE_PASSWORD=…
TUCKCUE_KEY_ALIAS=tuckcue
TUCKCUE_KEY_PASSWORD=…
```

`./gradlew :app:assembleRelease` then writes `app/build/outputs/apk/release/app-release.apk`. With none of them set the build stays unsigned; with only some it fails.

## Build in CI

Add repository secrets `TUCKCUE_KEYSTORE_BASE64` (`base64 -w0 tuckcue-release.jks`), `TUCKCUE_KEYSTORE_PASSWORD`, `TUCKCUE_KEY_ALIAS` and `TUCKCUE_KEY_PASSWORD`. The `Signed release` job runs on pushes to `main` and manual runs only, and uploads `tuckcue-release-apk`. Without the secrets it shows as **skipped** and no signed APK exists; the `Check for a signing key` job says so in its summary. Anyone who can push a workflow change to a branch and start it manually can use these secrets, so keep write access to yourself.

## Moving from a debug build

A debug build and a release build have different signatures, so Android will not update one with the other. Export an encrypted backup, uninstall, install the release build and restore.
