# ReadY

**ReadY** is a personal Android manga reader fork based on [Tankobun](https://github.com/Tankobun/Tankobun).

It keeps the core on the Android device: your library, reading progress, cache, downloads, preferences and source configuration are stored locally. AniList can optionally provide catalog metadata and account synchronization. Compatible source extensions are managed inside the app.

## Current project identity

- App name: ReadY
- Android application ID: `com.ready.reader`
- AniList redirect URI: `ready://auth/anilist`
- Minimum Android version: Android 10 (API 29)
- Release version baseline: `1.0.0`

The internal Kotlin package names remain unchanged from the upstream project to avoid a risky package-wide refactor. The installed Android app has its own application ID and can coexist with the original Tankobun installation.

## Build without Android Studio

The **Build ReadY APK** GitHub Actions workflow builds the debug APK in GitHub's cloud. Push to `ready-rebrand` or `main`, or run the workflow manually.

1. Open the repository's **Actions** tab.
2. Select **Build ReadY APK**.
3. Open the successful run and download the `ready-debug` artifact.
4. Extract the APK and install it on an Android device.

A debug APK is for testing. It is signed with the standard Android debug key and cannot be updated in place by the separately signed release APK.

## AniList setup

Create an AniList API client at https://anilist.co/settings/developer and use this callback URL:

```text
ready://auth/anilist
```

Add the client ID as the `ANILIST_CLIENT_ID` repository variable or secret so GitHub Actions can include it in the build. Without it, the APK can still build, but AniList sign-in will not be configured.

## Release signing

Official release APKs use a new ReadY signing key. Never reuse Tankobun's signing key. Follow [the ReadY release-signing guide](docs/release-signing.md) before publishing the first signed release.

The in-app update checker is intentionally disabled until ReadY has its own published update manifest. This prevents the fork from checking or downloading Tankobun releases.

## Upstream and licensing

ReadY is a modified fork of Tankobun. The upstream project and its contributors are acknowledged; this project is not affiliated with or endorsed by the Tankobun authors, AniList, MangaBaka, extension authors, or content providers.

The original [MIT licence](LICENCE.md), [third-party notices](NOTICE.md), bundled component licence files and attribution requirements are retained. Catalog data, artwork, extensions and manga content remain subject to their own owners' terms and licences.

ReadY does not host or bundle manga chapters, source extensions, extension repositories or content feeds. Only access content and services that you are authorized to use.
