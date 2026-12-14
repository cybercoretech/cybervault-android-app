# Fingerprint Unlock Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Unlock CyberVault with a fingerprint (strong biometrics only) instead of typing the master password, with no change to the vault file.

**Architecture:** The master password is encrypted with an AES-GCM Android Keystore key that needs a strong fingerprint on every use. The rules (when the button is offered, when the feature turns itself off) live in a pure Kotlin class tested on the JVM. Keystore and prompt calls sit in one thin Android file, and the model and screens call both.

**Tech Stack:** Kotlin, Jetpack Compose, Android Keystore, platform `android.hardware.biometrics.BiometricPrompt` (minSdk 30), JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-14-fingerprint-unlock-design.md`

## Global Constraints

- Fingerprint only: `BIOMETRIC_STRONG`. No face unlock, no device PIN or pattern fallback.
- No change to the vault file, its format (CVL1) or anything under `rust/`.
- No new library. Only new permission: `android.permission.USE_BIOMETRIC`. Never `INTERNET`.
- Never store the master password unencrypted. Never log it. Zero every `ByteArray`/`CharArray` that held it once used.
- Key: AES-256-GCM, `setUserAuthenticationRequired(true)`, `setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)`, `setInvalidatedByBiometricEnrollment(true)`, StrongBox when available.
- Master password required after every phone restart (`Settings.Global.BOOT_COUNT` changed), after fingerprint enrolment changes, and after Change master password or Import.
- Lint runs with `warningsAsErrors = true`; `./gradlew testDebugUnitTest lint assembleDebug` must pass.
- Device tests on the S25 (`adb -s RFGL93GWEPV`) use the **debug** build only (its own app id), never the release app, which holds the owner's real vault. Script everything over adb; the owner's touch is only the fingerprint itself.

## Review Focus

1. A damaged or truncated `quick-unlock.bin` (half-written, an old format): the feature is treated as off, never a crash. Test in Task 1.
2. A phone restart: no fingerprint button until the master password is typed once; typing it brings the button back. Test in Task 1.
3. The user cancels the prompt or taps **Use password**: no error message, and the password field still works. Device check in Task 4.
4. A wrong master password in the Turn on dialog: nothing stored, no key created, error shown. Ordering pinned in Task 3; device check in Task 4.
5. Fingerprints added or removed: `KeyPermanentlyInvalidatedException` → stored password deleted, feature off, the exact message shown. The rule is tested in Task 1; the exception mapping is in Task 2.

---

## File Structure

| File | Responsibility |
|---|---|
| Create `app/src/main/java/dev/cybercore/cybervault/QuickUnlock.kt` | Pure rules: record codec, file store, offered/disable rules, messages, status mapping. No Android imports except `BiometricManager` constants. |
| Create `app/src/main/java/dev/cybercore/cybervault/FingerprintKey.kt` | Keystore key, ciphers, the platform prompt, sensor status. |
| Modify `app/src/main/java/dev/cybercore/cybervault/VaultModel.kt` | State fields and model methods; hooks in `unlock`, `lock`, `changePassword`, `confirmImport`. |
| Modify `app/src/main/java/dev/cybercore/cybervault/VaultApp.kt` | Fingerprint button on `UnlockScreen`; Settings row and Turn-on dialog. |
| Modify `app/src/main/AndroidManifest.xml` | `USE_BIOMETRIC`. |
| Create `app/src/test/java/dev/cybercore/cybervault/QuickUnlockTest.kt` | JVM tests for `QuickUnlock.kt`. |
| Modify `README.md`, `docs/THREAT_MODEL.md` | Feature row, security row, roadmap, threat model. |

---

### Task 1: Quick-unlock rules

**Files:**
- Create: `app/src/main/java/dev/cybercore/cybervault/QuickUnlock.kt`
- Test: `app/src/test/java/dev/cybercore/cybervault/QuickUnlockTest.kt`

**Interfaces:**
- Produces:
  - `class QuickUnlockRecord(val iv: ByteArray, val ciphertext: ByteArray, val bootCount: Int)` with `fun encode(): ByteArray` and `companion fun decode(bytes: ByteArray): QuickUnlockRecord?` (null for anything malformed).
  - `class QuickUnlockStore(private val file: File)`: `fun load(): QuickUnlockRecord?`, `fun save(record: QuickUnlockRecord)` (temp file + atomic rename, file mode 0600), `fun clear()`.
  - `enum class FingerprintStatus { Ready, NoneEnrolled, Unavailable }` and `fun fingerprintStatusOf(code: Int): FingerprintStatus` (`BiometricManager.BIOMETRIC_SUCCESS` → Ready, `BIOMETRIC_ERROR_NONE_ENROLLED` → NoneEnrolled, anything else → Unavailable).
  - `enum class DisableReason { PasswordChanged, Imported, FingerprintsChanged }`.
  - `class QuickUnlock(private val store: QuickUnlockStore, private val bootCount: () -> Int)`:
    - `fun isEnabled(): Boolean`: a valid record exists.
    - `fun isOffered(status: FingerprintStatus): Boolean`: enabled, status is Ready, and the record's bootCount equals `bootCount()`.
    - `fun enable(iv: ByteArray, ciphertext: ByteArray)`: saves with the current boot count.
    - `fun onPasswordTyped()`: when enabled, re-saves the record with the current boot count.
    - `fun record(): QuickUnlockRecord?`
    - `fun disable()`: clears the store.
    - `fun disable(reason: DisableReason): String`: clears the store and returns the message below.
- Record format, pinned: `"CVQ1"` (4 ASCII bytes) · bootCount (Int, big-endian) · ivLen (Int) · iv · ctLen (Int) · ciphertext, via `DataOutputStream`. Decode rejects a wrong magic, a negative or oversized length (iv > 32, ciphertext > 4096), and missing or trailing bytes.
- Messages (exact copy):
  - PasswordChanged: `Fingerprint unlock turned off because the master password changed. Turn it on again in Settings.`
  - Imported: `Fingerprint unlock turned off because a vault was imported. Turn it on again in Settings.`
  - FingerprintsChanged: `Fingerprint unlock turned off because the phone's fingerprints changed. Unlock with your master password, then turn it on again in Settings.`

