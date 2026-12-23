# Builds, tags and releases

[Build and release](https://github.com/doudar/AfferFree/actions/workflows/build-release.yml) automatically publishes a standard GitHub release for every successful push to `main`, including PR merges and 0.x versions. Pull requests build and test without publishing.

For a [Bike+ USB trace](BIKE_PLUS_USB.md), download the separate `AfferFree-vVERSION-usb-debug` Actions artifact. It contains the debug APK tested on the emulator, capture instructions and checksums. The artifact expires after 14 days. CI checks for the USB log tag in debug builds and rejects it in regular release builds.

The [v0.2.1 prerelease](https://github.com/doudar/AfferFree/releases/tag/v0.2.1) also includes that run's debug APK and its checksum for direct download. The workflow limits this exception to that prerelease. Debug APKs use a separate signing key.

## Automatic releases

Merge into `main` to release a patch. No version edit, tag push or manual run is needed. Release runs [queue one at a time](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency) so the next build sees the previous tag.

The [version script](../scripts/ci/version.sh) reads the highest numeric `vMAJOR.MINOR.PATCH` tag and updates [gradle.properties](../gradle.properties) in the runner before Gradle starts. For example, after `v0.3.0` with Android code `4`, the next two merges produce `v0.3.1` with code `5` and `v0.3.2` with code `6`. The APK and packaged source ZIP contain the release version. The Git tag points to the tested merge commit, whose checked-in properties remain the baseline for that series. Use the release's `AfferFree-VERSION-source.zip` to rebuild with the same version.

Only the publish job has write access. It creates the tag after tests and checksum verification, checks the tag target and publishes the assets in the same run. A failed build leaves the version available. Rerunning a tagged commit reuses its tag and leaves an existing published release unchanged. If an upload left a draft, inspect its assets before retrying. An older untagged commit cannot publish over a newer release.

To start a new minor or major series, set `afferfreeVersion` to the desired first version and `afferfreeVersionCode` above the latest released Android code in the same PR. The merge publishes that version, then automatic patch increments resume.

## Manual builds and tags

In **Build and release**, choose **Run workflow**. The default `build` stores artifacts only. Choose `prerelease` or `release` on `main` to publish an unreleased commit using the same version selection. Explicit tag pushes must match the checked-in version. Those pushes retain the previous convention of prereleases for 0.x and standard releases for 1.0.0 onward.

## Android signing

**Configure signing before merging to `main`.** Releases and prereleases require the same project key. Missing credentials or a certificate mismatch stop packaging before automatic tagging and publication. Pull requests and manual `build` runs use a single-use test key and produce `-test-key.apk` previews. The signing tests also use disposable keys.

Reuse the existing project key if one exists. For a new signing identity, run this once in PowerShell with JDK 21. Enter a strong password when prompted and back up the keystore and password securely outside Git. Losing the key prevents in-place updates. See the [Android signing guide](https://developer.android.com/studio/publish/app-signing).

```powershell
$ks = "$HOME\AfferFree-release.p12"
$keytool = "$env:JAVA_HOME\bin\keytool.exe"
if (Test-Path -LiteralPath $ks) { throw "Keystore already exists. Reuse it." }
& $keytool -genkeypair -storetype PKCS12 -keystore $ks -alias afferfree -keyalg RSA -keysize 3072 -validity 10950 -dname "CN=AfferFree"
& $keytool -list -v -keystore $ks -alias afferfree
```

In **Settings → Secrets and variables → Actions → Variables**, add the repository variable `AFFERFREE_CERT_SHA256`. Copy the public certificate fingerprint after `SHA256:` in the last command's output. Both plain hex and colon-separated pairs work. Keep this value fixed across releases.

Under **Secrets**, add the following [repository secrets](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets).

| Secret | Value |
| --- | --- |
| `AFFERFREE_KEYSTORE_BASE64` | Base64 of the binary keystore, without wrapping |
| `AFFERFREE_KEY_ALIAS` | Signing key alias, `afferfree` in the example |
| `AFFERFREE_STORE_PASSWORD` | Keystore password |
| `AFFERFREE_KEY_PASSWORD` | Optional key password, defaults to the store password |

Treat the Base64 string like the keystore itself. With [GitHub CLI](https://cli.github.com/manual/gh_secret_set) signed in, send it directly to the repository secret from the same PowerShell session. Check the target repository first, especially when working in a fork.

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes($ks)) | gh secret set AFFERFREE_KEYSTORE_BASE64 --repo doudar/AfferFree
```

Alternatively, on a trusted PC with clipboard sync disabled, run the following in the same PowerShell session.

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes($ks)) | Set-Clipboard
```

Choose **New repository secret**, name it `AFFERFREE_KEYSTORE_BASE64`, paste into **Secret** and select **Add secret**. Clear the clipboard immediately and remove the entry from clipboard history if enabled.

When switching from an earlier test-key or debug APK, uninstall `org.afferfree` once before installing the project-signed APK. This clears its app data. Future releases signed with the same project key can update in place.

## Verification and downloads

The build runs the protocol and CLI tests, checks Android lint, builds debug and release packages, and runs Binder tests on an Android emulator. Hosted builds use the [Google Cloud Maven Central mirror](https://storage-download.googleapis.com/maven-central/index.html) to reduce rate limiting on shared runners. A client APK with its own UID binds to the service. Its motor requests use test doubles. The emulator checks that missing USB hardware returns a connection error.

[The packaging check](../scripts/ci/verify-usb.sh) verifies the USB and equipment actions, stock package query and service metadata. It allows the six legacy Binder descriptors, the passive binding's explicit package and component, and the exact `peloton_platform` setting used for G700 detection. It still rejects the former stock bridge and other matching DEX strings.

| File | Purpose |
| --- | --- |
| `AfferFree-VERSION.apk` | Project-signed Android service |
| `AfferFree-VERSION-test-key.apk` | Preview only, excluded from publication |
| `AfferFree-VERSION-client.aar` | Android client library with generated Binder bindings |
| `AfferFree-VERSION-cli.zip` | Desktop serial reader and synthetic examples |
| `AfferFree-VERSION-source.zip` | Buildable source, tests, wrapper, docs and CI |
| `AfferFree-0.2.1-usb-debug.apk` | Bike+ diagnostic build for the v0.2.1 prerelease only |
| `SHA256SUMS.txt` | Checksums of all uploaded APKs, the AAR and both ZIP files |

Download the release assets into the same directory and run `sha256sum -c SHA256SUMS.txt`. Run [apksigner](https://developer.android.com/tools/apksigner) with `verify --verbose --print-certs` on the APK. Compare `Signer #1 certificate SHA-256 digest` with the project fingerprint and the release notes. The file checksum changes with each build.

The [packaging script](../scripts/ci/package.sh) expects the Gradle outputs from the [workflow](../.github/workflows/build-release.yml), Android Build Tools 36.0.0, JDK 21, Bash, unzip, OpenSSL and sha256sum. Set `OUT_DIR` to an empty directory. Use `bash scripts/ci/package.sh build` without credentials for a preview, or `bash scripts/ci/package.sh release` with the signing settings above as environment variables. Run `bash scripts/ci/test-signing.sh` to exercise both paths with disposable keys.
