package app.ember.camera

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** One choice in the settings sheet. The first option is the default unless [default] says otherwise. */
class Setting(
    val key: String,
    val title: String,
    val options: List<String>,
    val section: String,
    val about: String,
    val default: Int = 0,
)

object Settings {
    const val PHOTO = "PHOTO"
    const val VIDEO = "VIDEO"
    const val ME = "2D ME (VIDEO)"
    const val SCREEN = "SCREEN HELPERS"

    // ----- photo -----
    val PROCESS = Setting("process", "PROCESSING", listOf("STANDARD", "AUTO", "HDR", "NIGHT", "PORTRAIT", "RETOUCH"), PHOTO,
        "Uses Samsung's own multi-shot processing. HDR keeps bright skies and dark shadows, NIGHT stacks shots for clean low light, PORTRAIT blurs the background.")
    val FORMAT = Setting("format", "FORMAT", listOf("JPEG", "ULTRA HDR", "RAW + JPEG"), PHOTO,
        "ULTRA HDR photos glow brighter on HDR screens. RAW + JPEG also saves a DNG file with all the sensor data for editing in Lightroom or Snapseed.")
    val SIZE = Setting("size", "PHOTO SIZE", listOf("STANDARD", "MAXIMUM"), PHOTO,
        "MAXIMUM asks for the biggest size the camera gives apps (up to 50 MP on some lenses). It is slower, and very big photos may save without the look.")
    val JPEG = Setting("jpegq", "JPEG QUALITY", listOf("100", "95", "90"), PHOTO,
        "100 keeps the most detail. Lower numbers make smaller files.")
    val DETAIL = Setting("detail", "DETAIL", listOf("STANDARD", "CRISP", "CLEAN"), PHOTO,
        "CRISP sharpens fine detail and keeps natural grain. CLEAN removes more noise for smoother night shots.")
    val TIMER = Setting("timer", "TIMER", listOf("OFF", "3 S", "10 S"), PHOTO,
        "Waits before taking the photo.")
    val ORIGINALS = Setting("keeporig", "KEEP ORIGINALS", listOf("ON", "OFF"), PHOTO,
        "When a look, the face circle or 2D ME is used, also keep the untouched shot in DCIM/Ember/Originals.")

    // ----- video -----
    val HDR_VIDEO = Setting("hdrv", "HDR VIDEO", listOf("OFF", "HDR10"), VIDEO,
        "Records 10-bit HDR (HLG) with brighter highlights and richer color. Looks, faces and 2D ME save it as a normal video.")
    val BITRATE = Setting("bitrate", "BITRATE", listOf("HIGH", "MAX", "STANDARD"), VIDEO,
        "How much data each second of video gets. MAX keeps the most detail but makes big files.")
    val STAB = Setting("stab", "STABILIZATION", listOf("ON", "STEADY", "OFF"), VIDEO,
        "STEADY is the strongest smoothing (it crops in a little).")

    // ----- 2D ME -----
    val STYLE = Setting("style", "STYLE", BodyStyle.values().map { it.label }, ME,
        "How you get drawn.")
    val RATE = Setting("rate", "DRAWINGS / SEC", listOf("12", "8", "24"), ME,
        "12 is the classic choppy 2D look (on twos). 8 is choppier. 24 is smooth.")
    val OUTLINE = Setting("outline", "OUTLINE", listOf("BOLD", "THIN", "NONE"), ME,
        "The line drawn around your body.")
    val MY_FACE = Setting("myface", "YOUR FACE", listOf("CIRCLE", "DRAWN"), ME,
        "CIRCLE covers your face with the orange circle. DRAWN draws your face in the style instead.")
    val FINDER = Setting("finder", "BODY FINDER", listOf("FULL BODY", "FAST"), ME,
        "FULL BODY finds you head to feet, hands and all, and tells people apart (slower). FAST is the older selfie finder.")

