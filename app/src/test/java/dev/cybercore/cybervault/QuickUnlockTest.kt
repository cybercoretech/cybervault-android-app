package dev.cybercore.cybervault

import android.hardware.biometrics.BiometricManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStoreException
import java.security.ProviderException

class QuickUnlockTest {
    @get:Rule val tmp = TemporaryFolder()

    private var boot = 7
    private lateinit var file: File
    private fun quick(): QuickUnlock {
        file = File(tmp.root, "quick-unlock.bin")
        return QuickUnlock(QuickUnlockStore(file), bootCount = { boot })
    }

    private val iv = byteArrayOf(1, 2, 3)
    private val ct = byteArrayOf(9, 8)

    @Test
    fun recordRoundTrips() {
        val back = QuickUnlockRecord.decode(QuickUnlockRecord(iv, ct, 7).encode())
        assertNotNull(back)
        assertArrayEquals(iv, back!!.iv)
        assertArrayEquals(ct, back.ciphertext)
        assertEquals(7, back.bootCount)
    }

    @Test
    fun damagedRecordsDecodeToNull() {
        val good = QuickUnlockRecord(iv, ct, 7).encode()
        assertNull(QuickUnlockRecord.decode(ByteArray(0)))
        assertNull(QuickUnlockRecord.decode(good.copyOf(good.size - 1)))
        assertNull(QuickUnlockRecord.decode(good + byteArrayOf(0)))
        assertNull(QuickUnlockRecord.decode(byteArrayOf(0x43, 0x56, 0x51, 0x30) + good.copyOfRange(4, good.size)))
        val negative = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.write("CVQ1".toByteArray(Charsets.US_ASCII))
                out.writeInt(7)
                out.writeInt(-1)
            }
        }.toByteArray()
        assertNull(QuickUnlockRecord.decode(negative))
    }

    @Test
    fun damagedFileMeansOff() {
        val q = quick()
        file.writeBytes(byteArrayOf(0x43, 0x56))
        assertFalse(q.isEnabled())
        assertFalse(q.isOffered(FingerprintStatus.Ready))
    }

    @Test
    fun offeredOnlyWhenReadyAndSameBoot() {
        val q = quick()
        q.enable(iv, ct)
        assertTrue(q.isOffered(FingerprintStatus.Ready))
        assertFalse(q.isOffered(FingerprintStatus.NoneEnrolled))
        assertFalse(q.isOffered(FingerprintStatus.Unavailable))
    }

    @Test
    fun restartHidesUntilPasswordTyped() {
        val q = quick()
        q.enable(iv, ct)
        boot = 8
        assertFalse(q.isOffered(FingerprintStatus.Ready))
        assertTrue(q.isEnabled())
        q.onPasswordTyped()
        assertTrue(q.isOffered(FingerprintStatus.Ready))
    }

    @Test
    fun passwordTypedDoesNothingWhenOff() {
        val q = quick()
        q.onPasswordTyped()
        assertFalse(file.exists())
    }

    @Test
    fun disableWithReasonClearsAndExplains() {
        val expected = mapOf(
            DisableReason.PasswordChanged to
                "Fingerprint unlock turned off because the master password changed. Turn it on again in Settings.",
            DisableReason.Imported to
                "Fingerprint unlock turned off because a vault was imported. Turn it on again in Settings.",
            DisableReason.FingerprintsChanged to
                "Fingerprint unlock turned off because the phone's fingerprints changed. Unlock with your master password, then turn it on again in Settings.",
        )
        val q = quick()
        for ((reason, message) in expected) {
            q.enable(iv, ct)
            assertEquals(message, q.disable(reason))
            assertFalse(file.exists())
            assertFalse(q.isEnabled())
        }
    }

    @Test
    fun statusMapping() {
        assertEquals(FingerprintStatus.Ready, fingerprintStatusOf(BiometricManager.BIOMETRIC_SUCCESS))
        assertEquals(FingerprintStatus.NoneEnrolled, fingerprintStatusOf(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED))
        assertEquals(FingerprintStatus.Unavailable, fingerprintStatusOf(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE))
        assertEquals(FingerprintStatus.Unavailable, fingerprintStatusOf(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE))
    }

    @Test
    fun disableClearsFileEvenWhenKeyDeleteFails() {
        file = File(tmp.root, "quick-unlock.bin")
        val q = QuickUnlock(QuickUnlockStore(file), { boot }) { throw KeyStoreException("keystore down") }
        q.enable(iv, ct)
        assertEquals(
            "Fingerprint unlock turned off because the master password changed. Turn it on again in Settings.",
            q.disable(DisableReason.PasswordChanged),
        )
        assertFalse(file.exists())
        q.enable(iv, ct)
        q.disable()
        assertFalse(file.exists())
    }

    @Test
    fun passwordTypedNeverThrowsAndTurnsOffWhenItCannotSave() {
        val q = quick()
        q.enable(iv, ct)
        boot = 8
        File(tmp.root, "quick-unlock.bin.tmp/blocker").apply { parentFile!!.mkdirs(); writeText("x") }
        q.onPasswordTyped()
        assertFalse(q.isEnabled())
    }

    @Test
    fun keystoreRuntimeFailuresCountAsFingerprintFailures() {
        assertTrue(isKeystoreFailure(ProviderException("strongbox fault")))
        assertTrue(isKeystoreFailure(KeyStoreException("no keystore")))
        assertTrue(isKeystoreFailure(FingerprintKeyGone()))
        assertFalse(isKeystoreFailure(IllegalArgumentException("bug")))
    }

    @Test
    fun keystoreErrorHasItsOwnMessage() {
        val q = quick()
        q.enable(iv, ct)
        assertEquals(
            "Fingerprint unlock turned off because the phone's secure key storage reported an error. Unlock with your master password, then turn it on again in Settings.",
            q.disable(DisableReason.KeystoreError),
        )
        assertFalse(file.exists())
    }

    @Test
    fun passwordLengthLimitMatchesTheRecordLimit() {
        assertTrue(fitsQuickUnlock("a".repeat(MAX_QUICK_UNLOCK_PASSWORD_BYTES)))
        assertFalse(fitsQuickUnlock("a".repeat(MAX_QUICK_UNLOCK_PASSWORD_BYTES + 1)))
        // Counted in UTF-8 bytes, not characters: "é" is 2 bytes.
        assertFalse(fitsQuickUnlock("é".repeat(MAX_QUICK_UNLOCK_PASSWORD_BYTES / 2 + 1)))
        // The longest allowed password still makes a record that decodes (GCM adds a 16-byte tag).
        val longest = ByteArray(MAX_QUICK_UNLOCK_PASSWORD_BYTES + 16)
        assertNotNull(QuickUnlockRecord.decode(QuickUnlockRecord(ByteArray(12), longest, 1).encode()))
    }
}
