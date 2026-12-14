package dev.cybercore.cybervault

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The fingerprint key is gone or voided: fingerprints changed, or it was never made. */
class FingerprintKeyGone : Exception("fingerprint key unavailable")

/**
 * An AES-256-GCM key in Android Keystore that only works right after a strong
 * fingerprint, every single use, and dies when the phone's fingerprints change.
 */
object FingerprintKey {
    private const val ALIAS = "cybervault-fingerprint"
    private const val STORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun status(context: Context): FingerprintStatus =
        fingerprintStatusOf(context.getSystemService(BiometricManager::class.java).canAuthenticate(Authenticators.BIOMETRIC_STRONG))

    fun bootCount(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun keyStore(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }

    fun deleteKey() {
        val ks = keyStore()
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
    }

    private fun createKey(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            .setInvalidatedByBiometricEnrollment(true)
            .setIsStrongBoxBacked(strongBox)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(spec)
            generateKey()
        }
    }

    /** A fresh key (any old one is deleted) and a cipher ready to encrypt once a fingerprint unlocks it. */
    fun encryptCipher(): Cipher {
        deleteKey()
        val key = try {
            createKey(strongBox = true)
        } catch (_: ProviderException) {
            // StrongBoxUnavailableException, or any other StrongBox fault: use the TEE instead.
            createKey(strongBox = false)
        }
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    /** A cipher ready to decrypt once a fingerprint unlocks it. */
    fun decryptCipher(iv: ByteArray): Cipher {
        val key = try {
            keyStore().getKey(ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            null
        } catch (_: ProviderException) {
            null
        } ?: throw FingerprintKeyGone()
        return try {
            Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        } catch (_: KeyPermanentlyInvalidatedException) {
            throw FingerprintKeyGone()
        }
    }

    /**
     * The system fingerprint prompt, strong biometrics only. [onFailure] gets null
     * when the person backed out (cancel, "Use password"), or the system's message.
     */
    fun prompt(activity: Activity, cipher: Cipher, title: String, onSuccess: (Cipher) -> Unit, onFailure: (String?) -> Unit) {
        val executor = activity.mainExecutor
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("Use password", executor) { _, _ -> onFailure(null) }
            .build()
        prompt.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            CancellationSignal(),
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val unlocked = result.cryptoObject?.cipher
                    if (unlocked != null) onSuccess(unlocked) else onFailure("The fingerprint check didn't unlock the key.")
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    when (errorCode) {
                        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                        BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                        -> onFailure(null)
                        else -> onFailure(errString.toString())
                    }
                }
            },
        )
    }
}
