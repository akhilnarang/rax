---
name: release-and-ci
description: How Rax is built, signed, versioned and published. Covers the release signing key and where it lives, version codes for preview builds, the R8 and resource settings and why each is there, native library rules (ABIs, 16 KB pages), the Go library in the build, the preview workflow, and Google Play requirements. Use when touching build files, R8 rules, signing, versions or the GitHub workflow.
---

# Release builds and CI

## Application IDs

The release build is `de.uditkaro.rax`, and the debug build adds `.debug`, so both can be
installed at once with separate data. Both flavors use the same IDs.

## Flavors

- `github` is the APK that CI publishes on GitHub. It updates itself from GitHub's releases.
- `play` is the bundle for Google Play. Play does not allow an app to update itself, and it
  restricts `REQUEST_INSTALL_PACKAGES`, so this flavor has no updater.
- The updater (`app/src/github/kotlin/.../update/`) and its permissions and receiver
  (`app/src/github/AndroidManifest.xml`) are in the `github` source set. The `play` source set has
  an `Updater` with the same API that offers no update, so code in `main` uses `graph.updater` in
  both flavors. The `UpdateState` types the UI reads are in `main`.

## Signing

- The release key is `release.jks`, with its passwords in `keystore.properties`, both at the
  repository root and both ignored by git. The same key is in the GitHub repository secrets
  `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and
  `RELEASE_KEY_PASSWORD`.
- Android installs an update only if it is signed with the same key. If the key is lost, every user
  must uninstall Rax to install a newer build, so keep a backup of it outside the repository.
- Without `keystore.properties`, a local release build signs with the debug key, so it still
  installs for testing. CI always writes the file from the secrets, and a missing secret fails the
  build. A preview is never signed with the debug key.

## Versions

- Gradle properties set the version: `-Prax.versionCode=<n> -Prax.versionName=<name>`. Without
  them the build is versionCode 1, version 1.0.0.
- CI uses the workflow run number as the versionCode and `1.0.0-preview.<n>` as the name, so each
  preview installs over the one before. A local build (versionCode 1) does not install over a
  preview, because Android refuses downgrades.

## R8 and resources

The release build uses R8 in full mode with `proguard-android-optimize.txt`, and in addition:

- `-repackageclasses` moves classes into one package with short names, for a smaller dex.
- Kotlin's parameter, platform-value and field null checks (`Intrinsics.checkNotNullParameter`
  and similar) are removed with `-assumenosideeffects`. `!!` and `checkNotNull()` keep their
  checks, because code relies on them throwing.
- `android.r8.optimizedResourceShrinking` and `isShrinkResources` remove unused resources.
- `localeFilters += "en"` drops the translations inside libraries, because Rax itself is in
  English only.
- `dependenciesInfo.includeInApk = false` leaves out the dependency list that only Google Play
  reads.
- `noCompress += ".ttf"` stores the fonts uncompressed, in the APK and in the bundle, so
  `Font.Builder` maps them from the APK. A compressed font is copied whole into memory each time
  it loads, and the two fallback fonts are 3.3 MB and 2.6 MB. It makes the APK about 7.7 MB
  larger.

Keep rules that must stay:

- The gomobile Java glue (`go.**` and `de.uditkaro.rax.tailnet.libtailnet.**`, in
  `tailnet/consumer-rules.pro`) is called from Go through JNI by name.
- `ghostty/consumer-rules.pro` keeps `GhosttyVt` and `GhosttyVtCallbacks` whole, because the JNI
  library registers and calls their methods by name.
- kotlinx.serialization brings its rules in its own jar, so no rules for `@Serializable` classes
  are needed.

After any rule change, test a release build on a device: R8 problems show up only at run time.

## Native libraries

- Rax ships arm64-v8a and x86_64 only (`abiFilters`). x86_64 is for emulators.
- Google Play requires native libraries built for 16 KB memory pages for apps that target Android
  15 or later. Check after changing a native dependency: `llvm-readelf -lW` on each `.so` must show
  LOAD alignment `0x4000`, and `zipalign -c -P 16 -v 4 app.apk` must pass.
- The Go library is built during the Gradle build by `tailnet/build-go.sh`, with `-trimpath` and
  `-s -w`. See the `tailnet` skill.
- `libghostty_jni.so` is built with Zig during the Gradle build by `ghostty/build-native.sh`, with
  a 16 KB max page size. See `ghostty/README.md`.
- It is built with `ReleaseFast`, because parsing, rewrapping on resize and snapshot decoding run
  in it, partly under a lock the main thread also takes. That makes it about 0.5 MB larger per ABI
  than `ReleaseSmall`.

## Preview workflow

`.github/workflows/preview.yml` runs on every push to `main`. Its job holds the signing key and a
token that can publish releases, so each action is pinned to a full commit SHA, with its release in
a comment after it, and checkout keeps no token in git (`persist-credentials: false`). The publish
step reaches GitHub with `gh` and `GH_TOKEN`. To move an action to a new release, look up the commit
of its tag with `gh api repos/<owner>/<repo>/git/ref/tags/<tag>`; when that object is a `tag`, the
commit is `object.sha` of `gh api repos/<owner>/<repo>/git/tags/<sha>`. `mlugg/setup-zig` (a mirror
of its Codeberg repository) has no release on Node 24 yet: v2.2.1 runs on Node 20, which GitHub
marks as deprecated.

1. It installs the SDK packages with `sdkmanager`. The platform package is
   `platforms;android-37.2`, the `compileSdk` of the modules. It reads the NDK version from `gradle/libs.versions.toml`.
2. It sets up JDK 21, Go from `tailnet/go/go.mod` and Zig at `minimum_zig_version` in
   `ghostty/native/build.zig.zon`, and restores Zig's cache for the Ghostty build. It writes the
   signing key from the secrets, runs the unit tests and `assembleGithubRelease`, and compiles
   the `play` flavor so that a change in `main` cannot break it unnoticed.
3. It publishes the APK as a prerelease tagged `preview-<run number>`, with the number padded to
   five digits (`preview-00012`), and the commit message as the notes. GitHub lists releases by
   the day of their commit, newest first, and within one day by tag name as text, so without the
   padding `preview-11` would sort below `preview-6`. Its API uses the same order, and the updater
   reads only the first page.

## Updates

- A `github` release build checks GitHub's releases when it comes to the foreground, at most
  every 30 minutes (`app/src/github/kotlin/.../update/Updater.kt`). The newest `preview-<n>` tag with an APK is an update when `n` is
  greater than the build's version code. Debug builds do not check, because their application ID
  differs and a preview would not replace them.
- Installing streams the APK into a `PackageInstaller` session. The first time, Android asks the
  user to let Rax install apps, and to confirm the update. Play Protect can also ask to scan the
  app. After Rax installed itself once, `USER_ACTION_NOT_REQUIRED` lets later updates install
  without asking (Android 12 and later).
- Android installs an update only with the same signing key, so a local build, which signs with
  the debug key, can test everything up to the install, which then fails with
  `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.

## Google Play

- Build the bundle with `./gradlew :app:bundlePlayRelease -Prax.versionCode=<n>
  -Prax.versionName=<name>`. It is written to
  `app/build/outputs/bundle/playRelease/app-play-release.aab`.
- Each upload needs a higher versionCode than the one before. Use a number above the newest
  preview's, so that a phone with a preview installed takes the Play build as an update, which works
  when Play signs with the same key as the previews.
- Keep code that installs or downloads APKs out of `main`. It belongs in the `github` source set.
- Background alerts run a foreground service of type `specialUse`, with a subtype property in the
  manifest. Play asks for a written reason for this type and a link to a video of the feature when
  the app is submitted.
- `ACCESS_LOCAL_NETWORK` (Android 17) and `POST_NOTIFICATIONS` (Android 13) are runtime
  permissions. Rax asks for them when the user does something that needs them: saving a LAN host,
  or turning on background alerts. Before Android 13, notifications need no permission, and Rax
  opens the notification settings when the user turned them off.
