# Fingerprint unlock — design

Approved by the owner on 2026-12-14. Roadmap item 0.2: "biometric quick-unlock on top of the master password".

## Why

Typing the master password every time CyberVault locks (after 60 s in the background) is slow on a phone. The owner wants to unlock with a fingerprint, without weakening the vault and without changing the vault file.

## Goals

- Unlock with a fingerprint instead of typing the master password.
- **Fingerprint only:** Android `BIOMETRIC_STRONG` (Class 3). No face unlock, no device PIN or pattern as a fallback.
- The master password keeps working exactly as now.

## Non-goals and anti-goals

- No change to the vault file, its format (CVL1) or the Rust code: the vault must still open in desktop CyberVault.
- No new library or permission beyond `USE_BIOMETRIC`.
- Never store the master password unencrypted, and never in a key that works without a fresh fingerprint.
- Not a replacement for the master password: it can't be recovered or reset with a fingerprint.

## Approaches

| Approach | Trade-off | Decision |
|---|---|---|
| **Encrypt the master password with an Android Keystore key that needs a strong fingerprint on every use** | No vault or Rust change; the hardware enforces the fingerprint check | **Chosen** |
| Wrap the vault's own derived key in Rust | Changes shared crypto; risks desktop compatibility | Rejected |
| A Keystore key that stays usable for N seconds after any unlock | Weaker: no fingerprint check per use | Rejected |

## Design (as approved)

- **Turning it on:** Settings → **Unlock with fingerprint**. The user types the master password, which is checked against the vault, then touches the sensor. The password is encrypted with an AES-GCM key in Android Keystore. The encrypted password and IV are saved in app-private storage (no backup, like the vault).
  - Key settings: `setUserAuthenticationRequired(true)`, `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` (a fingerprint for every use), `setInvalidatedByBiometricEnrollment(true)`, StrongBox when the phone has it.
- **Unlocking:** when the feature is on and usable, the Locked screen shows a **fingerprint** button. Fingerprint → decrypt the password (`BiometricPrompt` with a `CryptoObject`) → the same `unlock(password)` as now. The password field stays available. **Builder's call:** whether to open the prompt automatically when the Locked screen appears.
- **Master password still required:**
  - **after every phone restart:** remember `Settings.Global.BOOT_COUNT` when the password is typed; if it has changed, hide the fingerprint button until the password is typed again;
  - when the Keystore key has been voided (fingerprints added or removed): `KeyPermanentlyInvalidatedException` → delete the stored password, turn the feature off and say so;
  - after **Change master password** or **Import**: the stored password is stale, so delete it, turn the feature off and say so.
- **Turning it off:** the same Settings switch deletes the stored password and the Keystore key.
- **Phones without a strong fingerprint** (none enrolled or no sensor): the setting is shown disabled with the reason (`BiometricManager.canAuthenticate(BIOMETRIC_STRONG)`).
- Use the platform `android.hardware.biometrics.BiometricPrompt` (minSdk is 30), not AndroidX Biometric.

## Constraints

- minSdk 30, targetSdk 36. Kotlin + Compose; `MainActivity` is a `ComponentActivity`.
- Lint with warnings as errors; existing tests and `tools/emulator_smoke.py` must keep passing.
- Update `docs/THREAT_MODEL.md` and the README (feature table and roadmap).

## Left to the builder

- Where the encrypted password file lives (in `filesDir`, next to the vault directory) and its exact format.
- Wording on screen, within the meanings above.
- How to test: JVM tests for the state rules (boot count, stale after change/import, invalidated key); the Keystore and fingerprint path on the S25 (a real fingerprint sensor).
