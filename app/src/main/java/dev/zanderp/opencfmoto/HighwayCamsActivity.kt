// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** Phone screen with one highway's CCTV stills; reloads every minute while it is open. */
class HighwayCamsActivity : AppCompatActivity() {

    private class Tile(val shot: HighwayCams.Shot, val bitmap: Bitmap?)

    private lateinit var grid: LinearLayout
    private lateinit var status: TextView
    private lateinit var picker: TextView
    private lateinit var swipe: SwipeRefreshLayout
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val refresh = Runnable { load() }

    private var highway = HighwayCams.HIGHWAYS.first()
    private var tiles: List<Tile> = emptyList()
    /** Bumped per load, so a slow answer for a highway you already left is dropped. */
    private var loadId = 0
    private var loading = false

    private var zoom: Dialog? = null
    private var zoomId: String? = null
    private var zoomImage: ImageView? = null
    private var zoomText: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_highway_cams)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.cams_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        grid = findViewById(R.id.cams_grid)
        status = findViewById(R.id.cams_status)
        picker = findViewById(R.id.cams_picker)
        val saved = prefs().getString(KEY_HIGHWAY, null)
        highway = HighwayCams.HIGHWAYS.firstOrNull { it.folder == saved } ?: highway
        picker.text = highway.label
        picker.setOnClickListener { pickHighway() }
        findViewById<View>(R.id.cams_back).setOnClickListener { finish() }
        swipe = findViewById(R.id.cams_swipe)
        swipe.setColorSchemeColors(ContextCompat.getColor(this, R.color.home_cyan))
        swipe.setOnRefreshListener { if (!loading) load() }
        findViewById<View>(R.id.cams_refresh).setOnClickListener {
            swipe.isRefreshing = true
            if (!loading) load()
        }
        findViewById<View>(R.id.cams_credit).setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HighwayCams.SITE_URL))) }
        }
    }

    override fun onStart() {
        super.onStart()
        load()
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacks(refresh)
        loadId++
        loading = false
        swipe.isRefreshing = false
    }

    override fun onDestroy() {
        zoom?.dismiss()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences("highway_cams", Context.MODE_PRIVATE)

    private fun pickHighway() {
        val all = HighwayCams.HIGHWAYS
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cams_pick)
            .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOf(highway)) { d, i ->
                d.dismiss()
                if (all[i] == highway) return@setSingleChoiceItems
                highway = all[i]
                prefs().edit().putString(KEY_HIGHWAY, highway.folder).apply()
                picker.text = highway.label
                tiles = emptyList()
                grid.removeAllViews()
                load()
            }
            .show()
    }

    private fun load() {
        main.removeCallbacks(refresh)
        val id = ++loadId
        val target = highway
        loading = true
        if (tiles.isEmpty()) status.setText(R.string.cams_loading)
        io.execute {
            if (id != loadId) return@execute
            val result = runCatching {
                HighwayCams.load(target).map { shot ->
                    Tile(shot, shot.photo?.let { BitmapFactory.decodeByteArray(it.jpeg, 0, it.jpeg.size) })
                }
            }
            main.post {
                if (id != loadId) return@post
                loading = false
                swipe.isRefreshing = false
                result.onSuccess { show(it) }.onFailure { e ->
                    LogBus.log("[CCTV] ${target.folder} failed: $e")
                    status.setText(if (tiles.isEmpty()) R.string.cams_failed else R.string.cams_failed_old)
                }
                main.postDelayed(refresh, HighwayCams.REFRESH_MS)
            }
        }
    }

    private fun show(list: List<Tile>) {
        tiles = list
        status.text = getString(R.string.cams_updated, clock(System.currentTimeMillis()))
        grid.removeAllViews()
        val columns = if (resources.configuration.screenWidthDp >= 600) 3 else 2
        for (row in list.chunked(columns)) {
            val line = LinearLayout(this)
            for (i in 0 until columns) {
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    .apply { setMargins(dp(5), dp(5), dp(5), dp(5)) }
                line.addView(row.getOrNull(i)?.let { card(it) } ?: View(this), lp)
            }
            grid.addView(line)
        }
        if (zoom != null) list.firstOrNull { it.shot.camera.id == zoomId }?.let { bindZoom(it) }
    }

    private fun card(tile: Tile): View {
        val image = photoView(tile)
        val (place, _) = HighwayCams.splitDirection(tile.shot.camera.name)
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            addView(label(place, 13f, R.color.home_text, bold = true))
            addView(label(detail(tile), 12f, if (tile.shot.photo?.old == true) R.color.home_red else R.color.home_text_2))
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(image)
            addView(text)
        }
        return MaterialCardView(this).apply {
            radius = dp(10).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(context, R.color.home_border)
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.home_card))
            contentDescription = listOf(place, detail(tile)).filter { it.isNotEmpty() }.joinToString()
            addView(body)
            if (tile.bitmap != null) setOnClickListener { openZoom(tile) }
        }
    }

    /** 4:3 like the cameras, whatever the column width. */
    private fun photoView(tile: Tile): View = object : FrameLayout(this) {
        override fun onMeasure(w: Int, h: Int) {
            val height = MeasureSpec.getSize(w) * 3 / 4
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }
    }.apply {
        setBackgroundColor(ContextCompat.getColor(context, R.color.home_border))
        val fill = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (tile.bitmap != null) {
            addView(ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(tile.bitmap)
            }, fill)
        } else {
            addView(label(getString(R.string.cams_no_photo), 12f, R.color.home_text_2).apply { gravity = Gravity.CENTER }, fill)
        }
    }

    private fun detail(tile: Tile): String {
        val dir = when (HighwayCams.splitDirection(tile.shot.camera.name).second) {
            "NB" -> getString(R.string.cams_north)
            "SB" -> getString(R.string.cams_south)
            "EB" -> getString(R.string.cams_east)
            "WB" -> getString(R.string.cams_west)
            else -> null
        }
        val photo = tile.shot.photo
        val time = when {
            photo == null || tile.bitmap == null -> null
            photo.publishedAtMs <= 0 -> getString(R.string.cams_time_unknown)
            photo.old -> getString(
                R.string.cams_old,
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(photo.publishedAtMs)),
            )
            else -> null // the camera's own time is stamped on the photo
        }
        return listOfNotNull(dir, time).joinToString(" · ")
    }

    private fun openZoom(tile: Tile) {
        zoom?.dismiss()
        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val caption = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(28))
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(caption)
        }
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar)
        body.setOnClickListener { dialog.dismiss() }
        dialog.setContentView(body)
        dialog.setOnDismissListener {
            if (zoom === dialog) {
                zoom = null
                zoomImage = null
                zoomText = null
            }
        }
        zoom = dialog
        zoomId = tile.shot.camera.id
        zoomImage = image
        zoomText = caption
        bindZoom(tile)
        dialog.show()
    }

    /** Also called on each refresh; a camera that fails keeps its last photo and time. */
    private fun bindZoom(tile: Tile) {
        val bitmap = tile.bitmap ?: return
        zoomImage?.setImageBitmap(bitmap)
        zoomText?.text = "${HighwayCams.splitDirection(tile.shot.camera.name).first}\n${detail(tile)}".trim()
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(ContextCompat.getColor(context, color))
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun clock(ms: Long): String = android.text.format.DateFormat.getTimeFormat(this).format(Date(ms))

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val KEY_HIGHWAY = "highway"

        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, HighwayCamsActivity::class.java))
    }
}
