package app.pixelferry.send

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import app.pixelferry.DeviceNames
import app.pixelferry.core.FoundPixel
import app.pixelferry.core.MediaTypes
import app.pixelferry.core.Pairing
import app.pixelferry.core.PixelClient
import app.pixelferry.core.SourceEntry

/** This phone/tablet's own photos and videos, read from Android's media library (no cable needed). */
object LocalMedia {
    fun list(ctx: Context, progress: (Int) -> Unit = {}): List<SourceEntry> {
        val out = ArrayList<SourceEntry>()
        for ((base, isVideo) in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to false, MediaStore.Video.Media.EXTERNAL_CONTENT_URI to true)) {
            val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED, "datetaken", MediaStore.MediaColumns.RELATIVE_PATH)
            ctx.contentResolver.query(base, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0); val name = c.getString(1) ?: continue
                    if (!MediaTypes.isMedia(name)) continue // the Pixel only takes photos/videos
                    val size = c.getLong(2); if (size <= 0) continue
                    val modSec = c.getLong(3)
                    val taken = if (c.isNull(4)) 0L else c.getLong(4)
                    val folder = (c.getString(5) ?: "").trimEnd('/')
                    val uri = Uri.withAppendedPath(base, id.toString())
                    // stable across runs: folder + name + size + modified time
                    out += SourceEntry("ms:$folder/$name|$size|$modSec", name, size, if (taken > 0) taken else modSec * 1000, folder, uri.toString())
                    if (out.size % 500 == 0) progress(out.size)
                }
            }
        }
        progress(out.size)
        return out
    }
}

/** This device's identity and saved pairings with Pixels (one code per Pixel, ever). */
object Pairings {
    private fun p(ctx: Context) = ctx.getSharedPreferences("pf_send", 0)

    fun deviceId(ctx: Context): String = p(ctx).getString("id", null)
        ?: ("ph-" + java.util.UUID.randomUUID().toString().replace("-", "").take(20)).also { p(ctx).edit().putString("id", it).apply() }

    fun deviceName(): String = DeviceNames.friendly(Build.MODEL) ?: Build.MODEL ?: "Phone"

    fun keyFor(ctx: Context, pin: String): String? = p(ctx).getString("key_$pin", null)
    fun save(ctx: Context, pin: String, key: String) = p(ctx).edit().putString("key_$pin", key).apply()
    fun forget(ctx: Context, pin: String) = p(ctx).edit().remove("key_$pin").apply()

    /** A client for this Pixel: saved key if paired, else the typed code. */
    fun client(ctx: Context, px: FoundPixel, code: String? = null): PixelClient {
        if (code != null) {
            val c = code.replace("-", "").replace(" ", "").uppercase()
            require(c.length == Pairing.TOKEN_CHARS + Pairing.PIN_CHARS) { "The code is 24 characters, like K7QM-2XHD-9F3B-WPRA-8C1N-ZT4E." }
            return PixelClient(px.ip, px.port, c.take(Pairing.TOKEN_CHARS), c.drop(Pairing.TOKEN_CHARS), deviceId(ctx), savedKey = false)
        }
        val key = keyFor(ctx, px.pin) ?: throw IllegalStateException("not paired")
        return PixelClient(px.ip, px.port, key, px.pin, deviceId(ctx), savedKey = true)
    }
}

/** What the background service needs to send. */
class SendJob(val pixel: FoundPixel, val owner: String, val device: String, val entries: List<SourceEntry>)
