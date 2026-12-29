# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & test commands

The Android SDK is at `~/Android/Sdk` (not in `PATH`; `ANDROID_HOME` unset). Prefix Gradle invocations with `ANDROID_HOME=$HOME/Android/Sdk`, and use `~/Android/Sdk/platform-tools/adb` and `~/Android/Sdk/emulator/emulator` directly. The machine has KVM and headless emulators work (`-no-window -gpu swiftshader_indirect`); AVDs `Pixel_9a`, `Phone_Screenshots` (1080x2160) and `Tablet_MisDineros` (2560x1600) exist under `~/.android/avd/`. `Pixel_9a` is configured with `hw.ramSize=2048`, which is **not enough** for `connectedAndroidTest` on the `google_apis_playstore` image: the `lowmemorykiller` kills the app process before the first test runs and the only symptom is `Test run failed to complete. Instrumentation run failed due to Process crashed.` with `Starting 0 tests`. It is not an app bug. Launch with `-memory 4096` (or raise `hw.ramSize` in its `config.ini`); the other two AVDs already have 4096. There is no `cmdline-tools` (no `avdmanager`/`sdkmanager`) — create AVDs by cloning an existing `.avd` dir and editing `config.ini`.

```bash
# Unit tests (JVM, no device needed)
./gradlew test

# Single test class
./gradlew test --tests "com.parra.misdineros.domain.usecase.CalcMonthlySpendUseCaseTest"

# Lint
./gradlew lint

# Debug APK
./gradlew assembleDebug

# Instrumented tests (needs connected device or emulator)
./gradlew connectedAndroidTest
```

`versionCode` is derived from `git describe --tags --long` (`major*1_000_000 + minor*10_000 + patch*100 + commits-since-tag`, see `versionCodeFromDescribe` in `app/build.gradle.kts`), never from `rev-list --count`, which can go backwards after a rebase. Gradle wrapper requires JDK 21. The CI uses `actions/setup-java@v6` with `temurin` JDK 21.

