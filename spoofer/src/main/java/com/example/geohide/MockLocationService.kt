package com.example.geohide

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class MockLocationService : Service() {

    private var handlerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private lateinit var locationManager: LocationManager

    private val providerLock = Any()

    @Volatile
    private var isStreaming = false

    @Volatile
    private var baseLat = 0.0

    @Volatile
    private var baseLon = 0.0

    @Volatile
    private var accuracyMeters = DEFAULT_ACCURACY

    @Volatile
    private var jitterEnabled = false

    private var testProviderAdded = false
    private var fusedAttemptedInit = false
    private var fusedClient: Any? = null
    private var setMockModeMethod: Method? = null
    private var setMockLocationMethod: Method? = null
    private var tasksAwaitMethod: Method? = null
    private var fusedMockModeEnabled = false

    private val pushRunnable = object : Runnable {
        override fun run() {
            if (!isStreaming) return
            pushOnce()
            if (isStreaming) {
                workerHandler?.postDelayed(this, INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
        val thread = HandlerThread("MockLocationThread").apply { start() }
        handlerThread = thread
        workerHandler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopStreamingAndSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaultLat = prefs.getString(KEY_LAT, "0.0")?.toDoubleOrNull() ?: 0.0
        val defaultLon = prefs.getString(KEY_LON, "0.0")?.toDoubleOrNull() ?: 0.0
        val defaultAcc = prefs.getFloat(KEY_ACC, DEFAULT_ACCURACY)
        val defaultJitter = prefs.getBoolean(KEY_JITTER, false)

        val lat = if (intent?.hasExtra(EXTRA_LAT) == true) {
            intent.getDoubleExtra(EXTRA_LAT, defaultLat)
        } else {
            defaultLat
        }
        val lon = if (intent?.hasExtra(EXTRA_LON) == true) {
            intent.getDoubleExtra(EXTRA_LON, defaultLon)
        } else {
            defaultLon
        }
        val acc = if (intent?.hasExtra(EXTRA_ACC) == true) {
            intent.getFloatExtra(EXTRA_ACC, defaultAcc)
        } else {
            defaultAcc
        }
        val jitter = if (intent?.hasExtra(EXTRA_JITTER) == true) {
            intent.getBooleanExtra(EXTRA_JITTER, defaultJitter)
        } else {
            defaultJitter
        }

        baseLat = lat.coerceIn(-90.0, 90.0)
        baseLon = normalizeLongitude(lon)
        accuracyMeters = if (acc.isFinite() && acc >= 0f) acc else DEFAULT_ACCURACY
        jitterEnabled = jitter

        prefs.edit()
            .putString(KEY_LAT, baseLat.toString())
            .putString(KEY_LON, baseLon.toString())
            .putFloat(KEY_ACC, accuracyMeters)
            .putBoolean(KEY_JITTER, jitterEnabled)
            .putBoolean(KEY_RUNNING, true)
            .apply()

        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } catch (t: Throwable) {
            updateStatus(
                running = false,
                pushMs = prefs.getLong(KEY_LAST_PUSH_MS, 0L),
                status = "Start failed: ${t.message ?: t.javaClass.simpleName}"
            )
            prefs.edit().putBoolean(KEY_RUNNING, false).apply()
            stopSelf()
            return START_NOT_STICKY
        }

        isStreaming = true
        workerHandler?.removeCallbacks(pushRunnable)
        workerHandler?.post(pushRunnable)
        return START_STICKY
    }

    override fun onDestroy() {
        isStreaming = false
        workerHandler?.removeCallbacks(pushRunnable)
        cleanupMockProviders()
        handlerThread?.quitSafely()
        handlerThread = null
        workerHandler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopStreamingAndSelf() {
        isStreaming = false
        workerHandler?.removeCallbacks(pushRunnable)
        cleanupMockProviders()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_RUNNING, false).apply()
        updateStatus(
            running = false,
            pushMs = prefs.getLong(KEY_LAST_PUSH_MS, 0L),
            status = getString(R.string.status_stopped)
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun pushOnce() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val liveJitter = prefs.getBoolean(KEY_JITTER, jitterEnabled)
        val lat = if (liveJitter) {
            val delta = (Random.nextDouble() * 2.0 - 1.0) * JITTER_DEGREES
            (baseLat + delta).coerceIn(-90.0, 90.0)
        } else {
            baseLat
        }
        val lon = if (liveJitter) {
            val delta = (Random.nextDouble() * 2.0 - 1.0) * JITTER_DEGREES
            normalizeLongitude(baseLon + delta)
        } else {
            baseLon
        }

        val loc = Location(PROVIDER).apply {
            latitude = lat
            longitude = lon
            accuracy = accuracyMeters
            altitude = 0.0
            bearing = 0f
            speed = 0f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }

        var usedFused = false
        var errorMessage: String? = null

        synchronized(providerLock) {
            if (!isStreaming) return
            if (pushViaFusedClient(loc)) {
                usedFused = true
            } else {
                errorMessage = pushViaLocationManager(loc)
            }
        }

        if (errorMessage == null) {
            val now = System.currentTimeMillis()
            val modeLabel = if (usedFused) "Fused" else "LocationManager"
            updateStatus(
                running = true,
                pushMs = now,
                status = "Streaming ($modeLabel)"
            )
        } else {
            updateStatus(
                running = true,
                pushMs = prefs.getLong(KEY_LAST_PUSH_MS, 0L),
                status = errorMessage!!
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun pushViaFusedClient(loc: Location): Boolean {
        return try {
            if (!fusedAttemptedInit) {
                fusedAttemptedInit = true
                val locationServicesClass =
                    Class.forName("com.google.android.gms.location.LocationServices")
                val getClientMethod = locationServicesClass.getMethod(
                    "getFusedLocationProviderClient",
                    Context::class.java
                )
                val client = getClientMethod.invoke(null, applicationContext)
                if (client != null) {
                    val clientClass = client.javaClass
                    setMockModeMethod =
                        clientClass.getMethod("setMockMode", Boolean::class.javaPrimitiveType)
                    setMockLocationMethod =
                        clientClass.getMethod("setMockLocation", Location::class.java)
                    tasksAwaitMethod = runCatching {
                        val tasksClass = Class.forName("com.google.android.gms.tasks.Tasks")
                        val taskClass = Class.forName("com.google.android.gms.tasks.Task")
                        tasksClass.getMethod(
                            "await",
                            taskClass,
                            Long::class.javaPrimitiveType,
                            TimeUnit::class.java
                        )
                    }.getOrNull()
                    fusedClient = client
                }
            }

            val client = fusedClient ?: return false
            if (!fusedMockModeEnabled) {
                val modeTask = setMockModeMethod?.invoke(client, true)
                awaitTaskIfPossible(modeTask)
                fusedMockModeEnabled = true
            }
            val locTask = setMockLocationMethod?.invoke(client, loc)
            awaitTaskIfPossible(locTask)
            true
        } catch (_: Throwable) {
            fusedMockModeEnabled = false
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun pushViaLocationManager(loc: Location): String? {
        return try {
            if (!testProviderAdded) {
                try {
                    locationManager.removeTestProvider(PROVIDER)
                } catch (_: Throwable) {
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val properties = ProviderProperties.Builder()
                        .setHasNetworkRequirement(false)
                        .setHasSatelliteRequirement(false)
                        .setHasCellRequirement(false)
                        .setHasMonetaryCost(false)
                        .setHasAltitudeSupport(true)
                        .setHasSpeedSupport(true)
                        .setHasBearingSupport(true)
                        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                        .setAccuracy(ProviderProperties.ACCURACY_FINE)
                        .build()
                    locationManager.addTestProvider(PROVIDER, properties)
                } else {
                    @Suppress("DEPRECATION")
                    locationManager.addTestProvider(
                        PROVIDER,
                        false,
                        false,
                        false,
                        false,
                        true,
                        true,
                        true,
                        Criteria.POWER_LOW,
                        Criteria.ACCURACY_FINE
                    )
                }
                locationManager.setTestProviderEnabled(PROVIDER, true)
                testProviderAdded = true
            }

            locationManager.setTestProviderLocation(PROVIDER, loc)
            null
        } catch (_: SecurityException) {
            testProviderAdded = false
            "Mock permission denied: select GeoHide Spoofer in Developer options"
        } catch (t: Throwable) {
            testProviderAdded = false
            "LocationManager error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun cleanupMockProviders() {
        synchronized(providerLock) {
            try {
                if (fusedMockModeEnabled && fusedClient != null) {
                    val modeTask = setMockModeMethod?.invoke(fusedClient, false)
                    awaitTaskIfPossible(modeTask)
                }
            } catch (_: Throwable) {
            } finally {
                fusedMockModeEnabled = false
            }

            try {
                if (testProviderAdded) {
                    try {
                        locationManager.setTestProviderEnabled(PROVIDER, false)
                    } catch (_: Throwable) {
                    }
                    locationManager.removeTestProvider(PROVIDER)
                }
            } catch (_: Throwable) {
            } finally {
                testProviderAdded = false
            }
        }
    }

    private fun awaitTaskIfPossible(task: Any?) {
        if (task != null && tasksAwaitMethod != null) {
            tasksAwaitMethod?.invoke(null, task, 1L, TimeUnit.SECONDS)
        }
    }

    private fun updateStatus(running: Boolean, pushMs: Long, status: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_PUSH_MS, pushMs)
            .putString(KEY_LAST_STATUS, status)
            .apply()

        val broadcast = Intent(ACTION_STATUS_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, running)
            putExtra(EXTRA_PUSH_MS, pushMs)
            putExtra(EXTRA_STATUS, status)
        }
        sendBroadcast(broadcast)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_location)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun normalizeLongitude(lon: Double): Double {
        var value = lon
        while (value > 180.0) value -= 360.0
        while (value < -180.0) value += 360.0
        return value
    }

    companion object {
        const val PREFS_NAME = "geohide_spoofer_prefs"
        const val KEY_LAT = "latitude"
        const val KEY_LON = "longitude"
        const val KEY_ACC = "accuracy"
        const val KEY_JITTER = "jitter"
        const val KEY_RUNNING = "was_running"
        const val KEY_LAST_PUSH_MS = "last_push_ms"
        const val KEY_LAST_STATUS = "last_status"

        const val ACTION_START = "com.example.geohide.action.START"
        const val ACTION_STOP = "com.example.geohide.action.STOP"
        const val ACTION_STATUS_UPDATE = "com.example.geohide.action.STATUS_UPDATE"

        const val EXTRA_LAT = "extra_lat"
        const val EXTRA_LON = "extra_lon"
        const val EXTRA_ACC = "extra_acc"
        const val EXTRA_JITTER = "extra_jitter"
        const val EXTRA_RUNNING = "extra_running"
        const val EXTRA_PUSH_MS = "extra_push_ms"
        const val EXTRA_STATUS = "extra_status"

        const val DEFAULT_ACCURACY = 5f
        private const val CHANNEL_ID = "mock_location_channel"
        private const val NOTIFICATION_ID = 1001
        private const val INTERVAL_MS = 1000L
        private const val JITTER_DEGREES = 0.00002
        private const val PROVIDER = LocationManager.GPS_PROVIDER
    }
}
