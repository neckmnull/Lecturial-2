package com.gmcnav.navi

import android.content.Context
import com.gmcnav.navi.core.AssetSource
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * The building data (map/, radio/) is not in the APK: the host app downloads it, decrypted only in memory, once the user
 * may have it (Lecturial: signed in to the student's account) and hands the zip over with [install]. Files not in the
 * pack (sites.json, voice prompts) still come from the APK's assets.
 */
object SitePack {
    @Volatile private var zip: ByteArray? = null

    val ready: Boolean get() = zip != null

    fun install(bytes: ByteArray) { zip = bytes }

    /** Forgets the data. Models already built leave with the navigator's screen (closed for good: [Core.release]). */
    fun clear() { zip = null }

    /** A file of the pack (one front-to-back pass over the zip, the big grids are last), else the APK's asset. */
    fun open(ctx: Context, path: String): InputStream {
        zip?.let { z ->
            ZipInputStream(ByteArrayInputStream(z)).use { s ->
                while (true) {
                    val e = s.nextEntry ?: break
                    if (e.name == path) return ByteArrayInputStream(s.readBytes())
                }
            }
        }
        return ctx.assets.open(path)
    }

    fun assets(ctx: Context) = AssetSource { open(ctx, it) }
}