AGP 9 uses **built-in Kotlin**: the `org.jetbrains.kotlin.android` plugin must not be applied (AGP fails if it is), and `jvmTarget` comes from `compileOptions.targetCompatibility`. AGP drags its own Kotlin Gradle plugin version at runtime (2.3.10 since AGP 9.2), so the root `build.gradle.kts` pins `libs.kotlin.gradle.plugin` on the buildscript classpath to keep the compiler, the compose/serialization plugins and KSP on `libs.versions.kotlin`. Upgrade AGP and the Gradle wrapper together (AGP 9.4 needs Gradle ≥ 9.6; AGP 8.x breaks on Gradle ≥ 9.6), and Hilt must stay ≥ 2.59 (older Hilt Gradle plugins use the legacy `BaseExtension` API that AGP 9's new DSL removes).

Room schema files are exported to `app/schemas/` (tracked in git). When changing any `@Entity` or `@Database` version, bump `version` in `@Database` and add a migration or `fallbackToDestructiveMigration`. When bumping the Room dependency itself, diff `app/schemas/` afterwards: if the exported JSON is byte-identical the `identityHash` is unchanged and existing installs open their database untouched.

Instrumented test names must be plain identifiers, **not** backticked names with spaces. D8 rejects those below DEX 040 (`Space characters in SimpleName are not allowed`), which needs minSdk 35. Backticks are fine in `src/test/` (JVM) but break `connectedAndroidTest`. The CI runs only `test`/`lint`/`assembleDebug`, so instrumented breakage is not caught automatically — run `connectedAndroidTest` locally after touching `androidTest/` or any model it constructs.

## Releases

There are no version numbers in the code: `versionName`/`versionCode` come from the tag (see above), so a release is an **annotated tag** `vX.Y.Z` pushed on the merged `master` commit. `release.yml` builds and signs the APK/AAB and creates the GitHub Release. Bump minor for new features, patch for fixes only.

Preparing one (the usual flow): a `release/vX.Y.Z` branch from `master` that updates the user-facing feature lists for whatever shipped since the last tag — `README.md` → Características and the feature cards in `docs/index.html` (keep the 6-card grid; extend an existing card instead of adding one) — then a PR to `master`. `docs/index.html` reads the version from the latest GitHub Release, so it needs no bump.

The release body is the **tag message**, not something the action reads on its own: a step in `release.yml` fetches the annotation through the GitHub API (not git, since `actions/checkout` can leave the tag lightweight) and passes it as `body_path`, and `generate_release_notes: true` appends GitHub's PR list below it. Before that step existed, v1.7.0 shipped with only the PR list even though its tag carried long notes. Write the tag message for users, in Spanish, in the format of `v1.7.0`/`v1.8.0`: first line is the title (rendered `##`), a short paragraph, then sections as a bare line followed by `- ` items (rendered `###`; e.g. Novedades, Cambios de comportamiento, Datos, Interno). Mention backup/DB compatibility whenever the Room version or the backup format changes. Create it with `git tag -a vX.Y.Z -F <file>` and `git push origin vX.Y.Z`. A lightweight tag produces a release with only the PR list.

## Architecture

Single-module Clean Architecture by packages. Dependency flow: `presentation → domain ← data`.

```
core/           — utilities with no Android/domain dependencies (MoneyFormatter, DateUtils, AppError)
domain/         — pure Kotlin: models, repository interfaces, use cases
data/           — Room entities+DAOs, repository impls, DataStore, mappers, seeding
backup/         — MisDinerosBackupAgent (Auto Backup), BackupCrypto (AES-256-GCM)
designsystem/   — MisDinerosTheme, Color, Typography, Shape, reusable Compose components
presentation/   — screens + ViewModels (one sub-package per screen)
notifications/  — WorkManager workers + scheduler
di/             — Hilt modules (DatabaseModule, RepositoryModule, WorkerModule)
```

### Key design decisions

**Money as Long (minor units).** All monetary amounts stored and computed as `Long` in minor currency units (e.g., cents). Never use `Double` for money. `MoneyFormatter` handles display conversion. `Subscription.monthlyAmountMinor` / `annualAmountMinor` normalise between cycles; use cases must not repeat that arithmetic inline.

**Auto-advancing renewals.** Subscriptions store `billingAnchorDay` (original billing day-of-month) alongside `nextRenewalDate`. `AdvanceDueRenewalsUseCase` recomputes and persists past-due renewal dates for active subscriptions (handles several missed cycles at once) so a subscription never stays anchored in the past, disappears from Home, or stops notifying. `BillingCycle.nextRenewal(from, anchorDay)` re-anchors with `min(anchorDay, daysInMonth)` (a day-31 subscription keeps the 31st across months with fewer days). It runs on app start, in the daily worker, and after an import. The use case is triggered from those three places only. `MIGRATION_1_2` (Room v2) adds `billingAnchorDay` and backfills it from the day-of-month of the existing `nextRenewalDate`. The backup JSON does not carry the anchor — `toDomain` derives it from the date's day.

**Category deletion reassigns, never cascades.** `subscriptions.categoryId` is `NOT NULL` with FK `ON DELETE SET DEFAULT` and no column default, so SQLite would fail with `NOT NULL constraint failed` when deleting a category that is in use (Room enables `PRAGMA foreign_keys`). `CategoryRepositoryImpl.delete()` runs inside `withTransaction`: it refuses built-ins, ensures `Category.FALLBACK_ID` (`builtin_otros`) exists, moves the subscriptions there via `SubscriptionDao.reassignCategory`, then deletes. Backup restore avoids the same trap by deleting subscriptions before categories.

**Money input parsing lives only in `MoneyFormatter.parseToMinor`.** It uses `BigDecimal` with `HALF_UP`; the old `(amount * 100).toLong()` truncated 4,35 to 434 because 4.35 × 100 is 434.999… in binary floating point. Do not reintroduce `Double` parsing in ViewModels.

**Editing preserves `isPaused` and `billingAnchorDay`.** `SubscriptionEditUiState.toSubscription()` is a pure function: the anchor is recomputed only when the user changed `nextRenewalDate`, otherwise the original anchor is kept (an anchor-31 subscription showing 28 Feb must not become anchor-28). Paused state is never reset by an edit.

**Startup must degrade, never crash-loop.** The settings `DataStore<Preferences>` is provided by `DataStoreModule` through `SettingsDataStore.create(file)`, which installs a `ReplaceFileCorruptionHandler` (a corrupt `settings.preferences_pb` is replaced by defaults instead of throwing `CorruptionException` on every read), and `observe()` catches `IOException` and emits defaults. The background coroutine in `MisDinerosApplication.onCreate` carries a `CoroutineExceptionHandler` that logs; without it any exception there (failed Room migration, unreadable DB) reaches the thread's default handler and kills the app on every launch. `ImportDataUseCase` calls `NotificationScheduler.schedule()` with the imported settings so the daily chain re-anchors immediately, not at the next launch.

**Backup import is the only untrusted input; `BackupAssets` sanitises it.** Asset names from the JSON are never used as paths (a `../../databases/x.db` name would overwrite app files): each image is written to `files/icons/<uuid>.<ext>` with the extension taken from the binary signature, and anything that is not a recognised image is skipped (icon falls back to `initial`). Imported `iconRef` values are filtered by `BackupAssets.resolveIconRef`: only `bundled:` and resolved `asset:` survive, any `file:` path becomes `initial`. Limits: 32 MB per backup file (read with a cap, not `readBytes()`), 8 MB per image. Both use cases use `java.util.Base64` (minSdk 26), not `android.util.Base64`, so they stay JVM-testable; the encoded output is identical to the old `NO_WRAP` form.

**Lazy seeding.** Categories (`CategoryRepositoryImpl`) and FX rates (`FxRepositoryImpl`) seed their data on first access via `Flow.onStart { seedIfEmpty() }`, not in `RoomDatabase.Callback` (there is no callback registered on the database).

**User-visible text lives in `res/values/strings.xml`.** Composables use `stringResource`; ViewModels never hold display strings, they expose `@StringRes Int?` (see `SubscriptionEditUiState.nameError`). Messages carried by exceptions from the use cases (`BackupState.Error`) are the one remaining exception. WorkManager brings its own `RECEIVE_BOOT_COMPLETED`; the app does not declare it.

**FX rates.** `BundledFxRates.generateEntities()` produces ~650 cross-rate pairs (NxN via EUR triangulation) from 25 hard-coded base rates. These are seeded once to Room and are then editable. All conversion goes through `FxRepository.convert()`, which returns `null` when the pair is missing (it used to silently apply 1.0). The spend use cases return `SpendTotal(totalMinor, excludedCurrencies)`: unconvertible subscriptions are left out of the total and their currencies are surfaced in Home and Stats. Editing a rate goes through `FxRepository.setRateFromEur()`, which rewrites the inverse and every cross pair through that currency (`FxCrossRates.derive`); upserting only EUR↔X left the other ~50 pairs stale.

**Shared subscriptions store the full price.** `Subscription.sharedWith` is the total number of people paying (the user included; `1` = not shared, max `MAX_SHARED_WITH` = 10). `amountMinor` is always the full price; `myShareMinor` (per charge), `myMonthlyShareMinor` and `myAnnualShareMinor` are the user's equal share (`Subscription.shareOf`, HALF_UP), the annual one computed from the exact annual amount. The four spend use cases sum the share, never `amountMinor`; screens show the share first and the full price as secondary text, and the renewal notification shows both. Room DB is at `version = 3`: `MIGRATION_2_3` adds `sharedWith INTEGER NOT NULL DEFAULT 1` (the entity's `@ColumnInfo(defaultValue = "1")` must match or Room rejects the migrated schema). `SubscriptionDto.sharedWith` defaults to 1 for old backups and is clamped to `1..MAX_SHARED_WITH` on import. `MigrationTest` (androidTest) runs the real migrations against `app/schemas/`, which is exposed as androidTest assets; `room-testing` needs kotlinx-serialization ≥ 1.8.1 at runtime, and AGP aligns androidTest with the app's version, so do not downgrade it.

