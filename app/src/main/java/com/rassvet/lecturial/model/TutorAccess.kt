package com.rassvet.lecturial.model

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Tutors unlock their mode with a personal code. The app holds only each code's salted PBKDF2 hash,
 * masked so it doesn't read off the source, under a label ([Tutor.id]) that the phone remembers:
 * dropping a tutor's entry in a release closes the tutor mode on that tutor's phone.
 *
 * A new entry is made with `tools/tutor_code.py` (the code itself never goes into the repository).
 *
 * shortcut: an open APK can't keep anyone out who patches it; this keeps the codes themselves secret.
 * A server-side check would be the upgrade once tutors get real accounts.
 */
object TutorAccess {
    internal class Tutor(val id: String, val maskedHash: ByteArray, val maskedSalt: ByteArray)

    private const val ITERATIONS = 210_000

    /** Phones that unlocked with the old shared code (no label saved): its entry is gone, so their tutor mode closes. */
    const val SHARED = "shared"

    // Personal codes: one entry per tutor from tools/tutor_code.py; the codes are kept outside git (keystore/tutor-codes.txt).
    private val tutors = listOf(
        Tutor(
            "t1",
            byteArrayOf(44, -123, -91, 48, -124, -94, -92, 17, 18, -122, 72, -6, -67, -26, -97, -24, -1, 84, 16, -21, 100, -87, -41, 20, 104, -7, -51, -28, 25, 86, 27, 65),
            byteArrayOf(2, -82, -39, -49, -47, 22, -99, 44, -38, -70, 78, 103, 125, -73, -83, -11),
        ),
    )

    /** The tutor whose code this is, or null. Slow on purpose (a fraction of a second per tutor): call it off the main thread. */
    fun check(code: String): String? = check(code, tutors)

    /** Whether the tutor [id] (remembered on the phone) still has an entry. */
    fun isActive(id: String): Boolean = tutors.any { it.id == id }

    internal fun check(code: String, entries: List<Tutor>): String? {
        val mask = MessageDigest.getInstance("SHA-256").digest("Lecturial 2 / tutors".toByteArray())
        val clean = code.trim()
        return entries.firstOrNull { tutor ->
            val salt = ByteArray(tutor.maskedSalt.size) { (tutor.maskedSalt[it].toInt() xor mask[16 + it].toInt()).toByte() }
            val expected = ByteArray(tutor.maskedHash.size) { (tutor.maskedHash[it].toInt() xor mask[it].toInt()).toByte() }
            MessageDigest.isEqual(derive(clean, salt, ITERATIONS), expected)
        }?.id
    }

    internal fun derive(code: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(code.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