    // ----- screen helpers -----
    val GRID = Setting("grid2", "GRID", listOf("OFF", "THIRDS"), SCREEN, "Rule-of-thirds lines.")
    val LEVEL = Setting("level", "LEVEL", listOf("OFF", "ON"), SCREEN, "A line that turns orange when the phone is straight.")
    val HISTOGRAM = Setting("histo", "HISTOGRAM", listOf("OFF", "ON"), SCREEN, "A graph of how bright the picture is, to spot blown-out or crushed areas.")
    val PEAKING = Setting("peak", "FOCUS PEAKING", listOf("OFF", "ON"), SCREEN, "Paints the sharpest edges red so you can see what's in focus.")
    val ZEBRAS = Setting("zebra", "ZEBRAS", listOf("OFF", "ON"), SCREEN, "Stripes over parts that are too bright (losing detail).")

    val all = listOf(PROCESS, FORMAT, SIZE, JPEG, DETAIL, TIMER, ORIGINALS,
        HDR_VIDEO, BITRATE, STAB,
        STYLE, RATE, OUTLINE, MY_FACE, FINDER,
        GRID, LEVEL, HISTOGRAM, PEAKING, ZEBRAS)

    lateinit var prefs: SharedPreferences

    operator fun get(s: Setting): Int = prefs.getInt(s.key, s.default).coerceIn(0, s.options.size - 1)
    fun on(s: Setting): Boolean = s.options[get(s)].let { it != "OFF" }
    fun set(s: Setting, i: Int) = prefs.edit().putInt(s.key, i).apply()
    fun text(s: Setting) = s.options[get(s)]
}

/**
 * The settings sheet: one row per setting, each option a tap target.
 * [allowed] returns which options can be used right now (null = all), so options this camera
 * can't do are hidden.
 */
class SettingsSheet(
    private val ctx: Context,
    private val allowed: (Setting) -> List<Int>?,
    private val onChange: (Setting) -> Unit,
    private val onClose: () -> Unit,
) {
    private fun dp(v: Float) = (v * ctx.resources.displayMetrics.density).roundToInt()
    private val dim = Color.argb(140, 255, 255, 255)

    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = true) = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(color)
        letterSpacing = 0.12f
        typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    fun build(topInset: Int, bottomInset: Int): FrameLayout {
        val overlay = FrameLayout(ctx).apply { setBackgroundColor(Color.argb(245, 0, 0, 0)); isClickable = true }
        val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), topInset + dp(12f), dp(20f), bottomInset + dp(28f))
        }
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text("SETTINGS", 16f), LinearLayout.LayoutParams(0, -2, 1f))
        val done = text("DONE", 13f, CORAL).apply {
            setPadding(dp(14f), dp(10f), dp(4f), dp(10f))
            setOnClickListener { onClose() }
        }
        head.addView(done)
        col.addView(head)

        var section = ""
        for (s in Settings.all) {
            val ok = allowed(s)
            if (ok != null && ok.size <= 1) continue
            if (s.section != section) {
                section = s.section
                col.addView(text(section, 11f, CORAL), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(22f); bottomMargin = dp(2f) })
            }
            col.addView(row(s, ok))
        }
        scroll.addView(col)
        overlay.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        return overlay
    }

    private fun row(s: Setting, ok: List<Int>?): LinearLayout {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12f), 0, dp(2f)) }
        box.addView(text(s.title, 12f))
        val about = text(s.about, 11f, dim, bold = false).apply { letterSpacing = 0.02f; setPadding(0, dp(2f), 0, dp(6f)) }
        box.addView(about)
        val chips = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val views = ArrayList<Pair<Int, TextView>>()
        fun paint() {
            val cur = Settings[s]
            for ((i, v) in views) {
                val on = i == cur
                v.setTextColor(if (on) Color.BLACK else Color.WHITE)
                v.background = GradientDrawable().apply {
                    cornerRadius = dp(16f).toFloat()
                    if (on) setColor(CORAL) else { setColor(Color.TRANSPARENT); setStroke(dp(1f), Color.argb(90, 255, 255, 255)) }
                }
            }
        }
        s.options.forEachIndexed { i, name ->
            if (ok != null && i !in ok) return@forEachIndexed
            val chip = text(name, 11f).apply {
                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                setOnClickListener {
                    if (Settings[s] != i) { Settings.set(s, i); paint(); onChange(s) }
                }
            }
            chips.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8f) })
            views.add(i to chip)
        }
        paint()
        val hs = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false }
        hs.addView(chips)
        box.addView(hs)
        return box
    }
}
