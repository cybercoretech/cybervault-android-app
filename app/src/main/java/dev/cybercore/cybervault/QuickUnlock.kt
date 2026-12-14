package dev.cybercore.cybervault

import android.hardware.biometrics.BiometricManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * The master password, encrypted with the fingerprint key, plus the boot it
 * was last typed in. Format: "CVQ1" · bootCount · ivLen · iv · ctLen · ciphertext.
 */
class QuickUnlockRecord(val iv: ByteArray, val ciphertext: ByteArray, val bootCount: Int) {
    fun encode(): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC)
            out.writeInt(bootCount)
            out.writeInt(iv.size)
            out.write(iv)
            out.writeInt(ciphertext.size)
            out.write(ciphertext)
        }
    }.toByteArray()

    companion object {
        private val MAGIC = "CVQ1".toByteArray(Charsets.US_ASCII)
        private const val MAX_IV = 32
        private const val MAX_CIPHERTEXT = MAX_QUICK_UNLOCK_PASSWORD_BYTES + 16

        /** Null for anything that isn't exactly one well-formed record. */
        fun decode(bytes: ByteArray): QuickUnlockRecord? = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val magic = ByteArray(MAGIC.size).also { input.readFully(it) }
                if (!magic.contentEquals(MAGIC)) return null
                val boot = input.readInt()
                val ivLen = input.readInt()
                if (ivLen !in 1..MAX_IV) return null
                val iv = ByteArray(ivLen).also { input.readFully(it) }
                val ctLen = input.readInt()
                if (ctLen !in 1..MAX_CIPHERTEXT) return null
                val ct = ByteArray(ctLen).also { input.readFully(it) }
                if (input.read() != -1) return null
                QuickUnlockRecord(iv, ct, boot)
            }
        } catch (_: IOException) {
            null
        }
    }
}

/** One small file in app-private storage; written atomically, owner-only. */
class QuickUnlockStore(private val file: File) {
    fun load(): QuickUnlockRecord? = try {
        if (file.isFile) QuickUnlockRecord.decode(file.readBytes()) else null
    } catch (_: IOException) {
        null
    }

    fun save(record: QuickUnlockRecord) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.delete()
        tmp.createNewFile()
        tmp.setReadable(false, false); tmp.setReadable(true, true)
        tmp.setWritable(false, false); tmp.setWritable(true, true)
        tmp.writeBytes(record.encode())
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("couldn't save the fingerprint unlock data")
        }
    }

    fun clear() {
        file.delete()
        File(file.path + ".tmp").delete()
    }
}

enum class FingerprintStatus { Ready, NoneEnrolled, Unavailable }

fun fingerprintStatusOf(code: Int): FingerprintStatus = when (code) {
    BiometricManager.BIOMETRIC_SUCCESS -> FingerprintStatus.Ready
    BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> FingerprintStatus.NoneEnrolled
    else -> FingerprintStatus.Unavailable
}

enum class DisableReason { PasswordChanged, Imported, FingerprintsChanged, KeystoreError }

/** Longest master password fingerprint unlock can hold: the record limit minus the 16-byte GCM tag. */
const val MAX_QUICK_UNLOCK_PASSWORD_BYTES = 4096 - 16

fun fitsQuickUnlock(password: String): Boolean =
    password.toByteArray(Charsets.UTF_8).let { bytes -> (bytes.size <= MAX_QUICK_UNLOCK_PASSWORD_BYTES).also { bytes.fill(0) } }

/** Keystore and biometric faults (checked, or runtime ProviderException) mean "can't use fingerprint", never a crash. */
fun isKeystoreFailure(e: Throwable): Boolean =
    e is GeneralSecurityException || e is ProviderException || e is FingerprintKeyGone

/** When fingerprint unlock is offered, and when it turns itself off. */
class QuickUnlock(
    private val store: QuickUnlockStore,
    private val bootCount: () -> Int,
    private val deleteKey: () -> Unit = {},
) {
    fun record(): QuickUnlockRecord? = store.load()

    fun isEnabled(): Boolean = record() != null

    /** Needs a strong fingerprint, and the master password typed since the last restart. */
    fun isOffered(status: FingerprintStatus): Boolean {
        val r = record() ?: return false
        return status == FingerprintStatus.Ready && r.bootCount == bootCount()
    }

    fun enable(iv: ByteArray, ciphertext: ByteArray) = store.save(QuickUnlockRecord(iv, ciphertext, bootCount()))

    /** Never throws: an unlock must not fail because this small file couldn't be rewritten. */
    fun onPasswordTyped() {
        val r = record() ?: return
        val now = bootCount()
        if (r.bootCount == now) return
        try {
            store.save(QuickUnlockRecord(r.iv, r.ciphertext, now))
        } catch (_: IOException) {
            disable()
        }
    }

    /** The stored password goes first; deleting the key is best effort. */
    fun disable() {
        store.clear()
        try {
            deleteKey()
        } catch (e: Exception) {
            if (!isKeystoreFailure(e)) throw e
        }
    }

    fun disable(reason: DisableReason): String {
        disable()
        return when (reason) {
            DisableReason.PasswordChanged ->
                "Fingerprint unlock turned off because the master password changed. Turn it on again in Settings."
            DisableReason.Imported ->
                "Fingerprint unlock turned off because a vault was imported. Turn it on again in Settings."
            DisableReason.FingerprintsChanged ->
                "Fingerprint unlock turned off because the phone's fingerprints changed. Unlock with your master password, then turn it on again in Settings."
            DisableReason.KeystoreError ->
                "Fingerprint unlock turned off because the phone's secure key storage reported an error. Unlock with your master password, then turn it on again in Settings."
        }
    }
}
