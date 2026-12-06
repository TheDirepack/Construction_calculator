<img src="assets/icon.svg" width="64" height="64" alt="">

# Construction Calculator

An Android toolbox for electricians and builders. It starts with a feet-inch-fraction calculator;
conduit bending, conduit fill, voltage drop, pull planning and linked "runs" come next. See
[docs/ROADMAP.md](docs/ROADMAP.md).

## Foot-Inch Calculator

| Key sequence | Means |
| --- | --- |
| `5` `'` `3` `½` | 5' 3 1/2" (fraction keys sit above the keypad) |
| `5` `'` `3` | 5' 3" |
| `7/16` | 7/16" |
| `5` `'` `3` `"` `1` `/` `2` | 5' 3 1/2", typing the fraction by hand |
| `2` `.` `5` `'` | 2' 6" |
| `5` `'` `+` `6` | 5' 6" (a number with no unit mark, next to a length, counts as inches) |

- Exact fraction math. Results round to the chosen precision (1/2 through 1/64). An ≈ marks a rounded result, with a note saying whether it was rounded up or down.
- **Auto** display (the default): work in inches and the answer comes back in inches (96" − 55 7/8" = 40 1/8"); use feet and it answers in feet-inches. You can also force ft-in or in from the row above the keypad.
- Tracks dimensions: ft × ft gives sq ft, × ft again gives cu ft, ft ÷ ft gives a plain count.
- Shows a live result while you type, saves history, and converts to decimal feet, inches, mm and m.
- Tap the result or a conversion to copy it, for example as `7' 11-7/8"`. Long-press ⌫ to clear.

## Building

Requires JDK 17+ (21 recommended) and the Android SDK with platform `android-37.2`.

```sh
scripts/gw :app:assembleDebug           # APK → app/build/outputs/apk/debug/
scripts/gw :core:measure:test :core:model:test :core:electrical:test   # engine/model tests
scripts/gw :app:compileDebugKotlin      # everything compiles
```

`scripts/gw` is `./gradlew` with the JDK picked and a lock so concurrent agents don't run builds
at the same time.

## Testing

```sh
./gradlew test testDebugUnitTest          # JVM and Android local unit tests
./gradlew :app:connectedDebugAndroidTest # App tests on a connected Android device
```

[Android CI](.github/workflows/android-ci.yml) runs a tiered pipeline on pull requests,
pushes to `main`, version tags and manual runs. Preflight (wrapper validation and CI shell syntax)
gates the JVM/Android unit tests and Android lint. Those gate the existing API 36 x86_64 emulator
instrumentation, which gates the optimized release APK build. All Android build jobs use SDK 37.2
and JDK 21. Use a disposable emulator for local instrumentation runs because the tests exercise
app storage. The Actions jobs upload available Gradle logs and test reports on success and failure. The instrumentation job also captures device logs before
shutting down the emulator when the test command fails. APK build and emulator boot failures are
reported in their own steps.

The app tests drive `MainActivity` through Compose semantics. PDF import and export substitute a
local URI for the system picker's result, then use the app's real file handling. The two-page
`field-plan.pdf` fixture is an original synthetic test asset. It contains two source text labels,
one line per sheet, and a 90° rotation on page two. Some existing JVM reference tests in
`core/plans` skip when their optional reference corpus is absent. The device tests use the
checked-in fixture.

## CI releases

Ordinary PR, main and manual builds stop at release-build qualification and attach an **unsigned**
optimized APK candidate for inspection. A push of a version tag `vMAJOR.MINOR.PATCH` on a commit
reachable from `main` enables the final signing/publication job, only after all prior tiers pass.
The tag must match `app/build.gradle.kts`'s `versionName`. Increment `versionCode` for each new
installable release to support Android upgrades.

Before the first release, configure the GitHub Actions environment named `release` with a
persistent signing key and these secrets:

- `RELEASE_KEYSTORE_BASE64`: base64 of the release keystore file (keep an offline backup).
- `RELEASE_STORE_PASSWORD`: keystore password.
- `RELEASE_KEY_ALIAS`: key alias.
- `RELEASE_KEY_PASSWORD`: private-key password.

Restrict the environment to authorized release tags and configure any desired approval rules.
Never generate a new release key for each build or use a debug signing key for public releases.
Missing credentials fail the final tier; they are not needed for PRs or main checks. The release job
signs the exact qualified APK from the same workflow run, checks its signature/alignment/package
identity and publishes an APK, SHA-256 checksum and build information. It creates a draft first and
publishes only after asset upload; if publication fails, inspect the draft before retrying. Existing
releases/assets are not overwritten automatically. The instrumentation suite exercises the debug
APK; optimized release qualification checks build and package integrity, not device behavior of
the signed release APK. ML workflows remain separate; formal proof CI is tracked in #24 and
will become a gate when actual verified code exists.

## Architecture

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): module map, how tools share values, projects
(plain JSON files) and the single Settings screen, and how to add a tool.
