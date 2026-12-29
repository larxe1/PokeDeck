# PokeDeck Project Notes

## Distribution and Self-Updating

PokeDeck distributes signed Android APKs using Google Drive as the primary update source and GitHub Releases (`larxe1/PokeDeck`) as the fallback mirror.

### Persistent Google Drive IDs

- Folder (`PokeDeck Releases`): `1_QDUArSgmsBukFBEM8vaP516N-Q5rdMm`
- APK (`PokeDeck-arm64-v8a.apk`): `1s62rQNjd_n4eW7zJIqYotCyn7S0aYV3u`
- Manifest (`PokeDeck-version.json`): `1dvozYjBz0BcJkVccFuaMb8MQOIY91dxE`

These file IDs are mirrored in `version.json` and `app/src/main/java/com/pogooverlay/app/core/update/AppUpdateChecker.kt`.

### Android Release Signing

- Keystore path (outside git): `C:\Users\ecmat\.pokedeck-signing\pokedeck-release.jks`
- Local properties path (outside git): `C:\Users\ecmat\.pokedeck-signing\signing.properties`
- Key alias: `pokedeck`
- GitHub Actions secrets: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`

Never commit keystores, passwords, or `.env` files to the repository.

### Mandatory Google Drive Update Order

Always update files in place so persistent IDs never change:

1. Build and verify the signed release APK locally with `apksigner verify --verbose --print-certs` (reject `CN=Android Debug`).
2. Compute exact `apkSizeBytes` and lowercase `sha256` from the verified APK.
3. Upload the signed APK first:
   `gdrive mutate update 1s62rQNjd_n4eW7zJIqYotCyn7S0aYV3u "<path-to-app-release.apk>"`
4. Write the enriched manifest JSON as UTF-8 without BOM with updated version, build, notes, `apkSizeBytes`, `sha256`, `downloadUrl`, and preserved Drive file IDs.
5. Upload the manifest JSON last:
   `gdrive mutate update 1dvozYjBz0BcJkVccFuaMb8MQOIY91dxE "<path-to-PokeDeck-version.json>"`
6. Verify unauthenticated download of the live Drive manifest returns valid JSON (not HTML).

### GitHub Releases Fallback

Pushing a `v<version>` tag triggers `.github/workflows/release.yml`, which verifies lockstep between `version.json` and `app/build.gradle.kts`, runs unit tests, builds the signed release APK, verifies the signature is not `CN=Android Debug`, generates enriched `release-assets/version.json`, and publishes the GitHub Release.
