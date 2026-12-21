# Releasing diaglib

**Decision (2026-12-20): diaglib 1.0.0 is released only after real matches pass** with it on the robot
(QUAL2's match logs checked). Until then nothing is tagged or published; QUAL2 uses a locally built AAR.

The version is already set for 1.0.0 in two places, which must agree with the tag:

- `gradle.properties`: `VERSION_NAME=1.0.0` (the Maven version; the Publish workflow overrides it with the tag
  name, so the tag must be exactly `1.0.0`).
- `MatchLog.VERSION = "1.0.0"` in `diaglib/src/main/java/com/eclipse30618/ftc/diaglib/log/MatchLog.java` (written
  into every log header and `DESCRIBE`).

## 1. Test

From the repository root, with `local.properties` pointing at the Android SDK:

```sh
./gradlew :diaglib:testDebugUnitTest          # all unit tests, socket tests included
./gradlew :diaglib:build                      # what CI and the Publish workflow run (assemble + tests + lint)
grep -n 'VERSION_NAME\|VERSION = ' gradle.properties diaglib/src/main/java/com/eclipse30618/ftc/diaglib/log/MatchLog.java
```

Before tagging, also check on the robot: build QUAL2 against this commit's AAR
(`./gradlew :diaglib:assembleRelease`, then `diaglib/build/outputs/aar/diaglib-release.aar` into QUAL2's
`libs/diaglib-match.aar`), play the matches, and open their `.wpilog` files in AdvantageScope and
EclipseDashboard.

## 2. Merge to main

The work is on branch `next`; releases are tagged on `main` (CI runs on `main`):

```sh
git checkout main
git merge --ff-only next
git push origin main
```

## 3. Tag (this publishes)

This repository's tags are bare versions (`0.5.0`, not `v0.5.0`), annotated. **Pushing the tag starts the
Publish workflow** (`.github/workflows/publish.yml`, triggered by tags matching `[0-9]+.[0-9]+.[0-9]+`), which
runs `gradle :diaglib:build` and `gradle :diaglib:publishToMavenCentral` with `VERSION_NAME` set to the tag. A
`v1.0.0` tag would not match the trigger (and would make the version `v1.0.0`).

```sh
git tag -a 1.0.0 -m "Release diaglib 1.0.0: WPILOG match log, live protocol 3, AdvantageScope RLOG"
git push origin 1.0.0
```

The workflow needs these repository secrets (Settings → Secrets and variables → Actions), passed to Gradle as
the vanniktech plugin's properties:

| Secret | Gradle property |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME` | `mavenCentralUsername` (a Central Portal user token's name) |
| `MAVEN_CENTRAL_PASSWORD` | `mavenCentralPassword` (the token's password) |
| `SIGNING_KEY` | `signingInMemoryKey` (the ASCII-armored GPG private key) |
| `SIGNING_PASSWORD` | `signingInMemoryKeyPassword` |

`gradle.properties` sets `mavenCentralPublishing=true`, `mavenCentralAutomaticPublishing=true` (the upload is
released without a manual step in the Central Portal) and `signAllPublications=true`.

**Without GitHub Actions** (publish from the laptop instead of pushing the tag first): put the same four
properties in `~/.gradle/gradle.properties` (never in the repository), then

```sh
./gradlew :diaglib:publishToMavenCentral
```

and push the tag afterwards (the workflow would then try to publish 1.0.0 again and fail on the existing
version; that failure is harmless, or delete the workflow run).

Check the result at <https://central.sonatype.com/artifact/com.eclipse30618.ftc/diaglib> (it can take 10–30
minutes to appear, longer to be searchable).

## 4. GitHub release

```sh
gh release create 1.0.0 --title "diaglib 1.0.0" --notes-file <(sed -n '/^## 1.0.0/,/^## 0.5.0/p' CHANGELOG.md | sed '$d')
```

Then change "1.0.0 (not released yet)" in `CHANGELOG.md` to the release date, and in QUAL2 replace
`implementation files('../libs/diaglib-match.aar')` with `implementation "com.eclipse30618.ftc:diaglib:1.0.0"`.

## Before the first release, check

- The POM's project URLs in `gradle.properties` (`POM_URL`, `POM_SCM_URL`, `POM_SCM_CONNECTION`:
  `Itkan-silicon-valley/DiagServer`; `POM_SCM_DEV_CONNECTION`: `Eclipse-30618/DiagServer`) differ from the git
  remote (`github.com/Tawasaw/DiagServer`). Make them the repository's real home; Maven Central shows them.
- `POM_DESCRIPTION` describes 1.0 (match logging and live diagnostics), not the old schema bus.
