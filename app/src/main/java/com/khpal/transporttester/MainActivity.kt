package com.khpal.transporttester

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
    private lateinit var androidResult: TextView
    private lateinit var fusedResult: TextView
    private lateinit var checkpoints: TextView
    private var nativeRun = 0
    private var fusedRun = 0
    private var nativeStarted = 0L
    private var nativeExpected = 0
    private var nativeReceived = 0
    private val nativeCancellations = mutableListOf<CancellationSignal>()
    private var fusedCancellation: CancellationTokenSource? = null
    private val handler = Handler(Looper.getMainLooper())
    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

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
        root.addView(label("Compare Android LocationManager with Google Fused Location.", 14f))
        root.addView(label("1. Android LocationManager", 19f, true))
        root.addView(actionButton("Test Android LocationManager") { runAndroidTest() })
        androidResult = label("No test run yet.", 14f)
        root.addView(androidResult)
        root.addView(label("2. Google Fused Location", 19f, true))
        root.addView(actionButton("Test Google Fused Location") { runFusedTest() })
        fusedResult = label("No test run yet.", 14f)
        root.addView(fusedResult)
        root.addView(label("3. Four diagnostic checkpoints", 19f, true))
        checkpoints = label("", 14f)
        root.addView(checkpoints)
        root.addView(label(
            "These checkpoint names describe internal KHPAL/Android observation points. " +
                "This app cannot inspect private Android system-server hooks. A successful location " +
                "result does not prove those internal checkpoints occurred. The app can observe its " +
                "own LocationManager callback; the Fused API result is reported separately.", 13f
        ))
        root.addView(actionButton("Clear Results") { clearResults() })
        setContentView(scroll)
        refreshCheckpoints(false)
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

    private fun permitted(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun withPermission(action: () -> Unit) {
        if (permitted()) action()
        else requestPermissions(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            40
        )
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 40) {
            val message = if (results.any { it == PackageManager.PERMISSION_GRANTED })
                "Permission granted. Tap the test button again."
            else "Location permission denied. Allow location access in Android settings."
            androidResult.text = message
            fusedResult.text = message
        }
    }

    private fun runAndroidTest() = withPermission { runAndroidTestGranted() }

    @SuppressLint("MissingPermission")
    private fun runAndroidTestGranted() {
        cancelNative()
        val id = ++nativeRun
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            androidResult.text = "Unavailable: this test requires Android 11 or newer."
            return
        }
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { locationManager.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            androidResult.text = "No enabled GPS or Network provider. Check Android Location settings."
            return
        }
        nativeStarted = System.currentTimeMillis()
        nativeExpected = providers.size
        nativeReceived = 0
        androidResult.text = "Requesting from: ${providers.joinToString()}…"
        providers.forEach { provider ->
            val cancellation = CancellationSignal()
            nativeCancellations.add(cancellation)
            try {
                locationManager.getCurrentLocation(provider, cancellation, mainExecutor) { location ->
                    if (id != nativeRun) return@getCurrentLocation
                    nativeReceived++
                    val elapsed = System.currentTimeMillis() - nativeStarted
                    val detail = if (location == null) "$provider: callback received, but no location was returned."
                        else "$provider result:\n${formatLocation(location)}"
                    androidResult.text = "$detail\nResponse time: ${elapsed} ms\nCallback time: ${now()}"
                    refreshCheckpoints(true)
                    if (nativeReceived >= nativeExpected) handler.removeCallbacks(nativeTimeout)
                }
            } catch (error: Exception) {
                nativeReceived++
                androidResult.append("\n$provider request failed: ${error.javaClass.simpleName}: ${error.message}")
            }
        }
        handler.postDelayed(nativeTimeout, 18_000)
    }

    private val nativeTimeout = Runnable {
        if (nativeReceived < nativeExpected) {
            androidResult.append("\nTimed out waiting for remaining provider callback(s) after 18 seconds.")
        }
    }

    private fun runFusedTest() = withPermission { runFusedTestGranted() }

    @SuppressLint("MissingPermission")
    private fun runFusedTestGranted() {
        cancelFused()
        val id = ++fusedRun
        val started = System.currentTimeMillis()
        fusedResult.text = "Requesting a current location from Google Play services…"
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
                    if (id != fusedRun) return@addOnSuccessListener
                    val elapsed = System.currentTimeMillis() - started
                    fusedResult.text = if (location == null)
                        "Fused API returned no location.\nResponse time: ${elapsed} ms\nCallback time: ${now()}"
                    else "Fused API result:\n${formatLocation(location)}\nResponse time: ${elapsed} ms\nCallback time: ${now()}"
                }
                .addOnFailureListener { error ->
                    if (id == fusedRun) fusedResult.text =
                        "Fused request failed: ${error.javaClass.simpleName}: ${error.message}\nCallback time: ${now()}"
                }
            handler.postDelayed({
                if (id == fusedRun && fusedResult.text.startsWith("Requesting")) {
                    cancellation.cancel()
                    fusedResult.text = "Timed out after 18 seconds. Check Google Play services and Location settings."
                }
            }, 18_000)
        } catch (error: Exception) {
            fusedResult.text = "Could not start Fused request: ${error.javaClass.simpleName}: ${error.message}"
        }
    }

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

    private fun refreshCheckpoints(callbackObserved: Boolean) {
        checkpoints.text =
            "1. GET_CURRENT_LOCATION_CONSUMER\nUnavailable — private Android implementation event; not instrumented here.\n\n" +
            "2. APP_FRAMEWORK_CALLBACK\n" +
            (if (callbackObserved) "Observed — this app received its LocationManager callback." else "Not observed — no callback recorded yet.") +
            "\n\n3. FUSED_LOCATION_RESULT_ACCESSED\nUnavailable — the Fused result above is observable, but this does not inspect KHPAL's internal hook.\n\n" +
            "4. SYSTEM_SERVER_TRANSPORT\nUnavailable — private system-server event; not instrumented here."
    }

    private fun cancelNative() {
        nativeRun++
        handler.removeCallbacks(nativeTimeout)
        nativeCancellations.forEach { runCatching { it.cancel() } }
        nativeCancellations.clear()
    }

    private fun cancelFused() {
        fusedRun++
        fusedCancellation?.cancel()
        fusedCancellation = null
    }

    private fun clearResults() {
        cancelNative()
        cancelFused()
        androidResult.text = "No test run yet."
        fusedResult.text = "No test run yet."
        refreshCheckpoints(false)
    }

    override fun onDestroy() {
        cancelNative()
        cancelFused()
        super.onDestroy()
    }
}
