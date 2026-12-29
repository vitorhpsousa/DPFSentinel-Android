package io.github.vitorhpsousa.dpfsentinel.car

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.vitorhpsousa.dpfsentinel.AutoStart
import io.github.vitorhpsousa.dpfsentinel.LiveState
import io.github.vitorhpsousa.dpfsentinel.LoggerService
import io.github.vitorhpsousa.dpfsentinel.Prefs
import io.github.vitorhpsousa.dpfsentinel.R
import io.github.vitorhpsousa.dpfsentinel.Snapshot
import io.github.vitorhpsousa.dpfsentinel.core.Messages
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

// The Android Auto screen: soot, next regen, temperatures and battery as a grid of tiles.
// Hosts limit how often a template may change, so it is re-sent at most every 2 s and only
// when the text on it changed.
class LiveScreen(carContext: CarContext) : Screen(carContext) {
    private var snap: Snapshot = LiveState.state.value
    private var lastKey = ""
    private var lastAlert = snap.lastAlert
    private val prefs = Prefs(carContext)
    private val openedAt = System.currentTimeMillis()

    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val s = LiveState.state.value
                    // Start/finish/interrupted only; the 30 s "still running" ticks just update the pane.
                    if (s.lastAlert.isNotEmpty() && s.lastAlert != lastAlert) {
                        CarToast.makeText(carContext, s.lastAlert.substringBefore('\n'), CarToast.LENGTH_LONG).show()
                    }
                    lastAlert = s.lastAlert
                    val key = rows(s).joinToString("|") { it.first + "/" + it.second } + s.running + s.sootZone + statusLine(s)
                    if (key != lastKey) {
                        lastKey = key
                        snap = s
                        invalidate()
                    }
                    delay(REFRESH_MS)
                }
            }
        }
    }

    /** [quiet] is the automatic start when the screen opens; a failure then shows as a row on the pane. */
    fun startLogging(quiet: Boolean = false) {
        if (quiet) {
            AutoStart.request(carContext, "Android Auto")
            return
        }
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(carContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            CarToast.makeText(carContext, "Open DPF Sentinel on the phone once to allow Bluetooth", CarToast.LENGTH_LONG).show()
            return
        }
        try {
            LoggerService.start(carContext)
        } catch (e: Exception) {
            // Android may refuse to start a foreground service from the car screen alone.
            CarToast.makeText(carContext, "Start logging from the phone app", CarToast.LENGTH_LONG).show()
        }
    }

    private fun n(v: Double, d: Int) = if (v.isNaN()) "--" else String.format(Locale.US, "%.${d}f", v)

    /** (label, value) per grid tile, most important first. */
    private fun rows(s: Snapshot): List<Pair<String, String>> {
        // Same rule as the phone: not live = the last reading, said so, without the coloured dot.
        val old = isOld(s)
        val r = if (old) s.lastRow else s.row
        val u = prefs.units
        val soot = r?.soot ?: Double.NaN
        val zoneWord = when (s.sootZone) { 2 -> "HIGH"; 1 -> "rising"; else -> "OK" }
        val out = ArrayList<Pair<String, String>>()
        out += Pair(if (soot.isNaN()) "Soot" else "Soot · $zoneWord", if (soot.isNaN()) "--" else "${n(soot, 1)} g")
        if (s.regenPaused) {
            out += Pair("Regen", "On hold")
        } else if (s.regenActive) {
            val mins = if (s.regenStartedAtMs > 0) (SystemClock.elapsedRealtime() - s.regenStartedAtMs) / 60000 else 0
            out += Pair("Regen running", "$mins min")
        } else {
            out += Pair("Next regen", s.estimate)
        }
        out += Pair("EGT", u.temp(r?.egt ?: Double.NaN))
        out += Pair("DPF ΔP", "${n(r?.diffPressure ?: Double.NaN, 0)} hPa")
        out += Pair("Coolant", u.temp(r?.coolant ?: Double.NaN))
        out += Pair("Intercooler", u.temp(r?.intercooler ?: Double.NaN))
        out += Pair("Since regen", u.distance(r?.sinceRegen ?: Double.NaN))
        out += Pair("Battery", "${n(r?.batteryV ?: Double.NaN, 1)} V")
        return out
    }

    /** One line under the title: why nothing is live, else the logger's status. */
    private fun statusLine(s: Snapshot): String {
        val autoFailed = !s.running && prefs.autoLastTime >= openedAt && !prefs.autoLastResult.startsWith("ok")
        if (autoFailed) return "Logging didn't start. Tap Start logging."
        if (isOld(s)) return "Last reading, " + java.text.SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(java.util.Date(s.lastRowAtMs))
        return s.status
    }

    private fun isOld(s: Snapshot) = (s.row == null || s.stale) && s.lastRow != null && s.lastRowAtMs > 0

    private fun zoneColor(z: Int): CarColor = when (z) { 2 -> CarColor.RED; 1 -> CarColor.YELLOW; else -> CarColor.GREEN }

    override fun onGetTemplate(): Template {
        val s = snap
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_GRID)
        }.getOrDefault(6)

        val list = ItemList.Builder()
        rows(s).take(limit.coerceAtLeast(1)).forEach { (label, value) ->
            val dot = label.startsWith("Soot") && !isOld(s) && s.row != null && !s.row.soot.isNaN()
            val icon = CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_dot))
                .setTint(if (dot) zoneColor(s.sootZone) else CarColor.DEFAULT).build()
            list.addItem(
                GridItem.Builder().setTitle(value).setText(label).setImage(icon, GridItem.IMAGE_TYPE_ICON).build(),
            )
        }
        val action = if (s.running) {
            Action.Builder().setTitle("Stop").setOnClickListener { LoggerService.stop(carContext) }.build()
        } else {
            Action.Builder().setTitle("Start").setBackgroundColor(CarColor.GREEN).setOnClickListener { startLogging() }.build()
        }
        return GridTemplate.Builder()
            .setSingleList(list.build())
            .setHeaderAction(Action.APP_ICON)
            .setTitle(statusLine(s).take(40))
            .setActionStrip(ActionStrip.Builder().addAction(action).build())
            .build()
    }

    companion object {
        private const val REFRESH_MS = 2000L
    }
}
