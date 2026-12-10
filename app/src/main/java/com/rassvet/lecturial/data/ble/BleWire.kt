package com.rassvet.lecturial.data.ble

import com.rassvet.lecturial.data.supabase.SignedWeek
import com.rassvet.lecturial.data.supabase.openSignedWeek
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * What phones of one group say to each other over Bluetooth LE (no Android here, so it is unit-tested):
 * the advertisement, the parts a signed week travels in, and the checks the receiving phone makes.
 */
internal object BleWire {
    val SERVICE: UUID = UUID.fromString("6c32b1e0-5d1c-4a8e-9a57-1ec7c0a1b2e1")
    val WEEK: UUID = UUID.fromString("6c32b1e1-5d1c-4a8e-9a57-1ec7c0a1b2e1")

    /** Bluetooth SIG's company id for tests and private use: no real company's data. */
    const val COMPANY = 0xFFFF
    val MAGIC = byteArrayOf(0x4C, 0x32) // "L2"
    const val TAG_SIZE = 8

    /** A part's data, under the 512 bytes an attribute holds; Android reads it in MTU-sized pieces on its own. */
    const val PART = 500
    const val MAX_BYTES = 64 * 1024
    const val MAX_PARTS = (MAX_BYTES + PART - 1) / PART
    /** Unpacked size limit, so a small gzip can't unfold into memory. */
    const val MAX_PLAIN = 1 shl 20

    /**
     * Changes daily and tells the group only to someone who already knows its name: HMAC(group; day, week),
     * cut to 8 bytes. Two phones show the same tag only for the same group and week.
     */
    fun tag(group: String, day: LocalDate, weekStart: LocalDate): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(group.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            doFinal("lecturial-ble-v1|$day|$weekStart".toByteArray(Charsets.UTF_8))
        }.copyOf(TAG_SIZE)

    /** The manufacturer data of the advertisement: magic, tag and when the site was loaded (seconds). */
    fun advert(tag: ByteArray, fetchedAt: Instant): ByteArray =
        MAGIC + tag + ByteBuffer.allocate(4).putInt(fetchedAt.epochSecond.toInt()).array()

    /** When a phone showing [tag] loaded its week, or null when the advertisement isn't one of ours for it. */
    fun fetchedAt(advert: ByteArray?, tag: ByteArray): Instant? {
        if (advert == null || advert.size != MAGIC.size + TAG_SIZE + 4) return null
        if (!advert.copyOf(MAGIC.size + TAG_SIZE).contentEquals(MAGIC + tag)) return null
        return Instant.ofEpochSecond(ByteBuffer.wrap(advert, MAGIC.size + TAG_SIZE, 4).int.toLong() and 0xFFFFFFFFL)
    }

    /** Only a week loaded later than ours is worth a connection; [mineMillis] null: we have none. */
    fun isNewer(theirs: Instant, mineMillis: Long?): Boolean = mineMillis == null || theirs.epochSecond > mineMillis / 1000

    /** The signed week as it travels: its payload and signature only, gzipped. */
    fun pack(week: SignedWeek): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use {
            it.write(buildJsonObject { put("payload", week.payload); put("signature", week.signature) }.toString().toByteArray(Charsets.UTF_8))
        }
    }.toByteArray()

    /** Parts of [PART] bytes, each led by the count of parts (2 bytes); null when it's over [MAX_BYTES]. */
    fun split(packed: ByteArray): List<ByteArray>? {
        if (packed.isEmpty() || packed.size > MAX_BYTES) return null
        val parts = (packed.indices step PART).map { packed.copyOfRange(it, minOf(it + PART, packed.size)) }
        return parts.map { ByteBuffer.allocate(2).putShort(parts.size.toShort()).array() + it }
    }

    /** The count of parts a part claims, or null when it's out of bounds. */
    fun count(part: ByteArray): Int? =
        if (part.size < 2) null else (ByteBuffer.wrap(part).short.toInt() and 0xFFFF).takeIf { it in 1..MAX_PARTS }

    /** The parts put back together, or null unless they are all there and agree on their count. */
    fun join(parts: List<ByteArray>): ByteArray? {
        if (parts.isEmpty() || parts.any { count(it) != parts.size }) return null
        return parts.fold(ByteArray(0)) { all, part -> all + part.copyOfRange(2, part.size) }.takeIf { it.size <= MAX_BYTES }
    }

    /** A part's index as the client writes it before reading the part. */
    fun index(i: Int): ByteArray = ByteBuffer.allocate(2).putShort(i.toShort()).array()

    fun index(value: ByteArray?): Int? = if (value?.size != 2) null else ByteBuffer.wrap(value).short.toInt() and 0xFFFF

    /**
     * The week a peer sent, only if the key built into the app signed it and it is [group]'s [weekStart]:
     * anything else (a forged, changed or another group's week) is dropped.
     */
    fun unpack(packed: ByteArray, group: String, weekStart: LocalDate, publicKey: String): SignedWeek? = runCatching {
        val plain = ByteArrayOutputStream()
        GZIPInputStream(packed.inputStream()).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                plain.write(buffer, 0, n)
                if (plain.size() > MAX_PLAIN) return null
            }
        }
        val o = Json.parseToJsonElement(plain.toString(Charsets.UTF_8.name())).jsonObject
        openSignedWeek(o.getValue("payload").jsonPrimitive.content, o.getValue("signature").jsonPrimitive.content, publicKey)
            ?.takeIf { it.group == group && it.weekStart == weekStart }
    }.getOrNull()
}
