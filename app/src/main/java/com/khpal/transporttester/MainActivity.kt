package com.khpal.transporttester

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var lm: LocationManager
    private lateinit var results: TextView
    private lateinit var checkpoints: TextView
    private data class Option(val id: String, val title: String)
    private val options = listOf(
        Option("gps_current", "Android GPS — getCurrentLocation"),
        Option("network_current", "Android Network — getCurrentLocation"),
        Option("fused_current", "Google Fused — getCurrentLocation"),
        Option("gps_updates", "Android GPS — requestLocationUpdates"),
        Option("network_updates", "Android Network — requestLocationUpdates"),
        Option("fused_updates", "Google Fused — requestLocationUpdates")
    )
    private val selected = linkedSetOf("gps_current", "network_current", "fused_current")
    private val output = linkedMapOf<String, String>()
    private val nativeCancels = mutableMapOf<String, CancellationSignal>()
    private val nativeListeners = mutableMapOf<String, LocationListener>()
    private val fusedCancels = mutableMapOf<String, CancellationTokenSource>()
    private val fusedCallbacks = mutableMapOf<String, LocationCallback>()
    private val handler = Handler(Looper.getMainLooper())
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private var run = 0
    private var started = 0L
    private var nativeCallbackSeen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 20, 24, 24)
        }
        val scroll = ScrollView(this)
        scroll.addView(root)
        root.addView(label("Transport Source Tester", 24f, true))
        root.addView(label("Choose one or more real Android location request methods.", 14f))
        root.addView(button("Choose Location Transports") { chooseTransports() })
        results = label("No test run yet.", 14f)
        root.addView(results)
        root.addView(label("Diagnostic checkpoints", 19f, true))
        checkpoints = label("", 14f)
        root.addView(checkpoints)
        root.addView(label(
            "These are internal observation points, not selectable transports. This app cannot inspect private Android system-server hooks. A successful location result does not prove those internal events occurred.",
            13f
        ))
        root.addView(button("Clear Results") { clearResults() })
        setContentView(scroll)
        refreshCheckpoints()
    }

    private fun label(value: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 8, 0, 8)
    }

    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun chooseTransports() {
        val labels = options.map { it.title }.toTypedArray()
        val checked = BooleanArray(options.size) { options[it].id in selected }
        AlertDialog.Builder(this)
            .setTitle("Select location transports")
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                if (isChecked) selected.add(options[index].id) else selected.remove(options[index].id)
            }
            .setPositiveButton("Start selected tests") { _, _ ->
                if (selected.isEmpty()) {
                    results.text = "Select at least one transport to start."
                } else if (hasPermission()) {
                    startTests()
                } else {
                    requestPermissions(arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ), 40)
                }
            }
            .setNeutralButton("Select all") { _, _ ->
                selected.clear()
                selected.addAll(options.map { it.id })
                chooseTransports()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hasPermission() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 40) results.text =
            if (grants.any { it == PackageManager.PERMISSION_GRANTED })
                "Permission granted. Tap Choose Location Transports and start the tests again."
            else "Location permission denied. Allow location access in Android settings."
    }

    @SuppressLint("MissingPermission")
    private fun startTests() {
        cancelAll()
        val id = ++run
        started = System.currentTimeMillis()
        nativeCallbackSeen = false
        output.clear()
        options.filter { it.id in selected }.forEach { output[it.id] = "Waiting for result…" }
        render()
        options.filter { it.id in selected }.forEach { option ->
            when (option.id) {
                "gps_current" -> currentLocation(id, option, LocationManager.GPS_PROVIDER)
                "network_current" -> currentLocation(id, option, LocationManager.NETWORK_PROVIDER)
                "fused_current" -> fusedCurrent(id, option)
                "gps_updates" -> locationUpdates(id, option, LocationManager.GPS_PROVIDER)
                "network_updates" -> locationUpdates(id, option, LocationManager.NETWORK_PROVIDER)
                "fused_updates" -> fusedUpdates(id, option)
            }
        }
        handler.postDelayed({ timeout(id) }, 18_000)
    }

    private fun providerEnabled(provider: String) =
        runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun currentLocation(id: Int, option: Option, provider: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            complete(id, option, "Unavailable: this method requires Android 11 or newer.")
            return
        }
        if (!providerEnabled(provider)) {
            complete(id, option, "Unavailable: " + provider + " provider is disabled.")
            return
        }
        val signal = CancellationSignal()
        nativeCancels[option.id] = signal
        try {
            lm.getCurrentLocation(provider, signal, mainExecutor) { location ->
                if (id != run) return@getCurrentLocation
                nativeCancels.remove(option.id)
                nativeCallbackSeen = true
                complete(id, option, location?.let { formatLocation(it) } ?: "Callback received, but no location was returned.")
                refreshCheckpoints()
            }
        } catch (e: Exception) {
            nativeCancels.remove(option.id)
            complete(id, option, errorText("Request failed", e))
        }
    }

    @SuppressLint("MissingPermission")
    private fun locationUpdates(id: Int, option: Option, provider: String) {
        if (!providerEnabled(provider)) {
            complete(id, option, "Unavailable: " + provider + " provider is disabled.")
            return
        }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (id != run) return
                nativeCallbackSeen = true
                nativeListeners.remove(option.id)
                runCatching { lm.removeUpdates(this) }
                complete(id, option, formatLocation(location))
                refreshCheckpoints()
            }

            @Suppress("DEPRECATION")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

            override fun onProviderEnabled(provider: String) {}

            override fun onProviderDisabled(provider: String) {}
        }
        nativeListeners[option.id] = listener
        try {
            lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
        } catch (e: Exception) {
            nativeListeners.remove(option.id)
            complete(id, option, errorText("Could not start updates", e))
        }
    }

    @SuppressLint("MissingPermission")
    private fun fusedCurrent(id: Int, option: Option) {
        val cancellation = CancellationTokenSource()
        fusedCancels[option.id] = cancellation
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setDurationMillis(15_000)
            .build()
        try {
            LocationServices.getFusedLocationProviderClient(this)
                .getCurrentLocation(request, cancellation.token)
                .addOnSuccessListener { location ->
                    if (id != run) return@addOnSuccessListener
                    fusedCancels.remove(option.id)
                    complete(id, option, location?.let { formatLocation(it) } ?: "Fused API returned no location.")
                }
                .addOnFailureListener { e ->
                    if (id != run) return@addOnFailureListener
                    fusedCancels.remove(option.id)
                    complete(id, option, errorText("Fused request failed", e))
                }
        } catch (e: Exception) {
            fusedCancels.remove(option.id)
            complete(id, option, errorText("Could not start Fused request", e))
        }
    }

    @SuppressLint("MissingPermission")
    private fun fusedUpdates(id: Int, option: Option) {
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                if (id != run) return
                fusedCallbacks.remove(option.id)
                LocationServices.getFusedLocationProviderClient(this@MainActivity).removeLocationUpdates(this)
                complete(id, option, result.lastLocation?.let { formatLocation(it) } ?: "Fused callback contained no location.")
            }
        }
        fusedCallbacks[option.id] = callback
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        try {
            LocationServices.getFusedLocationProviderClient(this)
                .requestLocationUpdates(request, callback, Looper.getMainLooper())
                .addOnFailureListener { e ->
                    if (id != run) return@addOnFailureListener
                    fusedCallbacks.remove(option.id)
                    complete(id, option, errorText("Fused updates failed", e))
                }
        } catch (e: Exception) {
            fusedCallbacks.remove(option.id)
            complete(id, option, errorText("Could not start Fused updates", e))
        }
    }

    private fun complete(id: Int, option: Option, detail: String) {
        if (id != run) return
        val elapsed = System.currentTimeMillis() - started
        output[option.id] = detail + "\nResponse time: " + elapsed + " ms\nCallback time: " + now()
        render()
        if (output.values.none { it == "Waiting for result…" }) handler.removeCallbacksAndMessages(null)
    }

    private fun timeout(id: Int) {
        if (id != run) return
        output.replaceAll { _, value ->
            if (value == "Waiting for result…") "Timed out: no location callback within 18 seconds." else value
        }
        render()
        stopOutstanding()
    }

    private fun render() {
        results.text = options.filter { it.id in output }.joinToString("\n\n") {
            it.title + "\n" + output[it.id]
        }.ifBlank { "No test run yet." }
    }

    private fun formatLocation(location: Location): String {
        val accuracy = if (location.hasAccuracy()) location.accuracy.toString() + " m" else "not supplied"
        val altitude = if (location.hasAltitude()) location.altitude.toString() + " m" else "not supplied"
        val speed = if (location.hasSpeed()) location.speed.toString() + " m/s" else "not supplied"
        val bearing = if (location.hasBearing()) location.bearing.toString() + "°" else "not supplied"
        return "Provider: " + (location.provider ?: "not supplied") +
            "\nLatitude: " + location.latitude + "\nLongitude: " + location.longitude +
            "\nAccuracy: " + accuracy + "\nAltitude: " + altitude +
            "\nSpeed: " + speed + "\nBearing: " + bearing +
            "\nLocation timestamp: " + dateFormat.format(Date(location.time)) +
            "\nElapsed realtime: " + location.elapsedRealtimeNanos + " ns"
    }

    private fun errorText(prefix: String, e: Exception) =
        prefix + ": " + e.javaClass.simpleName + ": " + (e.message ?: "no additional details")

    private fun now() = dateFormat.format(Date())

    private fun refreshCheckpoints() {
        checkpoints.text =
            "1. GET_CURRENT_LOCATION_CONSUMER\nUnavailable — private Android implementation event; not instrumented here.\n\n" +
            "2. APP_FRAMEWORK_CALLBACK\n" +
            (if (nativeCallbackSeen) "Observed — this app received a LocationManager callback." else "Not observed — no LocationManager callback recorded yet.") +
            "\n\n3. FUSED_LOCATION_RESULT_ACCESSED\nFused API results appear above when selected; this does not inspect KHPAL's internal hook.\n\n" +
            "4. SYSTEM_SERVER_TRANSPORT\nUnavailable — private system-server event; not instrumented here."
    }

    private fun stopOutstanding() {
        nativeCancels.values.forEach { runCatching { it.cancel() } }
        nativeCancels.clear()
        nativeListeners.values.forEach { runCatching { lm.removeUpdates(it) } }
        nativeListeners.clear()
        fusedCancels.values.forEach { runCatching { it.cancel() } }
        fusedCancels.clear()
        fusedCallbacks.values.forEach {
            runCatching { LocationServices.getFusedLocationProviderClient(this).removeLocationUpdates(it) }
        }
        fusedCallbacks.clear()
    }

    private fun cancelAll() {
        run++
        handler.removeCallbacksAndMessages(null)
        stopOutstanding()
    }

    private fun clearResults() {
        cancelAll()
        output.clear()
        nativeCallbackSeen = false
        results.text = "No test run yet."
        refreshCheckpoints()
    }

    override fun onDestroy() {
        cancelAll()
        super.onDestroy()
    }
}