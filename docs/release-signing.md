# ReadY release signing

ReadY uses its own Android application ID (`com.ready.reader`) and must use its own release signing key. **Do not reuse the Tankobun release key.** Keep a secure backup of the ReadY keystore; losing it prevents in-place updates to installed ReadY releases.

## Create the key

On a computer with Java 21 and GitHub CLI (`gh`) authenticated to this repository, run:

```sh
signing/create-release-key.sh --set-secrets
```

The script creates a PKCS12 keystore in `~/ready-signing/<date>/`, saves a random password and certificate fingerprint, uploads the key material to this repository's Actions secrets, and stores the fingerprint as a repository variable.

Back up the entire generated folder in at least two secure locations. GitHub does not let you retrieve saved secret values.

## Repository secrets and variables

| Name | Type | Purpose |
|---|---|---|
| `READY_RELEASE_KEYSTORE_BASE64` | Secret | Base64-encoded PKCS12 keystore |
| `READY_RELEASE_STORE_PASSWORD` | Secret | Keystore password |
| `READY_RELEASE_KEY_ALIAS` | Secret | Key alias |
| `READY_RELEASE_KEY_PASSWORD` | Secret | Private-key password |
| `READY_RELEASE_CERT_SHA256` | Variable | Pinned release certificate SHA-256 |
| `ANILIST_CLIENT_ID` | Secret or variable | AniList API client ID |

## Build an installable APK

The **Build ReadY APK** workflow runs unit tests, builds a non-debuggable release APK, signs it with the pinned ReadY key, and uploads the `ready-installable` artifact. The **ReadY Release APK** workflow uses the same signing identity for manually dispatched release builds. Both workflows are intended to produce APKs that can update one another.

Before publishing a new version, increase `versionCode` and update `versionName` in `app/build.gradle.kts`. The signing workflow verifies the APK certificate fingerprint before uploading the artifact; it never publishes a GitHub release automatically.

**Important:** Never distribute the default `assembleDebug` APK. Its automatically generated debug key is not stable between GitHub-hosted runners and Android will reject it as an update. If you are switching a phone from an older APK signed with a different key, make one backup first and expect a one-time uninstall/reinstall. After that transition, use only APKs signed with the permanent ReadY key; future installs should update in place.

## In-app updates

The in-app updater remains disabled until a ReadY-specific manifest is published. Once a release channel is ready, configure `READY_UPDATE_MANIFEST_URL` (or `readyUpdateManifestUrl` in local properties) to point to that manifest. Never point it to the upstream Tankobun update feed.
