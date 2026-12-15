package com.khpal.transporttester

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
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
    private val updateListeners = mutableListOf<LocationListener>()
    private var runId = 0
    private var startedAt = 0L
    private var consumerObserved = false
    private var frameworkObserved = false
    private var fusedObserved = false
    private var fusedUpdateCallback: LocationCallback? = null
    private var consumerDetails = "Not selected."
    private var frameworkDetails = "Not selected."
    private var fusedDetails = "Not selected."
    private var systemDetails = "Not selected."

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
        root.addView(label("Select one or more checkpoints. Only the corresponding supported location request routes will be started.", 14f))
        root.addView(actionButton("Choose Diagnostic Checkpoints") { chooseCheckpoints() })
        root.addView(actionButton("Start Location Test") { requestAndStart() })
        root.addView(label("Location results", 19f, true))
        results = label("", 14f)
        root.addView(results)
        root.addView(label("Selected transport checkpoints", 19f, true))
        checkpoints = label("", 14f)
        root.addView(checkpoints)
        root.addView(label(
            "Android limitation: APP_FRAMEWORK_CALLBACK and SYSTEM_SERVER_TRANSPORT are stages of the same public LocationManager update route. Selecting either starts that route once. Android does not expose a public API to invoke or independently verify its private system-server event.",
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
        val checked = BooleanArray(checkpointOptions.size) { checkpointOptions[it].id in selectedCheckpoints }
        AlertDialog.Builder(this)
            .setTitle("Select diagnostic checkpoints")
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                val id = checkpointOptions[index].id
                if (isChecked) selectedCheckpoints.add(id) else selectedCheckpoints.remove(id)
            }
            .setPositiveButton("Save selection") { _, _ ->
                refreshCheckpoints()
                if (selectedCheckpoints.isEmpty()) checkpoints.text = "No checkpoints selected. Select at least one before starting."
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
        if (selectedCheckpoints.isEmpty()) {
            AlertDialog.Builder(this).setMessage("Select at least one checkpoint before starting.")
                .setPositiveButton("OK", null).show()
            return
        }
        if (hasLocationPermission()) startSelectedRequests()
        else requestPermissions(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 40
        )
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 40) {
            if (grants.any { it == PackageManager.PERMISSION_GRANTED }) startSelectedRequests()
            else {
                consumerDetails = "Not started: location permission denied."
                frameworkDetails = "Not started: location permission denied."
                fusedDetails = "Not started: location permission denied."
                systemDetails = "Not started: location permission denied."
                renderResults()
                refreshCheckpoints()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startSelectedRequests() {
        cancelOutstanding()
        val id = ++runId
        startedAt = System.currentTimeMillis()
        consumerObserved = false
        frameworkObserved = false
        fusedObserved = false
        consumerDetails = if ("consumer" in selectedCheckpoints) "Starting Android getCurrentLocation…" else "Not selected — no request started."
        frameworkDetails = if ("framework" in selectedCheckpoints) "Starting Android requestLocationUpdates…" else "Not selected — no request started."
        fusedDetails = if ("fused" in selectedCheckpoints) "Starting Google Fused getCurrentLocation…" else "Not selected — no request started."
        systemDetails = if ("system" in selectedCheckpoints) "Submitting through Android LocationManager service route…" else "Not selected — no request started."
        renderResults()
        refreshCheckpoints()

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { locationManager.isProviderEnabled(it) }.getOrDefault(false) }

        // GET_CURRENT_LOCATION_CONSUMER uses the one-shot Android current-location API.
        if ("consumer" in selectedCheckpoints) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
                consumerDetails = "Unavailable: getCurrentLocation requires Android 11 or newer."
            } else if (providers.isEmpty()) {
                consumerDetails = "No enabled Android GPS or Network provider."
            } else providers.forEach { provider ->
                val signal = CancellationSignal()
                nativeCancellations.add(signal)
                try {
                    locationManager.getCurrentLocation(provider, signal, mainExecutor) { location ->
                        if (id != runId) return@getCurrentLocation
                        consumerObserved = true
                        consumerDetails = if (location == null) "$provider returned no location."
                        else "$provider result:\n${formatLocation(location)}" + responseTiming()
                        renderResults()
                        refreshCheckpoints()
                    }
                } catch (error: Exception) {
                    consumerDetails += "\n$provider failed: ${error.javaClass.simpleName}: ${error.message}"
                    renderResults()
                }
            }
        }

        // These two internal checkpoints share the same public Android update request.
        // Do not submit duplicate requests when both checkboxes are selected.
        if ("framework" in selectedCheckpoints || "system" in selectedCheckpoints) {
            if (providers.isEmpty()) {
                if ("framework" in selectedCheckpoints) frameworkDetails = "No enabled Android GPS or Network provider."
                if ("system" in selectedCheckpoints) systemDetails = "No enabled Android GPS or Network provider; request not submitted."
            } else providers.forEach { provider ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (id != runId) return
                        frameworkObserved = true
                        val detail = "$provider update:\n${formatLocation(location)}" + responseTiming()
                        if ("framework" in selectedCheckpoints) frameworkDetails = detail
                        if ("system" in selectedCheckpoints) {
                            systemDetails = "Location returned through the Android LocationManager service request. The private system-server event is not directly observable.\n\n$detail"
                        }
                        renderResults()
                        refreshCheckpoints()
                    }
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                    @Suppress("DEPRECATION")
                    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
                }
                updateListeners.add(listener)
                try {
                    locationManager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
                } catch (error: Exception) {
                    val failure = "$provider update request failed: ${error.javaClass.simpleName}: ${error.message}"
                    if ("framework" in selectedCheckpoints) frameworkDetails = failure
                    if ("system" in selectedCheckpoints) systemDetails = failure
                    renderResults()
                }
            }
        }

        // FUSED_LOCATION_RESULT_ACCESSED uses Google's independent Fused update API.
        if ("fused" in selectedCheckpoints) {
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
                .setMinUpdateIntervalMillis(500L)
                .build()
            val callback = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    if (id != runId) return
                    val location = result.lastLocation ?: return
                    fusedObserved = true
                    fusedDetails = "Fused update result:\n${formatLocation(location)}" + responseTiming()
                    renderResults()
                    refreshCheckpoints()
                }
            }
            fusedUpdateCallback = callback
            try {
                LocationServices.getFusedLocationProviderClient(this)
                    .requestLocationUpdates(request, callback, Looper.getMainLooper())
                    .addOnFailureListener { error ->
                        if (id != runId) return@addOnFailureListener
                        fusedDetails = "Fused update request failed: ${error.javaClass.simpleName}: ${error.message}" + responseTiming()
                        renderResults()
                    }
            } catch (error: Exception) {
                fusedDetails = "Could not start Fused update request: ${error.javaClass.simpleName}: ${error.message}"
                renderResults()
            }
        }

        handler.postDelayed({
            if (id != runId) return@postDelayed
            if ("consumer" in selectedCheckpoints && !consumerObserved && consumerDetails.startsWith("Starting")) {
                consumerDetails = "Timed out: no Android getCurrentLocation result within 18 seconds."
            }
            if (("framework" in selectedCheckpoints || "system" in selectedCheckpoints) && !frameworkObserved) {
                if ("framework" in selectedCheckpoints && frameworkDetails.startsWith("Starting")) {
                    frameworkDetails = "Timed out: no LocationManager callback within 18 seconds."
                }
                if ("system" in selectedCheckpoints && systemDetails.startsWith("Submitting")) {
                    systemDetails = "No location update arrived within 18 seconds. The private system-server event cannot be independently verified."
                }
            }
            if ("fused" in selectedCheckpoints && !fusedObserved && fusedDetails.startsWith("Starting")) {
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
        val sections = mutableListOf<String>()
        if ("consumer" in selectedCheckpoints) sections += "GET_CURRENT_LOCATION_CONSUMER (Android getCurrentLocation)\n$consumerDetails"
        if ("framework" in selectedCheckpoints) sections += "APP_FRAMEWORK_CALLBACK (Android requestLocationUpdates)\n$frameworkDetails"
        if ("fused" in selectedCheckpoints) sections += "FUSED_LOCATION_RESULT_ACCESSED (Google Fused requestLocationUpdates)\n$fusedDetails"
        if ("system" in selectedCheckpoints) sections += "SYSTEM_SERVER_TRANSPORT (Android service request route)\n$systemDetails"
        results.text = sections.joinToString("\n\n")
    }

    private fun refreshCheckpoints() {
        if (selectedCheckpoints.isEmpty()) {
            checkpoints.text = "No transport checkpoints selected."
            return
        }
        val status = mapOf(
            "consumer" to if (consumerObserved) "Android getCurrentLocation result received." else consumerDetails,
            "framework" to if (frameworkObserved) "Android LocationManager update callback received." else frameworkDetails,
            "fused" to if (fusedObserved) "Google Fused location update received." else fusedDetails,
            "system" to if (frameworkObserved) "Android LocationManager service request returned a location; private system-server event is not directly observable." else systemDetails
        )
        checkpoints.text = checkpointOptions.filter { it.id in selectedCheckpoints }
            .joinToString("\n\n") { "${it.title}\n${status.getValue(it.id)}" }
    }

    private fun cancelOutstanding() {
        handler.removeCallbacksAndMessages(null)
        nativeCancellations.forEach { runCatching { it.cancel() } }
        nativeCancellations.clear()
        updateListeners.forEach { listener -> runCatching { locationManager.removeUpdates(listener) } }
        updateListeners.clear()
        fusedUpdateCallback?.let { callback ->
            runCatching { LocationServices.getFusedLocationProviderClient(this).removeLocationUpdates(callback) }
        }
        fusedUpdateCallback = null
    }

    private fun clearResults() {
        runId++
        cancelOutstanding()
        consumerObserved = false
        frameworkObserved = false
        fusedObserved = false
        consumerDetails = "Not selected."
        frameworkDetails = "Not selected."
        fusedDetails = "Not selected."
        systemDetails = "Not selected."
        renderResults()
        refreshCheckpoints()
    }

    override fun onDestroy() {
        runId++
        cancelOutstanding()
        super.onDestroy()
    }
}
