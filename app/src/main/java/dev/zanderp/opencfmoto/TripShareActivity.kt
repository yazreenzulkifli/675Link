// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** Turns a saved ride into a picture: stats and route over a photo, a dark card, or a clear sticker. */
class TripShareActivity : AppCompatActivity() {
    private lateinit var share: RideShare
    private lateinit var preview: TripShareView
    private var layout = ShareLayout.CLASSIC

    /** The rider's own title for this ride or day; null shows "Morning Ride" and so on. */
    private var customTitle: String? = null
    private val titleKey get() = "title:${share.total.id}:${share.rides.size}"
    private var busy = false
    private val shown = mutableSetOf<TripShareOverlay.Item>()

    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) loadPhoto(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val found = RideShare.of(intent.getStringArrayExtra(EXTRA_IDS).orEmpty().mapNotNull { TripStore.get(this, it) })
        if (found == null) { finish(); return }
        share = found
        enableEdgeToEdge()
        setContentView(R.layout.activity_trip_share)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.trip_share_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        if (share.rides.size > 1) findViewById<TextView>(R.id.trip_share_heading).setText(R.string.trip_share_day_title)
        preview = findViewById(R.id.trip_share_preview)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        TripShareOverlay.Item.entries.filterTo(shown) { prefs.getBoolean(it.name, it.onByDefault) }
        layout = prefs.getString(PREF_LAYOUT, null).let { name -> ShareLayout.entries.find { it.name == name } } ?: ShareLayout.CLASSIC
        customTitle = prefs.getString(titleKey, null)
        buildDots()
        preview.hasPage = { step -> layoutAt(step) != null }
        preview.pageOverlay = { step -> layoutAt(step)?.let(drawn::get) }
        preview.onSwiped = { step -> layoutAt(step)?.let(::setLayout) }
        buildItemChips()
        redraw()

        findViewById<View>(R.id.trip_share_back).setOnClickListener { finish() }
        // Tapping Photo again picks a different one.
        findViewById<View>(R.id.trip_share_style_photo).setOnClickListener {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.trip_share_style_dark).setOnClickListener { setStyle(TripShareView.Style.DARK) }
        findViewById<View>(R.id.trip_share_style_sticker).setOnClickListener { setStyle(TripShareView.Style.STICKER) }
        findViewById<View>(R.id.trip_share_save).setOnClickListener { withImage(::saveToGallery) { toast(R.string.trip_share_saved) } }
        findViewById<View>(R.id.trip_share_copy).setOnClickListener { withImage(::writeCacheFile, ::copyImage) }
        findViewById<View>(R.id.trip_share_send).setOnClickListener { withImage(::writeCacheFile, ::sendImage) }
        setStyle(TripShareView.Style.DARK)
    }

    private fun setStyle(style: TripShareView.Style) {
        preview.style = style
        for ((id, s) in listOf(
            R.id.trip_share_style_photo to TripShareView.Style.PHOTO,
            R.id.trip_share_style_dark to TripShareView.Style.DARK,
            R.id.trip_share_style_sticker to TripShareView.Style.STICKER,
        )) paintChip(findViewById(id), s == style)
        findViewById<TextView>(R.id.trip_share_hint).setText(
            if (style == TripShareView.Style.STICKER) R.string.trip_share_hint_sticker else R.string.trip_share_hint_move,
        )
    }

    private fun paintChip(chip: TextView, on: Boolean) {
        chip.isSelected = on
        chip.setBackgroundResource(if (on) R.drawable.trip_export_btn else R.drawable.trip_share_btn)
        chip.setTextColor(if (on) 0xFFFFFFFF.toInt() else ContextCompat.getColor(this, R.color.home_text))
    }

    /** Drawn overlays, so a swipe can show the next look straight away. Emptied when a detail changes. */
    private val drawn = HashMap<ShareLayout, Bitmap>()

    private fun overlayOf(l: ShareLayout): Bitmap =
        drawn.getOrPut(l) { TripShareOverlay.render(this, share, l, shown, customTitle) }

    private fun layoutAt(step: Int): ShareLayout? = ShareLayout.entries.getOrNull(layout.ordinal + step)

    private fun redraw() {
        drawn.clear()
        showLayout()
    }

    private fun showLayout() {
        preview.overlay = overlayOf(layout)
        // The cards at the sides fill in right after, one at a time.
        for (step in intArrayOf(1, -1, 2, -2)) preview.post {
            val l = layoutAt(step)
            if (!isDestroyed && l != null && l !in drawn) {
                overlayOf(l)
                preview.invalidate()
            }
        }
    }

    private fun setLayout(choice: ShareLayout) {
        layout = choice
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_LAYOUT, choice.name).apply()
        paintDots()
        buildItemChips()
        showLayout()
    }

    private fun addChip(row: LinearLayout, label: Int): TextView {
        val d = resources.displayMetrics.density
        return TextView(this).apply {
            setText(label)
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * d).toInt())
                .apply { marginEnd = (8 * d).toInt() }
            row.addView(this)
        }
    }

    /** One dot per look. They show where you are, and tapping one jumps there. */
    private fun buildDots() {
        val row = findViewById<LinearLayout>(R.id.trip_share_dots)
        val d = resources.displayMetrics.density
        for (choice in ShareLayout.entries) row.addView(ImageView(this).apply {
            setImageResource(R.drawable.home_dot)
            contentDescription = getString(choice.label)
            setPadding((8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt())
            layoutParams = LinearLayout.LayoutParams((24 * d).toInt(), (32 * d).toInt())
            setOnClickListener { setLayout(choice) }
        })
        paintDots()
    }

    private fun paintDots() {
        findViewById<TextView>(R.id.trip_share_layout_name).setText(layout.label)
        val row = findViewById<LinearLayout>(R.id.trip_share_dots)
        for (l in ShareLayout.entries) (row.getChildAt(l.ordinal) as ImageView).apply {
            isSelected = l == layout
            imageTintList = ColorStateList.valueOf(
                if (isSelected) ContextCompat.getColor(context, R.color.home_cyan) else 0xFFCBD5E1.toInt(),
            )
        }
    }

    /** One on/off chip per ride detail this layout can show. The choice is remembered for the next ride. */
    private fun buildItemChips() {
        val row = findViewById<LinearLayout>(R.id.trip_share_items)
        row.removeAllViews()
        if (layout.title) {
            val chip = addChip(row, R.string.trip_share_edit_title)
            paintChip(chip, false)
            chip.text = getString(R.string.trip_share_edit_title, customTitle ?: getString(share.titleRes()))
            chip.maxWidth = (220 * resources.displayMetrics.density).toInt()
            chip.ellipsize = TextUtils.TruncateAt.END
            chip.setOnClickListener { editTitle() }
        }
        for (item in TripShareOverlay.Item.entries) {
            if (!layout.uses(item)) continue
            val available = TripShareOverlay.valueOf(share, item) != null
            // A ride count only makes sense for a picture of several rides.
            if (item == TripShareOverlay.Item.RIDES && !available) continue
            val chip = addChip(row, item.label)
            chip.alpha = if (available) 1f else 0.4f
            paintChip(chip, available && item in shown)
            chip.setOnClickListener {
                if (!available) { toast(R.string.trip_share_no_value); return@setOnClickListener }
                val on = item !in shown
                if (on) shown.add(item) else shown.remove(item)
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(item.name, on).apply()
                paintChip(chip, on)
                redraw()
            }
        }
    }

    private fun editTitle() {
        val d = resources.displayMetrics.density
        val input = EditText(this).apply {
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(MAX_TITLE))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            hint = getString(share.titleRes())
            setText(customTitle.orEmpty())
            setSelection(text.length)
        }
        val wrap = FrameLayout(this).apply {
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
            addView(input)
        }
        val dialog = GlassAlertBuilder(this)
            .setTitle(R.string.trip_share_title_dialog)
            .setMessage(R.string.trip_share_title_help)
            .setView(wrap)
            .setPositiveButton(R.string.trip_share_save) { _, _ ->
                customTitle = input.text.toString().trim().ifEmpty { null }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(titleKey, customTitle).apply()
                buildItemChips()
                redraw()
            }
            .setNegativeButton(R.string.dash_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun loadPhoto(uri: Uri) {
        thread {
            val bmp = runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > MAX_PHOTO_PX) {
                        val s = MAX_PHOTO_PX.toDouble() / longest
                        d.setTargetSize(
                            (info.size.width * s).toInt().coerceAtLeast(1),
                            (info.size.height * s).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (bmp == null) { toast(R.string.trip_share_photo_failed); return@runOnUiThread }
                preview.photo = bmp
                setStyle(TripShareView.Style.PHOTO)
            }
        }
    }

    /** Writes the picture off the main thread, then hands its uri to [then]. */
    private fun withImage(write: (Bitmap) -> Uri, then: (Uri) -> Unit) {
        if (busy) return
        val bmp = preview.export() ?: return
        busy = true
        thread {
            val result = runCatching { write(bmp) }
            runOnUiThread {
                busy = false
                if (isDestroyed) return@runOnUiThread
                result.mapCatching(then).onFailure {
                    LogBus.log("[trip] share image failed: $it")
                    toast(R.string.trip_share_failed)
                }
            }
        }
    }

    private fun writeCacheFile(bmp: Bitmap): Uri {
        val dir = File(cacheDir, "trip-export").apply { mkdirs() }
        // A new name each time, so other apps don't show an older cached picture.
        dir.listFiles { f -> f.name.startsWith(FILE_PREFIX) && System.currentTimeMillis() - f.lastModified() > KEEP_MS }
            ?.forEach { it.delete() }
        val file = File(dir, "$FILE_PREFIX${System.currentTimeMillis()}.png")
        file.outputStream().use { if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("compress") }
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    }

    private fun saveToGallery(bmp: Bitmap): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$FILE_PREFIX${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/675Link")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("insert")
        try {
            (contentResolver.openOutputStream(uri) ?: throw IOException("open"))
                .use { if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("compress") }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun copyImage(uri: Uri) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newUri(contentResolver, getString(R.string.trips_share), uri))
        toast(R.string.trip_share_copied)
    }

    private fun sendImage(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, share.total.shareText())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(contentResolver, null, uri)
        }
        startActivity(Intent.createChooser(send, getString(R.string.trips_share)))
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    companion object {
        private const val EXTRA_IDS = "trip_ids"
        private const val PREFS = "trip_share"
        private const val MAX_TITLE = 40
        private const val PREF_LAYOUT = "layout"
        private const val FILE_PREFIX = "675link-ride-"
        private const val MAX_PHOTO_PX = 2560
        private const val KEEP_MS = 24L * 60 * 60 * 1000

        fun start(ctx: Context, ids: List<String>) {
            ctx.startActivity(Intent(ctx, TripShareActivity::class.java).putExtra(EXTRA_IDS, ids.toTypedArray()))
        }
    }
}