- [ ] **Step 1: Write the failing tests** in `QuickUnlockTest.kt` (use JUnit's `TemporaryFolder` for files; `var boot = 7` with `QuickUnlock(store) { boot }`):
  - `recordRoundTrips`: `decode(QuickUnlockRecord(byteArrayOf(1,2,3), byteArrayOf(9,8), 7).encode())` has equal iv, ciphertext and bootCount 7.
  - `damagedRecordsDecodeToNull`: null for `ByteArray(0)`, the valid encoding minus its last byte, the valid encoding plus one byte, a `"CVQ0"` magic, and an ivLen of `-1`.
  - `damagedFileMeansOff`: write `byteArrayOf(0x43, 0x56)` to the store's file → `isEnabled()` false, `isOffered(Ready)` false.
  - `offeredOnlyWhenReadyAndSameBoot`: after `enable(...)`, `isOffered(Ready)` true; `isOffered(NoneEnrolled)` false; `isOffered(Unavailable)` false.
  - `restartHidesUntilPasswordTyped`: enable at boot 7; `boot = 8` → `isOffered(Ready)` false and `isEnabled()` true; `onPasswordTyped()` → `isOffered(Ready)` true.
  - `passwordTypedDoesNothingWhenOff`: `onPasswordTyped()` with no record → the file does not exist.
  - `disableWithReasonClearsAndExplains`: for each `DisableReason`, enable then `disable(reason)` → returns the exact message above, the file is gone and `isEnabled()` false.
  - `statusMapping`: `fingerprintStatusOf(BiometricManager.BIOMETRIC_SUCCESS) == Ready`, `(BIOMETRIC_ERROR_NONE_ENROLLED) == NoneEnrolled`, `(BIOMETRIC_ERROR_NO_HARDWARE) == Unavailable`, `(BIOMETRIC_ERROR_HW_UNAVAILABLE) == Unavailable`.

- [ ] **Step 2: Run them to see them fail**

Run: `./gradlew testDebugUnitTest --tests '*QuickUnlockTest*'`
Expected: compilation FAILS (QuickUnlock types don't exist).

- [ ] **Step 3: Implement `QuickUnlock.kt`** per the Interfaces block. `save` writes `<file>.tmp`, sets owner-only read/write, then `renameTo`. `load` returns `decode(file.readBytes())`, or null if the file is missing or unreadable.

- [ ] **Step 4: Run the tests to see them pass**

Run: `./gradlew testDebugUnitTest --tests '*QuickUnlockTest*'`
Expected: PASS, 8 tests.

- [ ] **Step 5: Commit**: `feat: quick-unlock rules for fingerprint unlock`

### Task 2: Keystore key and fingerprint prompt

**Files:**
- Create: `app/src/main/java/dev/cybercore/cybervault/FingerprintKey.kt`
- Modify: `app/src/main/AndroidManifest.xml` (add `<uses-permission android:name="android.permission.USE_BIOMETRIC" />`)

**Interfaces:**
- Consumes: `FingerprintStatus`, `fingerprintStatusOf` (Task 1).
- Produces (`object FingerprintKey`, alias `"cybervault-fingerprint"`, `"AndroidKeyStore"`, transformation `"AES/GCM/NoPadding"`):
  - `fun status(context: Context): FingerprintStatus`: `context.getSystemService(BiometricManager::class.java).canAuthenticate(Authenticators.BIOMETRIC_STRONG)` through `fingerprintStatusOf`.
  - `fun encryptCipher(): Cipher`: deletes any old key, creates a new one (the Global Constraints settings; try StrongBox, and on `StrongBoxUnavailableException` create it again without), returns a cipher in ENCRYPT_MODE.
  - `fun decryptCipher(iv: ByteArray): Cipher`: DECRYPT_MODE with `GCMParameterSpec(128, iv)`. Throws `FingerprintKeyGone` (a new exception class in this file) when init throws `KeyPermanentlyInvalidatedException` or the key is missing.
  - `fun deleteKey()`.
  - `fun bootCount(context: Context): Int`: `Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)`.
  - `fun prompt(activity: Activity, cipher: Cipher, title: String, onSuccess: (Cipher) -> Unit, onFailure: (String?) -> Unit)`: platform `BiometricPrompt.Builder(activity).setTitle(title).setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG).setNegativeButton("Use password", mainExecutor) { _, _ -> onFailure(null) }`, then `authenticate(CryptoObject(cipher), CancellationSignal(), mainExecutor, callback)`. On success: `onSuccess(result.cryptoObject.cipher)`. On error: `onFailure(null)` for `BIOMETRIC_ERROR_USER_CANCELED`, `BIOMETRIC_ERROR_CANCELED` and `BIOMETRIC_ERROR_NEGATIVE_BUTTON`, otherwise `onFailure(errString.toString())`. A failed (not recognised) attempt does nothing; the system prompt already says so.

- [ ] **Step 1: Check the APIs.** Use Context7 (or the Android reference) to confirm `KeyGenParameterSpec.Builder.setUserAuthenticationParameters`, `BiometricPrompt.Builder.setAllowedAuthenticators` with a `CryptoObject`, and the error constants, for API 30–36. Note any difference in the ledger as a ruling.
- [ ] **Step 2: Implement `FingerprintKey.kt`** and add the manifest permission.
- [ ] **Step 3: Build and lint**

Run: `./gradlew testDebugUnitTest lint assembleDebug`
Expected: BUILD SUCCESSFUL, lint clean. This file has no JVM test: it is all Keystore and system UI, checked on the device in Task 4.

- [ ] **Step 4: Commit**: `feat: Keystore key and strong-fingerprint prompt`

### Task 3: Model wiring

**Files:**
- Modify: `app/src/main/java/dev/cybercore/cybervault/VaultModel.kt`

**Interfaces:**
- Consumes: Tasks 1 and 2.
- Produces:
  - `VaultState` gains `fingerprintEnabled: Boolean = false`, `fingerprintOffered: Boolean = false`, `fingerprintStatus: FingerprintStatus = FingerprintStatus.Unavailable`.
  - A `private val quick = QuickUnlock(QuickUnlockStore(File(app.filesDir, "quick-unlock.bin"))) { FingerprintKey.bootCount(app) }` and `private fun fingerprintFields(s: VaultState): VaultState` that fills the three fields. Apply it to the initial state, in `lock()` (which keeps building a fresh `VaultState`) and after every enable or disable.
  - `fun startFingerprintSetup(password: String, onCipher: (Cipher) -> Unit)`: inside `run { }`, first checks the password with `inspectVaultFile(vaultFile.absolutePath, password)` on `Dispatchers.Default` (a wrong password raises `VaultException` → the normal error; nothing is stored and no key is created). Only then calls `FingerprintKey.encryptCipher()` and `onCipher(cipher)` on the main thread.
  - `fun finishFingerprintSetup(password: String, cipher: Cipher)`: encrypts the UTF-8 bytes, zeroes them, `quick.enable(cipher.iv, ciphertext)`, notice `Fingerprint unlock is on.`
  - `fun fingerprintUnlockCipher(): Cipher?`: `quick.record()?.let { FingerprintKey.decryptCipher(it.iv) }`. On `FingerprintKeyGone`: `FingerprintKey.deleteKey()`, error = `quick.disable(DisableReason.FingerprintsChanged)`, refreshed fields, returns null.
  - `fun unlockWithFingerprint(cipher: Cipher)`: decrypts the record's ciphertext to a `String`, zeroes the bytes, then the same path as `unlock` **without** `onPasswordTyped`. A decrypt failure (`GeneralSecurityException`) → same handling as `FingerprintKeyGone`.
  - `fun turnOffFingerprint()`: `quick.disable()`, `FingerprintKey.deleteKey()`, notice `Fingerprint unlock is off.`
  - Hooks:
    - `unlock(password)`, after success → `quick.onPasswordTyped()`.
    - `changePassword`, after success → if enabled: `deleteKey()` and notice = `quick.disable(DisableReason.PasswordChanged)`.
    - `confirmImport`, after success → if enabled: `deleteKey()` and notice = `quick.disable(DisableReason.Imported)`.
    - `create`, when a vault is created → `quick.disable()` + `deleteKey()`, so leftovers from an earlier install don't count.

- [ ] **Step 1: Implement the Interfaces block.** The rules it calls are already covered by Task 1's tests; the ordering in `startFingerprintSetup` (check the password before creating the key) is the one thing to read carefully in review.
- [ ] **Step 2: Build, test, lint**

Run: `./gradlew testDebugUnitTest lint assembleDebug`
Expected: BUILD SUCCESSFUL; all unit tests pass (3 existing + 8 new).

- [ ] **Step 3: Commit**: `feat: wire fingerprint unlock into the vault model`

### Task 4: Screens and device check

**Files:**
- Modify: `app/src/main/java/dev/cybercore/cybervault/VaultApp.kt`

**Interfaces:**
- Consumes: Task 3's state fields and model methods; `FingerprintKey.prompt`.
- Produces (UI only):
  - `UnlockScreen`: when `state.fingerprintOffered`, an `OutlinedButton` under UNLOCK with `Icons.Filled.Fingerprint` and the text `UNLOCK WITH FINGERPRINT`. Tap → `model.fingerprintUnlockCipher()?.let { FingerprintKey.prompt(activity, it, "Unlock CyberVault", model::unlockWithFingerprint) { msg -> msg?.let(model::showError) } }`. **My call (the spec left it to the builder):** also open the prompt automatically, once each time the Locked screen appears with the button offered (`LaunchedEffect(Unit)`).
  - `fun showError(message: String)` on the model (sets `error`); add it in this task.
  - Settings: a new `SettingRow` after "Change master password", `Icons.Filled.Fingerprint`, title `Unlock with fingerprint`, detail:
    - enabled: `On. Tap to turn off. The master password is still needed after a restart.` Tap → `model.turnOffFingerprint()`.
    - off + Ready: `Use your fingerprint instead of typing the master password.` Tap → `FingerprintSetupDialog`.
    - NoneEnrolled: `Add a fingerprint in the phone's settings first.` Tap does nothing.
    - Unavailable: `This phone has no strong fingerprint sensor.` Tap does nothing.
  - `FingerprintSetupDialog`, modelled on `ImportPasswordDialog`: title `Turn on fingerprint unlock`, text `Type your master password once. Then touch the sensor.`, a `SecretField` labelled `Master password`, confirm `CONTINUE` → `model.startFingerprintSetup(pw) { c -> FingerprintKey.prompt(activity, c, "Turn on fingerprint unlock", { model.finishFingerprintSetup(pw, it); close() }) { msg -> msg?.let(model::showError) } }`, dismiss `CANCEL`. Get the Activity with `LocalContext.current as Activity`.

- [ ] **Step 1: Implement the screens.**
- [ ] **Step 2: Build, test, lint**

Run: `./gradlew testDebugUnitTest lint assembleDebug`
Expected: BUILD SUCCESSFUL, lint clean.

- [ ] **Step 3: Device check on the S25, debug build only.** `adb -s RFGL93GWEPV install -r app/build/outputs/apk/debug/*.apk`, then drive it with uiautomator dumps and `input`. A throwaway test vault on the debug app; never the release app. The owner touches the sensor when asked and nothing else. Check, reading the screen after each:
  1. Settings row shows the Ready text; Turn on with a **wrong** password → error, row still off, no `quick-unlock.bin` (`run-as dev.cybercore.cybervault.debug ls files`; use the debug app id from `app/build.gradle.kts`).
  2. Turn on with the right password + fingerprint → `Fingerprint unlock is on.`, file present.
  3. Lock now → prompt opens by itself → fingerprint → unlocked, entries listed.
  4. Lock → tap **Use password** in the prompt → no error; typing the password unlocks.
  5. Change master password → the PasswordChanged message; Locked screen has no fingerprint button.
  6. Turn on again, then Turn off → `Fingerprint unlock is off.`, file gone.
- [ ] **Step 4: Commit**: `feat: fingerprint button and settings for fingerprint unlock`

### Task 5: Docs

**Files:**
- Modify: `README.md` (lines 45–62 tables, 96 roadmap), `docs/THREAT_MODEL.md`

- [ ] **Step 1:** README:
  - Add a "What it does" row: `| 👆 **Fingerprint unlock** | Optional. Strong fingerprints only (no face unlock). The master password is still needed after a restart, after fingerprints change, and after a password change or import. |`.
  - Add a "Security model" row explaining the Keystore key: needs a fingerprint on every use, voided when fingerprints change, StrongBox when present; the encrypted password lives in app-private storage, never in a backup.
  - Roadmap 0.2 becomes: `Android Autofill service.`
- [ ] **Step 2:** THREAT_MODEL.md:
  - Protects against: someone holding the unlocked phone can't use fingerprint unlock after a restart or with a newly added fingerprint.
  - Does not protect against: an attacker who can enrol a fingerprint *and* knows the phone's screen lock can't do it silently (enrolment voids the key); a compromised OS or root can watch the password at unlock time, as with typing it.
- [ ] **Step 3:** `./gradlew lint` (no code change; confirms nothing else moved). Commit: `docs: fingerprint unlock in the README and threat model`

---

## Self-review notes

- Spec coverage: turning it on (Tasks 3, 4); unlocking (3, 4); restart (1); fingerprints changed (1, 2, 3); password change and import (3); turning it off (3, 4); phones without a sensor (1, 4); platform prompt (2); docs (5).
- The emulator smoke test (`tools/emulator_smoke.py`) needs `emulator-5554` running. Ask the owner before starting an emulator; if not run, say so in the final report.
