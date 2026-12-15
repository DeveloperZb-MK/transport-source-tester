package com.khpal.transporttester

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.location.Location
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
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var locationManager: LocationManager
    private lateinit var results: TextView
    private lateinit var checkpoints: TextView

    private data class Checkpoint(val id: String, val title: String)
    private val checkpointOptions = listOf(
        Checkpoint("consumer", "GET_CURRENT_LOCATION_CONSUMER"),
        Checkpoint("framework", "APP_FRAMEWORK_CALLBACK"),
        Checkpoint("fused", "FUSED_LOCATION_RESULT_ACCESSED"),
        Checkpoint("system", "SYSTEM_SERVER_TRANSPORT")
    )
    private val selectedCheckpoints = linkedSetOf("consumer", "framework", "fused", "system")

    private val handler = Handler(Looper.getMainLooper())
    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val nativeCancellations = mutableListOf<CancellationSignal>()
    private var fusedCancellation: CancellationTokenSource? = null
    private var runId = 0
    private var startedAt = 0L
    private var nativeCallbacks = 0
    private var nativeExpected = 0
    private var nativeObserved = false
    private var fusedResultObserved = false
    private var androidDetails = "No test run yet."
    private var fusedDetails = "No test run yet."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 20, 24, 24)
        }
        val scroll = ScrollView(this)
        scroll.addView(root)
        root.addView(label("Transport Source Tester", 24f, true))
        root.addView(label("Run one normal location test and choose which diagnostic checkpoints to observe.", 14f))
        root.addView(actionButton("Choose Diagnostic Checkpoints") { chooseCheckpoints() })
        root.addView(actionButton("Start Location Test") { requestAndStart() })
        root.addView(label("Location results", 19f, true))
        results = label("", 14f)
        root.addView(results)
        root.addView(label("Selected diagnostic checkpoints", 19f, true))
        checkpoints = label("", 14f)
        root.addView(checkpoints)
        root.addView(label(
            "Important: the four selections are observation checkpoints, not separate location requests. " +
                "This app can observe its own Android framework callback and Google Fused result. " +
                "It cannot directly inspect private Android consumer internals or system-server transport events.",
            13f
        ))
        root.addView(actionButton("Clear Results") { clearResults() })
        setContentView(scroll)
        renderResults()
        refreshCheckpoints()
    }

    private fun label(value: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 8, 0, 8)
    }

    private fun actionButton(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun chooseCheckpoints() {
        val labels = checkpointOptions.map { it.title }.toTypedArray()
        val checked = BooleanArray(checkpointOptions.size) {
            checkpointOptions[it].id in selectedCheckpoints
        }
        AlertDialog.Builder(this)
            .setTitle("Select diagnostic checkpoints")
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                val id = checkpointOptions[index].id
                if (isChecked) selectedCheckpoints.add(id) else selectedCheckpoints.remove(id)
            }
            .setPositiveButton("Save selection") { _, _ ->
                refreshCheckpoints()
                if (selectedCheckpoints.isEmpty()) {
                    checkpoints.text = "No checkpoints selected. Choose at least one to display observations."
                }
            }
            .setNeutralButton("Select all") { _, _ ->
                selectedCheckpoints.clear()
                selectedCheckpoints.addAll(checkpointOptions.map { it.id })
                refreshCheckpoints()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hasLocationPermission() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun requestAndStart() {
        if (hasLocationPermission()) {
            startNormalLocationTest()
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                40
            )
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 40) {
            if (grants.any { it == PackageManager.PERMISSION_GRANTED }) {
                startNormalLocationTest()
            } else {
                androidDetails = "Location permission denied. Allow location access in Android settings."
                fusedDetails = "Not started because location permission was denied."
                renderResults()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNormalLocationTest() {
        cancelOutstanding()
        val id = ++runId
        startedAt = System.currentTimeMillis()
        nativeCallbacks = 0
        nativeExpected = 0
        nativeObserved = false
        fusedResultObserved = false
        androidDetails = "Checking enabled Android GPS and Network providers…"
        fusedDetails = "Requesting current location from Google Fused…"
        renderResults()
        refreshCheckpoints()

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { locationManager.isProviderEnabled(it) }.getOrDefault(false) }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            androidDetails = "Unavailable: LocationManager.getCurrentLocation requires Android 11 or newer."
        } else if (providers.isEmpty()) {
            androidDetails = "No enabled GPS or Network provider. Check Android Location settings."
        } else {
            nativeExpected = providers.size
            androidDetails = "Requesting from: ${providers.joinToString()}…"
            providers.forEach { provider ->
                val cancellation = CancellationSignal()
                nativeCancellations.add(cancellation)
                try {
                    locationManager.getCurrentLocation(provider, cancellation, mainExecutor) { location ->
                        if (id != runId) return@getCurrentLocation
                        nativeCallbacks++
                        nativeObserved = true
                        val detail = if (location == null) {
                            "$provider callback received, but no location was returned."
                        } else {
                            "$provider result:\n${formatLocation(location)}"
                        }
                        androidDetails = detail + responseTiming()
                        renderResults()
                        refreshCheckpoints()
                    }
                } catch (error: Exception) {
                    nativeCallbacks++
                    androidDetails += "\n$provider request failed: ${error.javaClass.simpleName}: ${error.message}"
                    renderResults()
                }
            }
        }

        val cancellation = CancellationTokenSource()
        fusedCancellation = cancellation
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setDurationMillis(15_000)
            .build()
        try {
            LocationServices.getFusedLocationProviderClient(this)
                .getCurrentLocation(request, cancellation.token)
                .addOnSuccessListener { location ->
                    if (id != runId) return@addOnSuccessListener
                    fusedResultObserved = true
                    fusedDetails = if (location == null) {
                        "Fused API result received, but no location was returned."
                    } else {
                        "Fused API result:\n${formatLocation(location)}"
                    } + responseTiming()
                    renderResults()
                    refreshCheckpoints()
                }
                .addOnFailureListener { error ->
                    if (id != runId) return@addOnFailureListener
                    fusedDetails = "Fused request failed: ${error.javaClass.simpleName}: ${error.message}" + responseTiming()
                    renderResults()
                }
        } catch (error: Exception) {
            fusedDetails = "Could not start Fused request: ${error.javaClass.simpleName}: ${error.message}"
            renderResults()
        }

        handler.postDelayed({
            if (id != runId) return@postDelayed
            if (!nativeObserved && nativeExpected > 0) {
                androidDetails = "Timed out: no Android LocationManager callback within 18 seconds."
            }
            if (!fusedResultObserved && fusedDetails.startsWith("Requesting")) {
                fusedDetails = "Timed out: no Fused result within 18 seconds."
            }
            renderResults()
            refreshCheckpoints()
            cancelOutstanding()
        }, 18_000)
    }

    private fun responseTiming() =
        "\nResponse time: ${System.currentTimeMillis() - startedAt} ms\nCallback time: ${now()}"

    private fun formatLocation(location: Location): String {
        val accuracy = if (location.hasAccuracy()) "${location.accuracy} m" else "not supplied"
        val altitude = if (location.hasAltitude()) "${location.altitude} m" else "not supplied"
        val speed = if (location.hasSpeed()) "${location.speed} m/s" else "not supplied"
        val bearing = if (location.hasBearing()) "${location.bearing}°" else "not supplied"
        return "Provider: ${location.provider ?: "not supplied"}\n" +
            "Latitude: ${location.latitude}\nLongitude: ${location.longitude}\n" +
            "Accuracy: $accuracy\nAltitude: $altitude\nSpeed: $speed\nBearing: $bearing\n" +
            "Location timestamp: ${formatter.format(Date(location.time))}\n" +
            "Elapsed realtime: ${location.elapsedRealtimeNanos} ns"
    }

    private fun now() = formatter.format(Date())

    private fun renderResults() {
        results.text = "Android LocationManager (GPS + Network)\n$androidDetails\n\n" +
            "Google Fused Location\n$fusedDetails"
    }

    private fun refreshCheckpoints() {
        if (selectedCheckpoints.isEmpty()) {
            checkpoints.text = "No diagnostic checkpoints selected."
            return
        }
        val status = mapOf(
            "consumer" to "Unavailable — private Android implementation event; this app cannot inspect it.",
            "framework" to if (nativeObserved) {
                "Observed — this app received a LocationManager callback."
            } else {
                "Not observed yet — waiting for this app's LocationManager callback."
            },
            "fused" to if (fusedResultObserved) {
                "Observed — this app received the Google Fused API result. This does not inspect KHPAL's internal hook."
            } else {
                "Not observed yet — waiting for this app's Fused API result."
            },
            "system" to "Unavailable — private Android system-server event; this app cannot inspect it."
        )
        checkpoints.text = checkpointOptions
            .filter { it.id in selectedCheckpoints }
            .joinToString("\n\n") { "${it.title}\n${status.getValue(it.id)}" }
    }

    private fun cancelOutstanding() {
        handler.removeCallbacksAndMessages(null)
        nativeCancellations.forEach { runCatching { it.cancel() } }
        nativeCancellations.clear()
        fusedCancellation?.cancel()
        fusedCancellation = null
    }

    private fun clearResults() {
        runId++
        cancelOutstanding()
        nativeObserved = false
        fusedResultObserved = false
        nativeExpected = 0
        nativeCallbacks = 0
        androidDetails = "No test run yet."
        fusedDetails = "No test run yet."
        renderResults()
        refreshCheckpoints()
    }

    override fun onDestroy() {
        runId++
        cancelOutstanding()
        super.onDestroy()
    }
}