**Annual amounts are never reconstructed from the monthly figure.** `Subscription.monthlyAmountMinor` rounds annual/12 and `annualAmountMinor` is exact; `CalcAnnualEquivalentUseCase` sums annual amounts directly, so 100,00/year no longer comes back as 99,96.

**Icon references.** `Subscription.iconRef` is a string discriminated union: `"bundled:<key>"` for catalog icons, `"file:<absolutePath>"` for user-uploaded images, `"initial"` fallback. `Category.iconKey` uses `"emoji:<char>"`, a Material key, or `"file:<absolutePath>"`.

**User images go through `IconStorage`, never raw copies.** `IconStorage.importFromUri` decodes with sampling (`ImageDecoder` on API 28+, which also applies EXIF rotation), scales to `ImageSizing.STORED_MAX_SIDE` (512 px) and re-encodes as JPEG 85 into `files/icons/` or `files/category_icons/`. Raw copies of camera photos weighed several MB each, were decoded at full size on the main thread in every list, and a handful blew the 25 MB Auto Backup quota (both dirs are in the backup rules), silently stopping backups. Files are deleted when no longer referenced: `SubscriptionRepositoryImpl`/`CategoryRepositoryImpl` delete the previous file on `upsert` with a different ref and on `delete`; `PruneOrphanIconsUseCase` (app start and after import) removes anything in the managed dirs not referenced by a subscription or category. `IconStorage.delete` only touches files whose canonical parent is a managed dir. UI decoding goes through `rememberFileBitmap` (`designsystem/component/FileBitmaps.kt`), off the main thread and sampled to the drawn size.

