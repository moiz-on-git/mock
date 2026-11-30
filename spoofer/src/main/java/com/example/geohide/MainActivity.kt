package com.example.geohide

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var etLatitude: EditText
    private lateinit var etLongitude: EditText
    private lateinit var etAccuracy: EditText
    private lateinit var switchJitter: Switch
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView

    private var pendingStartParams: SpoofParams? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != MockLocationService.ACTION_STATUS_UPDATE) return
            val running = intent.getBooleanExtra(MockLocationService.EXTRA_RUNNING, false)
            val pushMs = intent.getLongExtra(MockLocationService.EXTRA_PUSH_MS, 0L)
            val status = intent.getStringExtra(MockLocationService.EXTRA_STATUS)
                ?: getString(R.string.status_idle)
            renderStatus(running, pushMs, status)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etLatitude = findViewById(R.id.etLatitude)
        etLongitude = findViewById(R.id.etLongitude)
        etAccuracy = findViewById(R.id.etAccuracy)
        switchJitter = findViewById(R.id.switchJitter)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        tvStatus = findViewById(R.id.tvStatus)

        restoreInputs()

        switchJitter.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences(MockLocationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(MockLocationService.KEY_JITTER, isChecked)
                .apply()
        }

        btnStart.setOnClickListener {
            val params = validateAndSaveInputs() ?: return@setOnClickListener
            val missing = missingRuntimePermissions()
            if (missing.isNotEmpty()) {
                pendingStartParams = params
                requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
            } else {
                startSpooferService(params)
            }
        }

        btnStop.setOnClickListener {
            stopSpooferService()
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(MockLocationService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(statusReceiver, filter)
        }
        refreshStatusFromPrefs()
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        persistDraftInputs()
        super.onStop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return

        val params = pendingStartParams ?: return
        pendingStartParams = null

        val hasFine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val hasCoarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

        if (hasFine || hasCoarse) {
            startSpooferService(params)
        } else {
            tvStatus.text = getString(R.string.status_permission_denied)
        }
    }

    private fun restoreInputs() {
        val prefs = getSharedPreferences(MockLocationService.PREFS_NAME, Context.MODE_PRIVATE)
        val savedLat = prefs.getString(MockLocationService.KEY_LAT, null)
        val savedLon = prefs.getString(MockLocationService.KEY_LON, null)
        val savedAcc = prefs.getFloat(
            MockLocationService.KEY_ACC,
            MockLocationService.DEFAULT_ACCURACY
        )
        val savedJitter = prefs.getBoolean(MockLocationService.KEY_JITTER, false)

        if (!savedLat.isNullOrEmpty()) etLatitude.setText(savedLat)
        if (!savedLon.isNullOrEmpty()) etLongitude.setText(savedLon)
        etAccuracy.setText(formatAccuracy(savedAcc))
        switchJitter.isChecked = savedJitter
        refreshStatusFromPrefs()
    }

    private fun persistDraftInputs() {
        val prefs = getSharedPreferences(MockLocationService.PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        val lat = etLatitude.text.toString().trim().toDoubleOrNull()
        val lon = etLongitude.text.toString().trim().toDoubleOrNull()
        val acc = etAccuracy.text.toString().trim().toFloatOrNull()

        if (lat != null && lat.isFinite()) {
            editor.putString(MockLocationService.KEY_LAT, lat.coerceIn(-90.0, 90.0).toString())
        }
        if (lon != null && lon.isFinite() && lon in -180.0..180.0) {
            editor.putString(MockLocationService.KEY_LON, lon.toString())
        }
        if (acc != null && acc.isFinite() && acc >= 0f) {
            editor.putFloat(MockLocationService.KEY_ACC, acc)
        }
        editor.putBoolean(MockLocationService.KEY_JITTER, switchJitter.isChecked)
        editor.apply()
    }

    private fun validateAndSaveInputs(): SpoofParams? {
        etLatitude.error = null
        etLongitude.error = null
        etAccuracy.error = null

        val rawLat = etLatitude.text.toString().trim().toDoubleOrNull()
        if (rawLat == null || !rawLat.isFinite()) {
            etLatitude.error = getString(R.string.err_invalid_latitude)
            return null
        }
        val clampedLat = rawLat.coerceIn(-90.0, 90.0)
        if (clampedLat != rawLat) {
            etLatitude.setText(clampedLat.toString())
        }

        val rawLon = etLongitude.text.toString().trim().toDoubleOrNull()
        if (rawLon == null || !rawLon.isFinite() || rawLon < -180.0 || rawLon > 180.0) {
            etLongitude.error = getString(R.string.err_invalid_longitude)
            return null
        }

        val accText = etAccuracy.text.toString().trim()
        val rawAcc = if (accText.isEmpty()) {
            etAccuracy.setText("5")
            MockLocationService.DEFAULT_ACCURACY
        } else {
            accText.toFloatOrNull()
        }
        if (rawAcc == null || !rawAcc.isFinite() || rawAcc < 0f) {
            etAccuracy.error = getString(R.string.err_invalid_accuracy)
            return null
        }

        val jitter = switchJitter.isChecked
        getSharedPreferences(MockLocationService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(MockLocationService.KEY_LAT, clampedLat.toString())
            .putString(MockLocationService.KEY_LON, rawLon.toString())
            .putFloat(MockLocationService.KEY_ACC, rawAcc)
            .putBoolean(MockLocationService.KEY_JITTER, jitter)
            .apply()

        return SpoofParams(
            latitude = clampedLat,
            longitude = rawLon,
            accuracy = rawAcc,
            jitter = jitter
        )
    }

    private fun missingRuntimePermissions(): List<String> {
        val required = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun startSpooferService(params: SpoofParams) {
        val intent = Intent(this, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_START
            putExtra(MockLocationService.EXTRA_LAT, params.latitude)
            putExtra(MockLocationService.EXTRA_LON, params.longitude)
            putExtra(MockLocationService.EXTRA_ACC, params.accuracy)
            putExtra(MockLocationService.EXTRA_JITTER, params.jitter)
        }
        startForegroundService(intent)
    }

    private fun stopSpooferService() {
        val prefs = getSharedPreferences(MockLocationService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(MockLocationService.KEY_RUNNING, false)
            .putString(MockLocationService.KEY_LAST_STATUS, getString(R.string.status_stopped))
            .apply()
        stopService(Intent(this, MockLocationService::class.java))
        refreshStatusFromPrefs()
    }

    private fun refreshStatusFromPrefs() {
        val prefs = getSharedPreferences(MockLocationService.PREFS_NAME, Context.MODE_PRIVATE)
        val running = prefs.getBoolean(MockLocationService.KEY_RUNNING, false)
        val pushMs = prefs.getLong(MockLocationService.KEY_LAST_PUSH_MS, 0L)
        val status = prefs.getString(
            MockLocationService.KEY_LAST_STATUS,
            getString(R.string.status_idle)
        ) ?: getString(R.string.status_idle)
        renderStatus(running, pushMs, status)
    }

    private fun renderStatus(running: Boolean, pushMs: Long, status: String) {
        val stateLabel = if (running) status else if (pushMs > 0L) getString(R.string.status_stopped) else status
        tvStatus.text = if (pushMs > 0L) {
            val formatted = timeFormat.format(Date(pushMs))
            "$stateLabel • Last push: $formatted"
        } else {
            stateLabel
        }
    }

    private fun formatAccuracy(value: Float): String {
        return if (value == value.toInt().toFloat()) {
            value.toInt().toString()
        } else {
            value.toString()
        }
    }

    private data class SpoofParams(
        val latitude: Double,
        val longitude: Double,
        val accuracy: Float,
        val jitter: Boolean
    )

    companion object {
        private const val REQ_PERMISSIONS = 101
    }
}
