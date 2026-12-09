package app.pixelferry.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import app.pixelferry.Diagnostics
import app.pixelferry.Hub
import app.pixelferry.TransferService
import app.pixelferry.TransferService.Companion.fmt
import app.pixelferry.core.FoundPixel
import app.pixelferry.core.Hashing
import app.pixelferry.core.NotAccepted
import app.pixelferry.core.PixelClient
import app.pixelferry.core.SourceEntry
import app.pixelferry.send.LocalMedia
import app.pixelferry.send.Pairings
import app.pixelferry.send.SendJob
import kotlin.concurrent.thread

/**
 * Runs on the phone/tablet that HAS the photos (OnePlus Pad 3, Oppo…): sends them to the Pixel over Wi-Fi.
 * No cable, so the Pixel can stay on its charger and nothing depends on USB modes.
 */
class SendActivity : Activity() {
    private lateinit var body: LinearLayout
    private var pixel: FoundPixel? = null
    private val owner by lazy { EditText(this).apply { hint = "e.g. Sh" } }
    private val device by lazy { EditText(this).apply { hint = "e.g. OnePlusPad3" } }
    private val code by lazy { EditText(this).apply { hint = "XXXX-XXXX-XXXX-XXXX-XXXX-XXXX" } }
    private val address by lazy { EditText(this).apply { hint = "Pixel address, e.g. 192.168.1.20" } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        window.statusBarColor = C.PRIMARY
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(C.BG))
        body = vbox(0).apply { setBackgroundColor(C.BG); setPadding(0, 0, 0, dp(24)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(C.BG); addView(body) })
        listOf(owner, device, code, address).forEach { style(it) }
        owner.setText(getSharedPreferences("pf", 0).getString("lastOwner", "") ?: "")
        device.setText(Pairings.deviceName().replace(" ", ""))
        search()
    }

    private fun style(e: EditText) {
        e.textSize = 18f; e.setTextColor(C.INK); e.setHintTextColor(C.INK2); e.setSingleLine()
        e.background = rounded(C.BG, dpf(14f), dp(1), C.LINE); e.setPadding(dp(14), dp(12), dp(14), dp(12)); e.minHeight = dp(52)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun search() {
        body.removeAllViews()
        body.add(hero("Send to your Pixel", "Over Wi-Fi. Keep the Pixel on its charger.", "📤"),
            card().add(centered(ProgressRing(this).apply { indeterminate = true; center = "" }), p("Looking for your Pixel on this Wi-Fi…")))
        thread {
            val found = PixelClient.discover()
            runOnUiThread { if (!isDestroyed) render(found) }
        }
    }

    private fun render(found: List<FoundPixel>) {
        body.removeAllViews()
        body.addView(hero("Send to your Pixel", "Over Wi-Fi. Keep the Pixel on its charger.", "📤"))
        val px = found.firstOrNull { Pairings.keyFor(this, it.pin) != null } ?: found.firstOrNull()
        pixel = px
        val paired = px != null && Pairings.keyFor(this, px.pin) != null
        val c = card()
        when {
            px == null -> c.add(chip("Pixel not found", C.WARN, C.TINT_AMBER), h("Open PixelFerry on the Pixel"),
                p("On the Pixel: PixelFerry › A computer or another phone. Both must be on the same Wi-Fi.\n\nIf it still isn't found, type the address and code shown on the Pixel:"),
                address, code.apply { (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8) },
                btn("Try again", primary = true) { tryManual() })
            paired -> c.add(chip("✓  Found your Pixel", C.SUCCESS, C.TINT_GREEN), p("Paired before. No code needed.", 15f))
            else -> c.add(chip("Found a Pixel", C.PRIMARY, C.TINT_BLUE), h("First time: type the code"),
                p("The code is shown on the Pixel under A computer or another phone. You only type it once.", 15f), code)
        }
        body.addView(c)
        if (px != null) {
            body.add(card().add(h("Whose photos?"), text("Name", 13f, C.INK2), owner,
                text("This device", 13f, C.INK2).apply { setPadding(0, dp(10), 0, dp(4)) }, device,
                p("They'll go to the Pixel's PixelFerry folder for this device, tagged like Sh_OnePlusPad3_IMG_1234.", 14f)))
            body.addView(btn("Send everything new", primary = true) { send() }.apply {
                (layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), dp(6), dp(16), dp(6)) })
            body.addView(btn("Delete what Google already has", color = C.DANGER) { deleteBackedUp() }.apply {
                (layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), dp(6), dp(16), dp(6)) })
        }
        if (px != null) body.addView(link("Type the Pixel's address instead (hotspot, travel Wi-Fi)") { render(emptyList()) })
        body.addView(link("Search again") { search() })
    }

    private fun tryManual() {
        val ip = address.text.toString().trim()
        if (ip.isEmpty()) { search(); return }
        val c = code.text.toString().replace("-", "").replace(" ", "").uppercase()
        if (c.length != 24) { code.error = "24 characters, shown on the Pixel"; return }
        render(listOf(FoundPixel(ip, 8443, c.drop(8))))
    }

    /** First time: log in with the code once, keep this device's own key. */
    private fun ensurePaired(px: FoundPixel): Boolean {
        if (Pairings.keyFor(this, px.pin) != null) return true
        val typed = code.text.toString()
        if (typed.isBlank()) { runOnUiThread { code.error = "Type the code shown on the Pixel" }; return false }
        return try {
            Pairings.client(this, px, typed).use { cl -> cl.pair()?.let { Pairings.save(this, px.pin, it); true } ?: false }
        } catch (e: Exception) {
            runOnUiThread { toast(if (e is NotAccepted) "The Pixel didn't accept that code." else "Couldn't pair: ${e.message}") }
            Diagnostics.log(this, "SEND", "pair failed: $e"); false
        }
    }

    private fun hasMediaPermission() = checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /**
     * ColorOS (OnePlus/OPPO) and other phones pause apps in the background. Ask once to be exempt, and show
     * the maker's extra switch, so a long send keeps going with the screen off.
     */
    private fun backgroundOk(): Boolean {
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            val prefs = getSharedPreferences("pf_send", 0)
            if (!prefs.getBoolean("oemTipShown", false) && Build.MANUFACTURER.lowercase() in setOf("oneplus", "oppo", "realme", "xiaomi", "vivo", "samsung", "huawei", "honor")) {
                prefs.edit().putBoolean("oemTipShown", true).apply()
                AlertDialog.Builder(this).setTitle("One more switch on ${Build.MANUFACTURER}")
                    .setMessage("So long sends don't stop when the screen turns off:\n\n1. App info › Battery usage › allow background activity (may be called \"Allow background running\").\n2. In Recent apps, lock PixelFerry (swipe down on it or tap its lock).\n\nThen tap Send again.")
                    .setPositiveButton("Open App info") { _, _ ->
                        try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {} }
                    .setNegativeButton("Done already", null).show()
                return false
            }
            return true
        }
        try {
            @Suppress("BatteryLife")
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) { return true }
        toast("Allow it, then tap Send again.")
        return false
    }

    private fun send() {
        val px = pixel ?: return
        if (!backgroundOk()) return
        if (!hasMediaPermission()) { requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1); return }
        val o = owner.text.toString().trim(); val d = device.text.toString().trim()
        if (o.isEmpty()) { owner.error = "Whose photos are these? e.g. Sh"; return }
        if (d.isEmpty()) { device.error = "Which device? e.g. OnePlusPad3"; return }
        if (Hub.run.active) { toast("Something is already running. Wait for it or stop it."); return }
        getSharedPreferences("pf", 0).edit().putString("lastOwner", o).apply()
        toast("Getting ready…")
        thread {
            if (!ensurePaired(px)) return@thread
            val all = LocalMedia.list(this)
            if (all.isEmpty()) { runOnUiThread { toast("No photos or videos found on this device.") }; return@thread }
            TransferService.pendingSend = SendJob(px, o, d, all)
            TransferService.send(this, TransferService.ACTION_SEND_WIFI)
            runOnUiThread { startActivity(Intent(this, MainActivity::class.java)); finish() }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (hasMediaPermission()) toast("Thanks. Tap Send again.")
    }

    // ---------------- delete what Google already has (on THIS device) ----------------

    private var toDelete: List<Pair<SourceEntry, String>> = emptyList()

    private fun deleteBackedUp() {
        val px = pixel ?: return
        if (!hasMediaPermission()) { requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1); return }
        toast("Asking the Pixel what Google already has…")
        thread {
            if (!ensurePaired(px)) return@thread
            val ok = try { Pairings.client(this, px).use { it.deletable() } } catch (e: Exception) {
                runOnUiThread { toast("Couldn't ask the Pixel: ${e.message}") }; return@thread }
            val local = LocalMedia.list(this).associateBy { it.itemKey }
            // only files that are still byte-identical to what the Pixel verified
            val match = ok.mapNotNull { (key, sha) ->
                val e = local[key] ?: return@mapNotNull null
                val now = try { contentResolver.openInputStream(Uri.parse(e.ref))!!.use { Hashing.sha256(it) } } catch (_: Exception) { null }
                if (now == sha) e to key else null
            }
            runOnUiThread { if (!isDestroyed) confirmDelete(match) }
        }
    }

    private fun confirmDelete(match: List<Pair<SourceEntry, String>>) {
        if (match.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Nothing to delete yet")
                .setMessage("Photos become deletable here once Google Photos on the Pixel has them (the Pixel's Make them deletable step).")
                .setPositiveButton("OK", null).show(); return
        }
        val bytes = match.sumOf { it.first.size }
        AlertDialog.Builder(this).setTitle("Delete %,d photos from this device?".format(match.size))
            .setMessage("They (${fmt(bytes)}) are on the Pixel, checked byte for byte, and confirmed in Google Photos. Anything not confirmed is NOT included.\n\nGoogle Photos must be on Original quality.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                AlertDialog.Builder(this).setTitle("Last check")
                    .setMessage("Permanently delete %,d photos from this device? Android will ask you once more.".format(match.size))
                    .setNegativeButton("No, keep them", null)
                    .setPositiveButton("Yes, delete") { _, _ -> doDelete(match) }.show()
            }.show()
    }

    private fun doDelete(match: List<Pair<SourceEntry, String>>) {
        toDelete = match
        val uris = match.map { Uri.parse(it.first.ref) }
        if (Build.VERSION.SDK_INT >= 30) {
            // Android 11+: the system shows its own delete confirmation for other apps' photos
            val pi = MediaStore.createDeleteRequest(contentResolver, uris)
            @Suppress("DEPRECATION") startIntentSenderForResult(pi.intentSender, REQ_DELETE, null, 0, 0, 0)
        } else thread {
            val done = match.filter { (e, _) -> try { contentResolver.delete(Uri.parse(e.ref), null, null) > 0 } catch (_: Exception) { false } }
            afterDelete(done)
        }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_DELETE) return
        if (resultCode != RESULT_OK) { toast("Nothing deleted."); return }
        val list = toDelete
        thread { afterDelete(list) }
    }

    private fun afterDelete(done: List<Pair<SourceEntry, String>>) {
        val px = pixel
        try { if (px != null) Pairings.client(this, px).use { it.markDeleted(done.map { d -> d.second }) } } catch (_: Exception) {}
        Diagnostics.log(this, "SEND", "deleted ${done.size} originals on this device")
        runOnUiThread { toast("Deleted %,d. Space freed: %s".format(done.size, fmt(done.sumOf { it.first.size }))) }
    }

    companion object { const val REQ_DELETE = 42 }
}