**Hilt + WorkManager.** `MisDinerosApplication` implements `Configuration.Provider` and injects `HiltWorkerFactory` to wire Hilt into WorkManager. Do not call `WorkManager.initialize()` elsewhere.

**Daily notifications are self-rescheduling one-time work, never `PeriodicWorkRequest`.** A 24h periodic request re-anchors to the time the last run *actually* executed (Doze defers it), so it drifts permanently away from the configured hour, and `ExistingPeriodicWorkPolicy.UPDATE` preserves the old schedule (the new `initialDelay` is ignored). Instead, `NotificationScheduler` enqueues one-time work (`ExistingWorkPolicy.REPLACE`) delayed to the next occurrence of the configured hh:mm, and each worker re-enqueues **its own** next run as the last statement of `doWork()` (in a `finally`, guarded by `!isStopped` so an externally-cancelled worker doesn't clobber the schedule that cancelled it; re-enqueuing the *other* worker's name would cancel it mid-run since both fire at the same time). If the pre-`try` phase (settings read) throws, the worker returns `Result.retry()` so the chain survives transient failures. Settings changes and imports re-anchor via `schedule()`; app start calls it with `replace = false` (`KEEP`), because replacing there would cancel an overdue run that Doze is still holding back, or the very worker that woke the process.

**Theme.** `MisDinerosTheme` accepts an `AppTheme` enum (SYSTEM/LIGHT/DARK) and an optional `dynamicColor` flag (Android 12+). The flag is driven by the `dynamicColorEnabled` setting (`AppSettings`, default `false`), toggleable from Settings → Apariencia (the switch is hidden below Android 12); `MainViewModel` exposes both as a `ThemeConfig` flow. Seed color `#0077B6` (Blue Snorkel). Light/dark palettes are in `Color.kt` as `md_theme_light_*` / `md_theme_dark_*` constants (warm paper `#F5F2EC` background in light, ink `#0E1419` in dark; the `surfaceContainer*` roles are set explicitly). Colours with no Material role (the dark "hero" surface, flat card + border, urgent/soon renewal pills, icon tiles, segmented control, proportion bars) live in `ExtendedColors` and are read with `MisDinerosTheme.colors`; with dynamic colour they are derived from the system scheme (`extendedColorsFrom`). Typography bundles Bricolage Grotesque (display/headline/titleLarge: amounts and titles) and Figtree (everything else) as static TTFs in `res/font/` (latin subset, SIL OFL, licences in `licenses/`), all with `tnum` so amounts align. Shared building blocks are in `designsystem/component/Surfaces.kt` (`AppCard`, `SectionLabel`, `SegmentedControl`, `StatusPill`, `IconTile`, `ProportionBar`, `dashedBorder`); prefer them over elevated `Card`s in new screens. Top-level tabs (Inicio, Suscripciones, Estadísticas, Ajustes) use `AppLargeTopBar`, a collapsing `LargeTopAppBar` whose container stays the background colour when scrolled. Renewals ≤ `URGENT_RENEWAL_DAYS` (3) are shown in coral.

**Navigation.** Single-activity, Compose NavHost. All routes are defined in `Destination` sealed class (`presentation/navigation/Destinations.kt`). `SubscriptionEdit` and `SubscriptionDetail` take an optional/required `id` string argument.

**targetSdk 36 (Android 16).** Required by Play for updates from 2026-08-31. The two hard behaviour changes were already satisfied: edge-to-edge is enforced (the app calls `enableEdgeToEdge()` and drives bar appearance through `WindowInsetsControllerCompat` in `MisDinerosTheme`, never `setStatusBarColor`), and orientation/resizeability restrictions are ignored on displays ≥ 600 dp — the portrait lock in `MainActivity` is already gated by `R.bool.lock_portrait_orientation`, which is `false` in `values-sw600dp/`. `PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY` (the opt-out available until API 37) is deliberately not declared. `android:enableOnBackInvokedCallback="true"` is declared explicitly: it is the default at target 36 but this equalises behaviour on API 33–35, and it is safe because nothing in the app intercepts back (no `BackHandler`, no `onBackPressed()`).

