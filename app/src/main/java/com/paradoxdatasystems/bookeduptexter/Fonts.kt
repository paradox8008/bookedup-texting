package com.paradoxdatasystems.bookeduptexter

import android.content.Context
import android.graphics.Typeface
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * The business's heading font (the one picked in BookedUp's Customize look), downloaded once from the
 * BookedUp server and kept in the app's private files. Only fonts from the paired server are fetched.
 */
object Fonts {

    private const val MAX_BYTES = 3 shl 20 // our largest font is about 0.5 MB

    private fun file(context: Context, key: String) = File(File(context.filesDir, "fonts"), "$key.ttf")

    /** The heading typeface for [look], or null (use the normal font) when it isn't downloaded yet. */
    fun typeface(context: Context, look: Protocol.Look): Typeface? {
        if (look.font.isEmpty()) return null
        val f = file(context, look.font)
        if (!f.isFile) return null
        return try {
            Typeface.createFromFile(f)
        } catch (_: RuntimeException) {
            f.delete()
            null
        }
    }

    /** Downloads the font if it's missing. Blocking; call from a background thread. */
    fun ensure(context: Context, look: Protocol.Look, server: String) {
        if (look.font.isEmpty() || look.fontUrl.isEmpty()) return
        val f = file(context, look.font)
        if (f.isFile) return
        if (!sameHost(look.fontUrl, server)) return
        val conn = try {
            URL(look.fontUrl).openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return
        }
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            if (conn.responseCode != 200) return
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${look.font}.part")
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw IOException("font too large")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!tmp.renameTo(f)) tmp.delete()
        } catch (_: IOException) {
            File(f.parentFile, "${look.font}.part").delete()
        } catch (_: SecurityException) {
        } finally {
            conn.disconnect()
        }
    }

    private fun sameHost(url: String, server: String): Boolean = try {
        val u = URI(url)
        "https".equals(u.scheme, ignoreCase = true) && u.host.equals(URI(server).host, ignoreCase = true)
    } catch (_: Exception) {
        false
    }
}
