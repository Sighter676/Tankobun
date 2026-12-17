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

## Build a signed release

1. Increase `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Open **Actions → ReadY Release APK → Run workflow**.
3. Select the branch or tag to build.
4. Download the signed `ready-<version>.apk` artifact and test it on a device.
5. Publish the APK in a GitHub release only after it has been tested.

The workflow verifies the APK signature and certificate fingerprint before uploading the artifact. It does not publish a GitHub release automatically.

## In-app updates

The in-app updater remains disabled until a ReadY-specific manifest is published. Once a release channel is ready, configure `READY_UPDATE_MANIFEST_URL` (or `readyUpdateManifestUrl` in local properties) to point to that manifest. Never point it to the upstream Tankobun update feed.