**Layout must not assume portrait on large screens.** Since the system now ignores orientation restrictions above 600 dp, two-column layouts need to check the aspect ratio, not just the width. `StatsScreen` picks its wide layout with `LocalWindowInfo.current.containerSize` requiring **both** ≥ 600 dp wide **and** width ≥ height; with the width check alone, the donut's `fillMaxHeight().aspectRatio(1f)` consumed the full width on a portrait tablet and the legend's `weight(1f)` collapsed to 0 px. Prefer `LocalWindowInfo.containerSize` over `LocalConfiguration.screenWidthDp`, whose inset behaviour depends on the targetSdk (lint: `ConfigurationScreenWidthHeight`). `HomeScreen` applies the same rule as `maxWidth >= 600.dp && maxWidth >= maxHeight`, reusing the constraints of the `BoxWithConstraints` it already has (they exclude the Scaffold's `innerPadding`, so no `LocalWindowInfo` lookup is needed); there the width-only check did not collapse anything, it just left the two columns cramped in the upper half of a portrait tablet. Any new two-column layout must check both dimensions.

**16 KB page size.** The app ships no `jniLibs` of its own, but the AAB does contain `libandroidx.graphics.path.so` and `libdatastore_shared_counter.so` from transitive AndroidX dependencies. Both are already 16 KB-aligned (`objdump -p` reports `align 2**14` on every LOAD segment), so Play's requirement is met. Re-check with `unzip -l <aab> | grep '\.so$'` after upgrading Compose or DataStore.

**Backup file format.** Exported files carry a 5-byte header: magic `MDB1` (4 bytes) + flags byte (`0x00` = plain, `0x01` = AES-256-GCM encrypted). Flags `0x02` (all new files) additionally feeds the 33-byte header (magic, flags, salt, IV) into GCM as AAD, so a downgraded flags byte or altered KDF parameters fail the tag; `0x01` files exported before that are still decrypted without AAD and must stay readable forever (`BackupCryptoTest` holds a fixture produced by an independent implementation). Files without this header are treated as legacy plain JSON (full backward compatibility). The export dialog requires `BackupCrypto.MIN_PASSWORD_LENGTH` (8) characters. Encryption key is derived with PBKDF2WithHmacSHA256 (200 000 iterations, 16-byte random salt, 12-byte random IV). `BackupCrypto` (`data/backup/BackupCrypto.kt`) is a pure `object` with no Android dependencies — unit-testable on JVM. The CPU-heavy PBKDF2 call runs on `Dispatchers.Default` inside the use cases. `BackupCrypto.encrypt/decrypt` zero the caller's `CharArray` after deriving the key, so a password can be passed to exactly one call; callers (and tests) that need it twice must pass `copyOf()`.

**Auto Backup.** `allowBackup="true"` + `fullBackupOnly="true"` with a custom `MisDinerosBackupAgent` (`backup/MisDinerosBackupAgent.kt`). `fullBackupOnly="true"` forces the system to use Auto Backup (full-data) even though a `BackupAgent` is declared — without it the system treated the app as key/value backup and stored nothing (it didn't even appear in Google Backup). The agent reads `SharedPreferences("auto_backup_prefs").getBoolean("enabled", true)` in `onFullBackup` and skips the backup if disabled. It does NOT duplicate the XML rules: it runs `PRAGMA wal_checkpoint(FULL)` on the Room DB so the `.db` file is consistent, then delegates to `super.onFullBackup(data)` to let the system apply `data_extraction_rules.xml` (Android 12+) and `backup_rules.xml` (Android <12). `onBackup`/`onRestore` (k/v) are no-ops. Restore is never blocked. The `autoBackupEnabled` flag is mirrored from DataStore to `SharedPreferences` on every `SettingsRepository.update()` call because `BackupAgent` runs outside Hilt's lifecycle and cannot call suspend functions.

**FileProvider for share exports.** Temporary export files are written to `cacheDir/exports/` and shared via `${applicationId}.fileprovider` (authority defined in `AndroidManifest.xml`, paths in `res/xml/file_provider_paths.xml`). The exports directory is not included in Auto Backup. The pending encryption password between the export dialog and the SAF callback is stored as `CharArray?` in `SettingsViewModel` and zeroed out immediately after use.

### Instrumented test runner

`HiltTestRunner` in `androidTest/` is the custom runner configured in `build.gradle.kts`. Hilt-injected components in instrumented tests must use `@HiltAndroidTest` + `HiltAndroidRule`.

## Phases status

All 11 phases complete. v1 feature set is done.
