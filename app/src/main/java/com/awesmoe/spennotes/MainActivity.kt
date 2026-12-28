package com.awesmoe.spennotes

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.*
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {
    private lateinit var drawingView: DrawingView
    private lateinit var prefs: SharedPreferences
    private lateinit var serverSwitcher: LinearLayout
    private lateinit var displayButton: TextView

    private enum class DisplayState { ON, OFF, UNKNOWN, UNSUPPORTED }
    private var displayState = DisplayState.UNKNOWN
    private var displayJob: Job? = null

    companion object {
        private const val LOCAL_TIMEOUT_MS = 5000

        // Must match pinote.h: MAX_STROKES_PER_NOTE / MAX_POINTS_PER_STROKE.
        // Beyond these the server's parser silently truncates (HTTP still says 200),
        // so enforcement has to happen here.
        private const val MAX_STROKES_PER_NOTE = 50
        private const val MAX_POINTS_PER_STROKE = 256
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)

        drawingView = DrawingView(this)

        val drawingContainer = findViewById<FrameLayout>(R.id.drawing_container)

        drawingContainer.addView(drawingView)

        findViewById<Button>(R.id.send_button).setOnClickListener { sendNoteToRpi() }
        findViewById<Button>(R.id.clear_button).setOnClickListener { drawingView.clear() }
        findViewById<Button>(R.id.clear_screen_button).setOnClickListener { clearPiScreen() }
        findViewById<Button>(R.id.newline_button).setOnClickListener { sendLineBreak() }
        findViewById<ImageButton>(R.id.settings_button).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        serverSwitcher = findViewById(R.id.server_switcher)

        displayButton = findViewById(R.id.display_button)
        displayButton.setOnClickListener { onDisplayButtonClicked() }
    }

    override fun onResume() {
        super.onResume()
        drawingView.updateSettings(
            spenOnly = prefs.getBoolean(SettingsActivity.KEY_SPEN_ONLY, false)
        )
        refreshServerSwitcher()
        refreshDisplayState()
    }

    private fun refreshServerSwitcher() {
        serverSwitcher.removeAllViews()
        val profiles = ServerProfile.loadAll(prefs)
        if (profiles.size <= 1) {
            serverSwitcher.visibility = View.GONE
            return
        }
        serverSwitcher.visibility = View.VISIBLE
        val activeIdx = ServerProfile.getActive(prefs).coerceIn(0, profiles.size - 1)

        for ((i, profile) in profiles.withIndex()) {
            val btn = Button(this).apply {
                text = profile.name
                textSize = 13f
                isAllCaps = false
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(4, 0, 4, 0)
                layoutParams = lp
                minimumHeight = 0
                minHeight = 40

                if (i == activeIdx) {
                    setBackgroundColor(0xFF1976D2.toInt())
                    setTextColor(0xFFFFFFFF.toInt())
                } else {
                    setBackgroundColor(0xFFE0E0E0.toInt())
                    setTextColor(0xFF424242.toInt())
                }

                setOnClickListener {
                    ServerProfile.setActive(prefs, i)
                    refreshServerSwitcher()
                    refreshDisplayState()
                }
            }
            serverSwitcher.addView(btn)
        }
    }

    private fun getActiveProfile(): ServerProfile? {
        val profiles = ServerProfile.loadAll(prefs)
        if (profiles.isEmpty()) return null
        val idx = ServerProfile.getActive(prefs).coerceIn(0, profiles.size - 1)
        return profiles[idx]
    }

    private fun showDisplayState(state: DisplayState) {
        displayState = state
        // INVISIBLE rather than GONE: servers without /display (404) just show an empty corner
        displayButton.visibility =
            if (state == DisplayState.UNSUPPORTED) View.INVISIBLE else View.VISIBLE
        val (label, color) = when (state) {
            DisplayState.ON -> "LCD on" to 0xFF2E7D32.toInt()
            DisplayState.OFF -> "LCD off" to 0xFFC62828.toInt()
            else -> "LCD ?" to 0xFF757575.toInt()
        }
        displayButton.text = label
        displayButton.setTextColor(color)
        displayButton.compoundDrawableTintList = ColorStateList.valueOf(color)
    }

    private fun refreshDisplayState(reportErrors: Boolean = false) {
        showDisplayState(DisplayState.UNKNOWN)
        displayRequest("GET", "/display", reportErrors)
    }

    private fun onDisplayButtonClicked() {
        // Explicit on/off instead of /display/toggle: requests may be retried via Tailscale
        // after a local timeout, and a repeated toggle would undo itself.
        when (displayState) {
            DisplayState.ON -> displayRequest("POST", "/display/off", reportErrors = true)
            DisplayState.OFF -> displayRequest("POST", "/display/on", reportErrors = true)
            else -> refreshDisplayState(reportErrors = true)
        }
    }

    private fun displayRequest(method: String, path: String, reportErrors: Boolean) {
        val profile = getActiveProfile()
        // Drop any pending answer, it may belong to the previously selected server
        displayJob?.cancel()
        if (profile == null) {
            showDisplayState(DisplayState.UNSUPPORTED)
            return
        }
        displayButton.isEnabled = method == "GET"  // no double taps while switching
        displayJob = lifecycleScope.launch {
            val state = try {
                val (code, body) = withContext(Dispatchers.IO) {
                    requestFromPi(profile, method, path)
                }
                when {
                    code == 404 -> DisplayState.UNSUPPORTED
                    code != 200 -> throw Exception("HTTP $code")
                    else -> when (JSONObject(body).optString("display")) {
                        "on" -> DisplayState.ON
                        "off" -> DisplayState.OFF
                        else -> DisplayState.UNKNOWN
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportErrors) {
                    Toast.makeText(this@MainActivity, "Display: ${e.message}", Toast.LENGTH_SHORT).show()
                }
                DisplayState.UNKNOWN
            }
            displayButton.isEnabled = true
            showDisplayState(state)
        }
    }

    private fun piRequest(
        path: String,
        body: String? = null,
        successMsg: String,
        failMsg: String,
        onSuccess: (() -> Unit)? = null
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val responseCode = postToPi(path, body)
                withContext(Dispatchers.Main) {
                    if (responseCode == 200) {
                        Toast.makeText(this@MainActivity, successMsg, Toast.LENGTH_SHORT).show()
                        onSuccess?.invoke()
                    } else {
                        Toast.makeText(this@MainActivity, failMsg, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun postToPi(path: String, body: String? = null): Int {
        val profile = getActiveProfile()
            ?: throw Exception("No server configured")
        return requestFromPi(profile, "POST", path, body).first
    }

    /** Returns HTTP status and response body (only read for /display). Tries local IP, then Tailscale. */
    private fun requestFromPi(
        profile: ServerProfile,
        method: String,
        path: String,
        body: String? = null
    ): Pair<Int, String> {
        fun attempt(ip: String, port: Int, timeoutMs: Int): Pair<Int, String> {
            if (ip.isBlank()) throw Exception("No IP configured")
            val base = "http://$ip:$port"
            val connection = (URL("$base$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = 5000
                requestMethod = method
                if (method == "POST") {
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
            }
            try {
                if (body != null) {
                    OutputStreamWriter(connection.outputStream).use { writer ->
                        writer.write(body)
                        writer.flush()
                    }
                }
                val code = connection.responseCode
                // Only /display replies matter; a failed body read must not cause a note to be re-sent
                val response = if (code == 200 && path.startsWith("/display")) {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } else ""
                return code to response
            } finally {
                connection.disconnect()
            }
        }

        return try {
            attempt(profile.localIp, profile.port, LOCAL_TIMEOUT_MS)
        } catch (_: Exception) {
            attempt(profile.tailscaleIp, profile.port, 5000)
        }
    }

    private fun sendLineBreak() {
        val json = JSONObject().apply {
            put("timestamp", System.currentTimeMillis())
            put("linebreak", true)
            put("strokes", JSONArray())
            put("width", 0)
            put("height", 0)
        }
        piRequest("/receive_note", json.toString(), "New line!", "Failed")
    }

    private fun clearPiScreen() {
        AlertDialog.Builder(this)
            .setTitle("Clear Pi screen?")
            .setMessage("This will remove all notes from the Pi display.")
            .setPositiveButton("Clear") { _, _ ->
                piRequest("/clear_notes", successMsg = "Pi screen cleared!", failMsg = "Failed to clear Pi screen")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sendNoteToRpi() {
        val strokes = drawingView.getStrokes()
        if (strokes.isEmpty()) return

        // Server drops strokes beyond its per-note cap without any error — refuse here
        // so the user knows instead of losing ink invisibly.
        if (strokes.size > MAX_STROKES_PER_NOTE) {
            AlertDialog.Builder(this)
                .setTitle("Note too complex")
                .setMessage(
                    "The Pi stores up to $MAX_STROKES_PER_NOTE strokes per note.\n" +
                    "Lift the pen less often, or send this one in parts."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }

        // Single-pass bounding box
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (stroke in strokes) {
            for (point in stroke) {
                if (point.x < minX) minX = point.x
                if (point.y < minY) minY = point.y
                if (point.x > maxX) maxX = point.x
                if (point.y > maxY) maxY = point.y
            }
        }

        val strokesArray = JSONArray()
        strokes.forEach { stroke ->
            val pointsArray = JSONArray()
            downsampleStroke(stroke, MAX_POINTS_PER_STROKE).forEach { point ->
                pointsArray.put(JSONObject().apply {
                    put("x", point.x - minX)
                    put("y", point.y - minY)
                })
            }
            strokesArray.put(JSONObject().apply { put("points", pointsArray) })
        }

        val json = JSONObject().apply {
            put("timestamp", System.currentTimeMillis())
            put("strokes", strokesArray)
            put("width", maxX - minX)
            put("height", maxY - minY)
        }

        piRequest("/receive_note", json.toString(), "Note sent!", "Failed to send note") {
            drawingView.clear()
        }
    }

    /**
     * Stride-sample a stroke down to maxPoints (first and last point always kept) so it
     * fits the Pi's per-stroke cap — past that cap the server amputates the stroke tail
     * mid-array while still replying HTTP 200. Decimation is invisible at note scale;
     * the bounding box below is computed from the full stroke, so normalized coordinates
     * stay non-negative regardless of which points survive sampling.
     */
    private fun downsampleStroke(stroke: List<PointF>, maxPoints: Int): List<PointF> {
        if (stroke.size <= maxPoints) return stroke
        val step = (stroke.size - 1).toDouble() / (maxPoints - 1)
        val out = ArrayList<PointF>(maxPoints)
        for (i in 0 until maxPoints) {
            out.add(PointF(stroke[Math.round(i * step).toInt()]))
        }
        out[out.size - 1] = PointF(stroke[stroke.size - 1])  // exact endpoint, FP-rounding insurance
        return out
    }
}

class DrawingView(context: Context) : View(context) {
    private val paint = Paint().apply {
        color = Color.BLACK
        strokeWidth = 5f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val path = Path()
    private val strokes = mutableListOf<MutableList<PointF>>()
    private var currentStroke = mutableListOf<PointF>()
    private var spenOnly = false

    fun updateSettings(spenOnly: Boolean) {
        this.spenOnly = spenOnly
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (spenOnly && event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) {
            return false
        }

        val x = event.x
        val y = event.y

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                currentStroke = mutableListOf()
                currentStroke.add(PointF(x, y))
                path.moveTo(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                currentStroke.add(PointF(x, y))
                path.lineTo(x, y)
            }
            MotionEvent.ACTION_UP -> {
                currentStroke.add(PointF(x, y))
                // Single tap has no MOVE events, so path has only a moveTo — offset
                // slightly so the round cap renders as a visible dot
                if (currentStroke.size == 1) path.lineTo(x + 0.1f, y) else path.lineTo(x, y)
                strokes.add(currentStroke)
                performClick()
            }
        }

        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(path, paint)
    }

    fun clear() {
        path.reset()
        strokes.clear()
        currentStroke.clear()
        invalidate()
    }

    fun getStrokes(): List<List<PointF>> = strokes.map { it.toList() }
}
